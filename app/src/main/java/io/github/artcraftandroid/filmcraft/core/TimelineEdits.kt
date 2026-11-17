package io.github.artcraftandroid.filmcraft.core

import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

object TimelineEdits {
    const val VOICEOVER_PREFIX = "Voiceover"
    const val STILL_SECONDS = 4.0
    const val MIN_SPEED = 0.1
    const val MAX_SPEED = 10.0
    const val MIN_TRANSITION = 0.1
    const val MAX_TRANSITION = 5.0
    const val DEFAULT_TRANSITION = 0.4
    const val SPLIT_MARGIN_FRAMES = 2L

    private val STILL_DURATION: Long get() = (STILL_SECONDS * TPS).toLong()

    fun importMedia(store: ProjectStore, paths: List<String>): List<ImportedItem> {
        val snap = store.snapshot
        val imported = mutableListOf<ImportedItem>()
        for (raw in paths) {
            val path = raw.trim()
            if (path.isEmpty()) continue
            val existing = snap.items.values.firstOrNull { it.path == path }
            if (existing != null) {
                imported += ImportedItem(existing.id.toULong(), existing.name)
                continue
            }
            val probed = MediaProber.probe(path)
            val clipKind = when (probed.kind) {
                MediaKind.VIDEO -> ClipKind.VIDEO
                MediaKind.IMAGE -> ClipKind.IMAGE
                MediaKind.AUDIO -> ClipKind.AUDIO
            }
            val id = snap.allocId()
            val record = MediaItemRecord(
                id = id,
                name = probed.name,
                kind = clipKind,
                path = probed.path,
                durationTicks = probed.durationTicks,
                width = probed.width,
                height = probed.height,
                hasAudio = probed.hasAudio,
            )
            snap.items[id] = record
            imported += ImportedItem(id.toULong(), record.name)
        }
        return imported
    }

    fun openClip(store: ProjectStore, path: String) {
        val probed = MediaProber.probe(path)
        val w = if (probed.width > 0) evenDim(probed.width) else 1080
        val h = if (probed.height > 0) evenDim(probed.height) else 1920
        val stem = File(path).nameWithoutExtension.ifBlank { "Untitled" }
        store.snapshot = store.newEmpty(stem, w, h, 30)
        val item = importMedia(store, listOf(path)).first()
        val rec = store.snapshot.items[item.id.toLong()]!!
        val main = store.snapshot.videoLanes.first()
        val dur = clipInitialDuration(store.snapshot, rec)
        val clipId = store.snapshot.allocId()
        main.clips += ClipRecord(
            id = clipId,
            itemId = rec.id,
            kind = rec.kind,
            start = 0L,
            duration = dur,
            name = rec.name,
        )
        store.snapshot.selectedClip = clipId
        store.undoStack.clear()
        store.redoStack.clear()
        store.revision++
        store.dirty = false
    }

    fun addMedia(store: ProjectStore, paths: List<String>): List<Long> {
        val imported = importMedia(store, paths)
        val ids = mutableListOf<Long>()
        store.recordEdit("Add media") { snap ->
            val main = snap.videoLanes.first()
            val oldRanges = mainRanges(main)
            var cursor = snap.snap(main.end())
            for (item in imported) {
                val rec = snap.items[item.id.toLong()] ?: continue
                if (rec.kind == ClipKind.AUDIO) {
                    val c = addAudioRecord(snap, rec, snap.playhead)
                    ids += c.id
                    continue
                }
                val dur = clipInitialDuration(snap, rec)
                val cid = snap.allocId()
                main.clips += ClipRecord(
                    id = cid,
                    itemId = rec.id,
                    kind = rec.kind,
                    start = cursor,
                    duration = dur,
                    name = rec.name,
                )
                cursor += dur
                ids += cid
            }
            rippleMain(snap)
            followMain(snap, oldRanges)
            ids.lastOrNull()?.let {
                snap.selectedClip = it
                snap.selectedTransition = null
            }
        }
        return ids
    }

    fun addAudio(store: ProjectStore, paths: List<String>): List<Long> {
        val imported = importMedia(store, paths)
        val ids = mutableListOf<Long>()
        store.recordEdit("Add audio") { snap ->
            var start = snap.snap(snap.playhead)
            for (item in imported) {
                val rec = snap.items[item.id.toLong()] ?: continue
                if (!rec.hasAudio && rec.kind != ClipKind.AUDIO) continue
                if (rec.durationTicks <= 0L) continue
                val c = addAudioRecord(snap, rec, start)
                ids += c.id
                start = c.end
            }
            ids.lastOrNull()?.let {
                snap.selectedClip = it
                snap.selectedTransition = null
            }
        }
        return ids
    }

    fun addBlank(store: ProjectStore): Long {
        var cid = 0L
        store.recordEdit("Add blank") { snap ->
            val main = snap.videoLanes.first()
            val oldRanges = mainRanges(main)
            val at = snap.snap(main.end())
            val itemId = snap.allocId()
            snap.items[itemId] = MediaItemRecord(
                id = itemId,
                name = "Blank",
                kind = ClipKind.BLANK,
                width = snap.width,
                height = snap.height,
            )
            cid = snap.allocId()
            main.clips += ClipRecord(
                id = cid,
                itemId = itemId,
                kind = ClipKind.BLANK,
                start = at,
                duration = snap.snap(STILL_DURATION),
                name = "Blank",
            )
            rippleMain(snap)
            followMain(snap, oldRanges)
            snap.selectedClip = cid
            snap.selectedTransition = null
        }
        return cid
    }

    fun addText(store: ProjectStore, text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        var cid = 0L
        store.recordEdit("Add text") { snap ->
            val at = snap.snap(snap.playhead)
            val dur = snap.snap(STILL_DURATION)
            val itemId = snap.allocId()
            snap.items[itemId] = MediaItemRecord(
                id = itemId,
                name = trimmed.lines().firstOrNull()?.take(32).orEmpty().ifBlank { "Text" },
                kind = ClipKind.TEXT,
            )
            val lane = pickOverlayLane(snap, at, at + dur)
            cid = snap.allocId()
            lane.clips += ClipRecord(
                id = cid,
                itemId = itemId,
                kind = ClipKind.TEXT,
                start = at,
                duration = dur,
                name = trimmed.lines().firstOrNull()?.take(32).orEmpty().ifBlank { "Text" },
                text = trimmed,
                textStyle = store.defaultTextStyle(),
            )
            lane.sort()
            snap.selectedClip = cid
            snap.selectedTransition = null
        }
        return cid
    }

    fun split(store: ProjectStore, clipId: Long): Long {
        val loc = store.findClip(clipId) ?: throw MobileException("Clip not found.")
        val c = loc.clip
        val at = store.snapshot.snap(store.snapshot.playhead)
        val margin = store.snapshot.frameDuration() * SPLIT_MARGIN_FRAMES
        if (at <= c.start + margin || at >= c.end - margin) {
            throw MobileException("Move the playhead inside the clip to split it.")
        }
        var secondId = 0L
        store.recordEdit("Split") { snap ->
            val curLoc = findClipOrThrow(snap, clipId)
            val orig = curLoc.clip
            val main = snap.videoLanes.first()
            val oldRanges = if (curLoc.isMain) mainRanges(main) else emptyMap()
            val leftDur = snap.snap(at - orig.start).coerceAtLeast(snap.frameDuration())
            val rightDur = (orig.duration - leftDur).coerceAtLeast(snap.frameDuration())
            val rightStart = orig.start + leftDur
            val rightSourceIn = if (orig.kind == ClipKind.IMAGE || orig.kind == ClipKind.BLANK || orig.kind == ClipKind.TEXT) {
                0L
            } else {
                orig.sourceIn + (leftDur * abs(orig.speed)).roundToLong()
            }

            secondId = snap.allocId()
            val right = orig.copyDeep().copy(
                id = secondId,
                start = rightStart,
                duration = rightDur,
                sourceIn = rightSourceIn,
                fadeIn = 0L,
            )
            orig.duration = leftDur
            orig.fadeOut = minOf(orig.fadeOut, leftDur)
            right.fadeOut = minOf(right.fadeOut, rightDur)

            if (curLoc.isVideo) {
                val lane = snap.videoLanes[curLoc.laneIndex]
                lane.clips += right
                lane.sort()
                if (curLoc.isMain) {
                    // Any transition pointing *from* orig now points from right (tail of split pair)
                    for (tr in lane.transitions) {
                        if (tr.from == orig.id) tr.from = secondId
                    }
                    rippleMain(snap)
                    followMain(snap, oldRanges)
                }
            } else {
                val lane = snap.audioLanes[curLoc.laneIndex]
                lane.clips += right
                lane.sort()
            }
            snap.selectedClip = secondId
            snap.selectedTransition = null
        }
        return secondId
    }

    fun deleteClip(store: ProjectStore, clipId: Long) {
        findClipOrThrow(store.snapshot, clipId)
        store.recordEdit("Delete") { snap ->
            val loc = findClipOrThrow(snap, clipId)
            if (loc.isVideo) {
                val lane = snap.videoLanes[loc.laneIndex]
                val oldRanges = if (loc.isMain) mainRanges(lane) else emptyMap()
                lane.clips.removeAll { it.id == clipId }
                if (loc.isMain) {
                    lane.transitions.removeAll { it.from == clipId || it.to == clipId }
                    rippleMain(snap)
                    followMain(snap, oldRanges)
                }
            } else {
                snap.audioLanes[loc.laneIndex].clips.removeAll { it.id == clipId }
            }
            if (snap.selectedClip == clipId) snap.selectedClip = null
        }
    }

    fun duplicate(store: ProjectStore, clipId: Long): Long {
        findClipOrThrow(store.snapshot, clipId)
        var newId = 0L
        store.recordEdit("Duplicate") { snap ->
            val loc = findClipOrThrow(snap, clipId)
            val src = loc.clip
            newId = snap.allocId()
            if (loc.isMain) {
                val main = snap.videoLanes.first()
                val oldRanges = mainRanges(main)
                val copy = src.copyDeep().copy(id = newId, start = src.end)
                val idx = main.clips.indexOfFirst { it.id == clipId }
                main.clips.add(idx + 1, copy)
                rippleMain(snap)
                followMain(snap, oldRanges)
            } else if (loc.isVideo) {
                val start = snap.snap(src.end)
                val lane = pickOverlayLane(snap, start, start + src.duration)
                lane.clips += src.copyDeep().copy(id = newId, start = start)
                lane.sort()
            } else {
                val start = snap.snap(src.end)
                val lane = pickAudioLane(snap, start, start + src.duration)
                lane.clips += src.copyDeep().copy(id = newId, start = start)
                lane.sort()
            }
            snap.selectedClip = newId
            snap.selectedTransition = null
        }
        return newId
    }

    fun replace(store: ProjectStore, clipId: Long, path: String) {
        val loc = findClipOrThrow(store.snapshot, clipId)
        if (!loc.isVideo || loc.clip.kind == ClipKind.TEXT || loc.clip.kind == ClipKind.BLANK) {
            throw MobileException("Only photo or video clips can be replaced.")
        }
        val probed = MediaProber.probe(path)
        if (probed.kind == MediaKind.AUDIO) throw MobileException("Choose a photo or video file.")
        store.recordEdit("Replace") { snap ->
            val cur = findClipOrThrow(snap, clipId)
            val newItemId = snap.allocId()
            val newKind = if (probed.kind == MediaKind.VIDEO) ClipKind.VIDEO else ClipKind.IMAGE
            snap.items[newItemId] = MediaItemRecord(
                id = newItemId,
                name = probed.name,
                kind = newKind,
                path = probed.path,
                durationTicks = probed.durationTicks,
                width = probed.width,
                height = probed.height,
                hasAudio = probed.hasAudio,
            )
            val oldRanges = if (cur.isMain) mainRanges(snap.videoLanes.first()) else emptyMap()
            val lane = snap.videoLanes[cur.laneIndex]
            val idx = lane.clips.indexOfFirst { it.id == clipId }
            val c = cur.clip
            val maxSource = if (newKind == ClipKind.VIDEO) probed.durationTicks else Long.MAX_VALUE / 4
            val newDur = if (newKind == ClipKind.VIDEO) {
                minOf(c.duration, maxOf(snap.frameDuration(), (maxSource / abs(c.speed)).toLong()))
            } else {
                c.duration
            }
            lane.clips[idx] = c.copyDeep().copy(
                itemId = newItemId,
                kind = newKind,
                sourceIn = 0L,
                duration = snap.snap(newDur).coerceAtLeast(snap.frameDuration()),
                name = probed.name,
                frameHold = null,
            )
            if (cur.isMain) {
                rippleMain(snap)
                followMain(snap, oldRanges)
            }
        }
    }

    fun setSpeed(store: ProjectStore, clipId: Long, speed: Double) {
        val loc = findClipOrThrow(store.snapshot, clipId)
        if (loc.clip.kind != ClipKind.VIDEO && loc.clip.kind != ClipKind.AUDIO) {
            throw MobileException("Speed only applies to video or audio clips.")
        }
        val clamped = speed.coerceIn(MIN_SPEED, MAX_SPEED)
        store.recordEdit("Speed") { snap ->
            val cur = findClipOrThrow(snap, clipId)
            val c = cur.clip
            val oldRanges = if (cur.isMain) mainRanges(snap.videoLanes.first()) else emptyMap()
            val sourceSpan = (c.duration * abs(c.speed)).roundToLong()
            val newDur = snap.snap((sourceSpan / clamped).roundToLong()).coerceAtLeast(snap.frameDuration())
            c.speed = clamped
            c.duration = newDur
            c.fadeIn = minOf(c.fadeIn, newDur)
            c.fadeOut = minOf(c.fadeOut, newDur)
            if (cur.isMain) {
                rippleMain(snap)
                followMain(snap, oldRanges)
            } else if (cur.isVideo) {
                snap.videoLanes[cur.laneIndex].sort()
            } else {
                snap.audioLanes[cur.laneIndex].sort()
            }
        }
    }

    fun freeze(store: ProjectStore, clipId: Long): Long {
        val loc = findClipOrThrow(store.snapshot, clipId)
        if (!loc.isMain || loc.clip.kind != ClipKind.VIDEO) {
            throw MobileException("Freeze frame only applies to main-track video clips.")
        }
        var freezeId = 0L
        store.recordEdit("Freeze frame") { snap ->
            val main = snap.videoLanes.first()
            val oldRanges = mainRanges(main)
            val idx = main.clips.indexOfFirst { it.id == clipId }
            val orig = main.clips[idx]
            val at = snap.snap(snap.playhead).coerceIn(orig.start, (orig.end - snap.frameDuration()).coerceAtLeast(orig.start))
            val splitOffset = at - orig.start
            val holdTime = orig.sourceIn + (splitOffset * abs(orig.speed)).roundToLong()
            val freezeDur = snap.snap((2.0 * TPS).toLong()).coerceAtLeast(snap.frameDuration())

            val margin = snap.frameDuration() * 2
            freezeId = snap.allocId()
            val freezeClip = ClipRecord(
                id = freezeId,
                itemId = orig.itemId,
                kind = ClipKind.IMAGE,
                start = at,
                duration = freezeDur,
                name = "${orig.name} (Freeze)",
                filter = orig.filter,
                filterAmount = orig.filterAmount,
                effect = orig.effect,
                effectAmount = orig.effectAmount,
                mirrored = orig.mirrored,
                flipped = orig.flipped,
                opacity = orig.opacity,
                posX = orig.posX,
                posY = orig.posY,
                scale = orig.scale,
                rotation = orig.rotation,
                frameHold = holdTime,
            )

            if (splitOffset > margin && orig.end - at > margin) {
                val tailId = snap.allocId()
                val tail = orig.copyDeep().copy(
                    id = tailId,
                    start = at + freezeDur,
                    duration = orig.end - at,
                    sourceIn = holdTime,
                    fadeIn = 0L,
                )
                orig.duration = splitOffset
                for (tr in main.transitions) {
                    if (tr.from == orig.id) tr.from = tailId
                }
                main.clips.add(idx + 1, freezeClip)
                main.clips.add(idx + 2, tail)
            } else {
                freezeClip.start = orig.end
                main.clips.add(idx + 1, freezeClip)
            }
            rippleMain(snap)
            followMain(snap, oldRanges)
            snap.selectedClip = freezeId
            snap.selectedTransition = null
        }
        return freezeId
    }

    fun setVolume(store: ProjectStore, clipId: Long, volume: Double, merge: Boolean) {
        val v = volume.coerceIn(0.0, 2.0)
        val mk = if (merge) "vol:$clipId" else null
        store.recordEdit("Volume", mk) { snap ->
            findClipOrThrow(snap, clipId).clip.volume = v
        }
    }

    fun setMuted(store: ProjectStore, clipId: Long, muted: Boolean) {
        store.recordEdit(if (muted) "Mute" else "Unmute") { snap ->
            findClipOrThrow(snap, clipId).clip.muted = muted
        }
    }

    fun setFades(store: ProjectStore, clipId: Long, fadeIn: Long, fadeOut: Long) {
        store.recordEdit("Fade") { snap ->
            val c = findClipOrThrow(snap, clipId).clip
            c.fadeIn = fadeIn.coerceIn(0L, c.duration)
            c.fadeOut = fadeOut.coerceIn(0L, c.duration)
        }
    }

    fun extractAudio(store: ProjectStore, clipId: Long): Long {
        val loc = findClipOrThrow(store.snapshot, clipId)
        val src = loc.clip
        val item = store.snapshot.items[src.itemId]
        if (!loc.isVideo || item?.hasAudio != true) {
            throw MobileException("This clip has no audio to extract.")
        }
        var audioId = 0L
        store.recordEdit("Extract audio") { snap ->
            val cur = findClipOrThrow(snap, clipId).clip
            val lane = pickAudioLane(snap, cur.start, cur.end)
            audioId = snap.allocId()
            lane.clips += ClipRecord(
                id = audioId,
                itemId = cur.itemId,
                kind = ClipKind.AUDIO,
                start = cur.start,
                duration = cur.duration,
                sourceIn = cur.sourceIn,
                speed = cur.speed,
                name = "${cur.name} Audio",
                volume = cur.volume,
                fadeIn = cur.fadeIn,
                fadeOut = cur.fadeOut,
            )
            lane.sort()
            cur.muted = true
            cur.audioClipId = audioId
            snap.selectedClip = audioId
            snap.selectedTransition = null
        }
        return audioId
    }

    fun setFilter(store: ProjectStore, clipId: Long, filter: String, amount: Double, merge: Boolean, all: Boolean) {
        if (filter.isNotEmpty() && PresetsCatalog.findLook(filter) == null) {
            throw MobileException("Unknown filter $filter.")
        }
        val amt = if (filter.isEmpty()) 0.0 else amount.coerceIn(0.0, 200.0)
        val mk = if (merge && !all) "flt:$clipId:$filter" else null
        store.recordEdit("Filter", mk) { snap ->
            if (all) {
                for (lane in snap.videoLanes) {
                    for (c in lane.clips) {
                        if (c.kind != ClipKind.TEXT && c.kind != ClipKind.AUDIO) {
                            c.filter = filter
                            c.filterAmount = amt
                        }
                    }
                }
            } else {
                val c = findClipOrThrow(snap, clipId).clip
                c.filter = filter
                c.filterAmount = amt
            }
        }
    }

    fun setEffect(store: ProjectStore, clipId: Long, effect: String, amount: Double, merge: Boolean, all: Boolean) {
        if (effect.isNotEmpty() && PresetsCatalog.findEffect(effect) == null) {
            throw MobileException("Unknown effect $effect.")
        }
        val amt = if (effect.isEmpty()) 0.0 else amount.coerceIn(0.0, 100.0)
        val mk = if (merge && !all) "fx:$clipId:$effect" else null
        store.recordEdit("Effect", mk) { snap ->
            if (all) {
                for (lane in snap.videoLanes) {
                    for (c in lane.clips) {
                        if (c.kind != ClipKind.TEXT && c.kind != ClipKind.AUDIO) {
                            c.effect = effect
                            c.effectAmount = amt
                        }
                    }
                }
            } else {
                val c = findClipOrThrow(snap, clipId).clip
                c.effect = effect
                c.effectAmount = amt
            }
        }
    }

    fun setOpacity(store: ProjectStore, clipId: Long, opacity: Double, merge: Boolean, all: Boolean) {
        val op = opacity.coerceIn(0.0, 1.0)
        val mk = if (merge && !all) "op:$clipId" else null
        store.recordEdit("Opacity", mk) { snap ->
            if (all) {
                for (lane in snap.videoLanes) {
                    for (c in lane.clips) {
                        if (c.kind != ClipKind.AUDIO) c.opacity = op
                    }
                }
            } else {
                findClipOrThrow(snap, clipId).clip.opacity = op
            }
        }
    }

    fun setFlip(store: ProjectStore, clipId: Long, horizontal: Boolean, on: Boolean) {
        store.recordEdit(if (horizontal) "Mirror" else "Flip") { snap ->
            val c = findClipOrThrow(snap, clipId).clip
            if (horizontal) c.mirrored = on else c.flipped = on
        }
    }

    fun trim(store: ProjectStore, clipId: Long, head: Boolean, delta: Long): Long {
        val fd = store.snapshot.frameDuration()
        var actualDelta = 0L
        store.recordEdit("Trim") { snap ->
            val loc = findClipOrThrow(snap, clipId)
            val c = loc.clip
            val oldRanges = if (loc.isMain) mainRanges(snap.videoLanes.first()) else emptyMap()
            val item = snap.items[c.itemId]
            val finiteMedia = (c.kind == ClipKind.VIDEO || c.kind == ClipKind.AUDIO) && (item?.durationTicks ?: 0L) > 0L
            val mediaTicks = item?.durationTicks ?: 0L
            val spd = abs(c.speed).coerceAtLeast(MIN_SPEED)

            if (head) {
                var d = snap.snapNearest(delta)
                val maxExtendLeft = if (finiteMedia) (c.sourceIn / spd).toLong() else c.start
                val minStartDelta = max(-c.start, -maxExtendLeft)
                val maxEndDelta = c.duration - fd
                d = d.coerceIn(minStartDelta, maxEndDelta)
                if (!loc.isMain) {
                    // Don't collide with preceding clip on non-main lane
                    val laneClips = if (loc.isVideo) snap.videoLanes[loc.laneIndex].clips else snap.audioLanes[loc.laneIndex].clips
                    val prev = laneClips.filter { it.end <= c.start }.maxByOrNull { it.end }
                    if (prev != null) {
                        d = d.coerceAtLeast(prev.end - c.start)
                    }
                }
                d = snap.snapNearest(d)
                actualDelta = d
                c.start = (c.start + d).coerceAtLeast(0L)
                c.duration = (c.duration - d).coerceAtLeast(fd)
                if (finiteMedia) {
                    c.sourceIn = (c.sourceIn + (d * spd).roundToLong()).coerceIn(0L, mediaTicks)
                }
            } else {
                var d = snap.snapNearest(delta)
                val minDelta = -(c.duration - fd)
                val maxDur = if (finiteMedia) {
                    val remainingSrc = (mediaTicks - c.sourceIn).coerceAtLeast(0L)
                    (remainingSrc / spd).roundToLong()
                } else {
                    Long.MAX_VALUE / 4
                }
                val maxDelta = maxDur - c.duration
                d = d.coerceIn(minDelta, maxDelta)
                if (!loc.isMain) {
                    val laneClips = if (loc.isVideo) snap.videoLanes[loc.laneIndex].clips else snap.audioLanes[loc.laneIndex].clips
                    val next = laneClips.filter { it.start >= c.end }.minByOrNull { it.start }
                    if (next != null) {
                        d = d.coerceAtMost(next.start - c.end)
                    }
                }
                d = snap.snapNearest(d)
                actualDelta = d
                c.duration = (c.duration + d).coerceAtLeast(fd)
            }
            c.fadeIn = minOf(c.fadeIn, c.duration)
            c.fadeOut = minOf(c.fadeOut, c.duration)

            if (loc.isMain) {
                rippleMain(snap)
                followMain(snap, oldRanges)
            } else if (loc.isVideo) {
                snap.videoLanes[loc.laneIndex].sort()
            } else {
                snap.audioLanes[loc.laneIndex].sort()
            }
        }
        return actualDelta
    }

    fun reorder(store: ProjectStore, clipId: Long, index: Int) {
        val loc = findClipOrThrow(store.snapshot, clipId)
        if (!loc.isMain) throw MobileException("Only main-track clips can be reordered.")
        store.recordEdit("Reorder") { snap ->
            val main = snap.videoLanes.first()
            val oldRanges = mainRanges(main)
            val curIdx = main.clips.indexOfFirst { it.id == clipId }
            if (curIdx < 0) return@recordEdit
            val moving = main.clips.removeAt(curIdx)
            val dst = index.coerceIn(0, main.clips.size)
            main.clips.add(dst, moving)
            // Keep transitions anchored to valid adjacent pairs only
            val adjacent = main.clips.zipWithNext { a, b -> a.id to b.id }.toSet()
            val firstId = main.clips.firstOrNull()?.id
            val lastId = main.clips.lastOrNull()?.id
            main.transitions.removeAll { tr ->
                when {
                    tr.from == null && tr.to != null -> tr.to != firstId
                    tr.to == null && tr.from != null -> tr.from != lastId
                    tr.from != null && tr.to != null -> (tr.from!! to tr.to!!) !in adjacent
                    else -> true
                }
            }
            rippleMain(snap)
            followMain(snap, oldRanges)
        }
    }

    fun moveClip(store: ProjectStore, clipId: Long, targetIndex: Int, startTicks: Long) {
        val loc = findClipOrThrow(store.snapshot, clipId)
        if (loc.isMain) throw MobileException("Use reorder for main-track clips.")
        store.recordEdit("Move") { snap ->
            val cur = findClipOrThrow(snap, clipId)
            val c = cur.clip
            val targetStart = snap.snapNearest(startTicks).coerceAtLeast(0L)
            if (cur.isVideo) {
                val srcLane = snap.videoLanes[cur.laneIndex]
                srcLane.clips.removeAll { it.id == clipId }
                c.start = targetStart
                val dstIdx = targetIndex.coerceAtLeast(1)
                while (snap.videoLanes.size <= dstIdx) snap.videoLanes.add(VideoLaneRecord(snap.allocId()))
                val dstLane = snap.videoLanes[dstIdx]
                val finalLane = if (overlapsAny(dstLane.clips, c.start, c.end)) {
                    pickOverlayLane(snap, c.start, c.end)
                } else {
                    dstLane
                }
                finalLane.clips += c
                finalLane.sort()
            } else {
                val srcLane = snap.audioLanes[cur.laneIndex]
                srcLane.clips.removeAll { it.id == clipId }
                c.start = targetStart
                val audioIdx = if (targetIndex < 0) (-targetIndex - 1) else cur.laneIndex
                while (snap.audioLanes.size <= audioIdx) snap.audioLanes.add(AudioLaneRecord(snap.allocId()))
                val dstLane = snap.audioLanes[audioIdx]
                val finalLane = if (overlapsAny(dstLane.clips, c.start, c.end)) {
                    pickAudioLane(snap, c.start, c.end)
                } else {
                    dstLane
                }
                finalLane.clips += c
                finalLane.sort()
            }
        }
    }

    fun maxTransition(store: ProjectStore, from: Long?, to: Long?): Double {
        val main = store.snapshot.videoLanes.firstOrNull() ?: return 0.0
        val fd = store.snapshot.frameDuration()
        val fClip = from?.let { id -> main.clips.firstOrNull { it.id == id } }
        val tClip = to?.let { id -> main.clips.firstOrNull { it.id == id } }
        val minDur = when {
            fClip != null && tClip != null -> min(fClip.duration, tClip.duration)
            fClip != null -> fClip.duration
            tClip != null -> tClip.duration
            else -> 0L
        }
        val maxTicks = (minDur - fd * 2).coerceAtLeast(0L)
        return (maxTicks.toDouble() / TPS).coerceIn(0.0, MAX_TRANSITION)
    }

    fun setTransition(store: ProjectStore, from: Long?, to: Long?, preset: String, seconds: Double, all: Boolean): Long? {
        if (preset.isNotEmpty() && PresetsCatalog.findTransition(preset) == null) {
            throw MobileException("Unknown transition $preset.")
        }
        var resultId: Long? = null
        store.recordEdit(if (preset.isEmpty()) "Remove transition" else "Transition") { snap ->
            val main = snap.videoLanes.first()
            val oldRanges = mainRanges(main)
            if (all && from != null && to != null) {
                for (i in 0 until main.clips.lastIndex) {
                    val a = main.clips[i]
                    val b = main.clips[i + 1]
                    val tr = applySingleTransition(snap, main, a.id, b.id, preset, seconds)
                    if (a.id == from && b.id == to) resultId = tr?.id
                }
            } else {
                val tr = applySingleTransition(snap, main, from, to, preset, seconds)
                resultId = tr?.id
            }
            rippleMain(snap)
            followMain(snap, oldRanges)
            snap.selectedTransition = resultId
            if (resultId != null) snap.selectedClip = null
        }
        return resultId
    }

    fun setTransitionDuration(store: ProjectStore, transitionId: Long, seconds: Double) {
        val tr = store.snapshot.videoLanes.firstOrNull()?.transitions?.firstOrNull { it.id == transitionId }
            ?: throw MobileException("Transition not found.")
        val clamped = seconds.coerceIn(MIN_TRANSITION, maxTransition(store, tr.from, tr.to).coerceAtLeast(MIN_TRANSITION))
        store.recordEdit("Transition duration", mergeKey = "tr_dur:$transitionId") { snap ->
            val main = snap.videoLanes.first()
            val oldRanges = mainRanges(main)
            val t = main.transitions.firstOrNull { it.id == transitionId } ?: return@recordEdit
            t.duration = snap.snap((clamped * TPS).roundToLong()).coerceAtLeast(snap.frameDuration())
            rippleMain(snap)
            followMain(snap, oldRanges)
        }
    }

    private fun applySingleTransition(
        snap: ProjectSnapshot,
        main: VideoLaneRecord,
        from: Long?,
        to: Long?,
        preset: String,
        seconds: Double,
    ): TransitionRecord? {
        main.transitions.removeAll { it.from == from && it.to == to }
        if (preset.isEmpty()) return null
        val fClip = from?.let { id -> main.clips.firstOrNull { it.id == id } }
        val tClip = to?.let { id -> main.clips.firstOrNull { it.id == id } }
        if (fClip == null && tClip == null) return null
        val fd = snap.frameDuration()
        val limit = when {
            fClip != null && tClip != null -> min(fClip.duration, tClip.duration) - fd
            fClip != null -> fClip.duration - fd
            else -> (tClip?.duration ?: 0L) - fd
        }.coerceAtLeast(fd)
        val wanted = snap.snap(((seconds.coerceIn(MIN_TRANSITION, MAX_TRANSITION)) * TPS).roundToLong()).coerceIn(fd, limit)
        val tr = TransitionRecord(
            id = snap.allocId(),
            preset = preset,
            from = from,
            to = to,
            start = 0L,
            duration = wanted,
        )
        main.transitions += tr
        return tr
    }

    fun setText(store: ProjectStore, clipId: Long, text: String) {
        val loc = findClipOrThrow(store.snapshot, clipId)
        if (loc.clip.kind != ClipKind.TEXT) throw MobileException("Not a text clip.")
        store.recordEdit("Edit text") { snap ->
            val c = findClipOrThrow(snap, clipId).clip
            c.text = text
            c.name = text.trim().lines().firstOrNull()?.take(32).orEmpty().ifBlank { "Text" }
        }
    }

    fun textStyle(store: ProjectStore, clipId: Long): TextStyle {
        val c = findClipOrThrow(store.snapshot, clipId).clip
        return c.textStyle ?: store.defaultTextStyle()
    }

    fun setTextStyle(store: ProjectStore, clipId: Long, style: TextStyle, merge: Boolean, all: Boolean) {
        val mk = if (merge && !all) "txt:$clipId" else null
        store.recordEdit("Text style", mk) { snap ->
            if (all) {
                for (lane in snap.videoLanes) {
                    for (c in lane.clips) {
                        if (c.kind == ClipKind.TEXT) c.textStyle = style.copy()
                    }
                }
            } else {
                findClipOrThrow(snap, clipId).clip.textStyle = style.copy()
            }
        }
    }

    fun textPresetStyle(store: ProjectStore, clipId: Long, preset: String): TextStyle {
        val own = textStyle(store, clipId)
        if (preset.isEmpty()) return PresetsCatalog.plainTextStyle(own)
        return PresetsCatalog.presetTextStyle(preset, own) ?: throw MobileException("Unknown text preset $preset.")
    }

    fun fonts(): List<String> = listOf(
        "Inter",
        "Noto Serif",
        "JetBrains Mono",
        "Sans-Serif",
        "Serif",
        "Monospace",
    )

    fun placement(store: ProjectStore, clipId: Long): Placement {
        val snap = store.snapshot
        val c = findClipOrThrow(snap, clipId).clip
        val (baseW, baseH) = baseClipBox(snap, c)
        return Placement(
            x = c.posX ?: (snap.width / 2.0),
            y = c.posY ?: (snap.height / 2.0),
            width = baseW,
            height = baseH,
            scale = c.scale,
            rotation = c.rotation,
        )
    }

    fun setPlacement(store: ProjectStore, clipId: Long, x: Double, y: Double, scale: Double, rotation: Double, merge: Boolean) {
        val mk = if (merge) "pos:$clipId" else null
        store.recordEdit("Placement", mk) { snap ->
            val c = findClipOrThrow(snap, clipId).clip
            c.posX = x
            c.posY = y
            c.scale = scale.coerceIn(0.1, 10.0)
            c.rotation = rotation
        }
    }

    fun setAspect(store: ProjectStore, num: Int, den: Int): TimelineInfo {
        val dims = frameSizeFor(num.coerceAtLeast(1).toUInt(), den.coerceAtLeast(1).toUInt())
        val newW = dims[0].toInt()
        val newH = dims[1].toInt()
        store.recordEdit("Aspect ratio") { snap ->
            val oldW = snap.width.coerceAtLeast(1)
            val oldH = snap.height.coerceAtLeast(1)
            val sx = newW.toDouble() / oldW.toDouble()
            val sy = newH.toDouble() / oldH.toDouble()
            snap.width = newW
            snap.height = newH
            for (lane in snap.videoLanes) {
                for (c in lane.clips) {
                    c.posX = c.posX?.let { it * sx }
                    c.posY = c.posY?.let { it * sy }
                }
            }
        }
        return store.toTimelineInfo()
    }

    fun baseClipBox(snap: ProjectSnapshot, c: ClipRecord): Pair<Double, Double> {
        if (c.kind == ClipKind.TEXT) {
            val st = c.textStyle ?: TextStyle("Inter", "SemiBold", snap.width * 0.13, 0xFFFFFFFFu, null, null, false, TextAlign.CENTER, 1.0)
            val (tw, th) = TextMeasureHelper.measureTextBox(c.text.ifBlank { " " }, st, snap.width)
            return tw.toDouble().coerceAtLeast(40.0) to th.toDouble().coerceAtLeast(40.0)
        }
        val item = snap.items[c.itemId]
        val iw = (item?.width ?: 0).takeIf { it > 0 } ?: snap.width
        val ih = (item?.height ?: 0).takeIf { it > 0 } ?: snap.height
        val fit = min(snap.width.toDouble() / iw.toDouble(), snap.height.toDouble() / ih.toDouble())
        return (iw * fit) to (ih * fit)
    }

    fun findClipOrThrow(snap: ProjectSnapshot, clipId: Long): ClipLocation {
        for ((vi, lane) in snap.videoLanes.withIndex()) {
            val c = lane.clips.firstOrNull { it.id == clipId }
            if (c != null) return ClipLocation(isVideo = true, laneIndex = vi, clip = c)
        }
        for ((ai, lane) in snap.audioLanes.withIndex()) {
            val c = lane.clips.firstOrNull { it.id == clipId }
            if (c != null) return ClipLocation(isVideo = false, laneIndex = ai, clip = c)
        }
        throw MobileException("Clip not found.")
    }

    private fun clipInitialDuration(snap: ProjectSnapshot, rec: MediaItemRecord): Long {
        val raw = if (rec.durationTicks > 0L) rec.durationTicks else STILL_DURATION
        return snap.snap(raw).coerceAtLeast(snap.frameDuration())
    }

    private fun evenDim(v: Int): Int = ((v + 1) / 2 * 2).coerceIn(16, 4096)

    fun addAudioRecord(snap: ProjectSnapshot, rec: MediaItemRecord, startAt: Long): ClipRecord {
        val start = snap.snap(startAt).coerceAtLeast(0L)
        val dur = snap.snap(rec.durationTicks).coerceAtLeast(snap.frameDuration())
        val lane = pickAudioLane(snap, start, start + dur)
        val c = ClipRecord(
            id = snap.allocId(),
            itemId = rec.id,
            kind = ClipKind.AUDIO,
            start = start,
            duration = dur,
            name = rec.name,
        )
        lane.clips += c
        lane.sort()
        return c
    }

    private fun pickOverlayLane(snap: ProjectSnapshot, start: Long, end: Long): VideoLaneRecord {
        for (i in 1 until snap.videoLanes.size) {
            val l = snap.videoLanes[i]
            if (!overlapsAny(l.clips, start, end)) return l
        }
        val created = VideoLaneRecord(id = snap.allocId())
        snap.videoLanes += created
        return created
    }

    private fun pickAudioLane(snap: ProjectSnapshot, start: Long, end: Long): AudioLaneRecord {
        for (l in snap.audioLanes) {
            if (!overlapsAny(l.clips, start, end)) return l
        }
        val created = AudioLaneRecord(id = snap.allocId())
        snap.audioLanes += created
        return created
    }

    private fun overlapsAny(clips: List<ClipRecord>, start: Long, end: Long): Boolean =
        clips.any { it.start < end && it.end > start }

    private fun mainRanges(main: VideoLaneRecord): Map<Long, Pair<Long, Long>> =
        main.clips.associate { it.id to (it.start to it.end) }

    fun rippleMain(snap: ProjectSnapshot) {
        val main = snap.videoLanes.firstOrNull() ?: return
        var cursor = 0L
        for (i in main.clips.indices) {
            val c = main.clips[i]
            if (i == 0) {
                c.start = 0L
                cursor = c.end
                continue
            }
            val prev = main.clips[i - 1]
            val tr = main.transitions.firstOrNull { it.from == prev.id && it.to == c.id }
            val overlap = if (tr != null) {
                val maxOv = min(prev.duration, c.duration) - snap.frameDuration()
                tr.duration.coerceIn(0L, maxOv.coerceAtLeast(0L)).also { tr.duration = it }
            } else 0L
            c.start = snap.snap((cursor - overlap).coerceAtLeast(0L))
            if (tr != null) tr.start = c.start
            cursor = c.end
        }
        // Position intro & outro transitions
        val first = main.clips.firstOrNull()
        val last = main.clips.lastOrNull()
        for (tr in main.transitions) {
            if (tr.from == null && tr.to != null && first != null && tr.to == first.id) {
                tr.duration = tr.duration.coerceAtMost(first.duration)
                tr.start = first.start
            } else if (tr.to == null && tr.from != null && last != null && tr.from == last.id) {
                tr.duration = tr.duration.coerceAtMost(last.duration)
                tr.start = (last.end - tr.duration).coerceAtLeast(last.start)
            }
        }
    }

    private fun followMain(snap: ProjectSnapshot, oldRanges: Map<Long, Pair<Long, Long>>) {
        val ct = snap.captionTrack ?: return
        if (ct.captions.isEmpty() || oldRanges.isEmpty()) return
        val newRanges = mainRanges(snap.videoLanes.first())
        val updated = mutableListOf<CaptionRecord>()
        for (cap in ct.captions) {
            val anchor = oldRanges.entries.firstOrNull { (_, r) -> cap.start >= r.first && cap.start < r.second }
            if (anchor == null) {
                updated += cap
                continue
            }
            val nr = newRanges[anchor.key] ?: continue // deleted clip
            val delta = nr.first - anchor.value.first
            val newStart = (cap.start + delta).coerceIn(nr.first, nr.second)
            val newEnd = (cap.end + delta).coerceAtMost(nr.second)
            if (newEnd > newStart) {
                cap.start = newStart
                cap.duration = newEnd - newStart
                updated += cap
            }
        }
        ct.captions.clear()
        ct.captions.addAll(updated)
        ct.sort()
    }
}

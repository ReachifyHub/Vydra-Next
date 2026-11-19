package boostlyte.vydra.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

data class SceneEntry(
    val number: Int,
    val text: String,
)

sealed interface SceneParseResult {
    data class Success(val scenes: List<SceneEntry>) : SceneParseResult
    data class Error(val message: String) : SceneParseResult
}

data class AlignedSceneTiming(
    val scene: SceneEntry,
    val startSec: Double?,
    val endSec: Double?,
    val startTicks: Long?,
    val endTicks: Long?,
    val matchScore: Double,
    val matched: Boolean,
)

data class SceneAssetAssignment(
    val scene: SceneEntry,
    val item: MediaItemRecord?,
    val matchedTiming: AlignedSceneTiming,
)

data class AutoAssemblePreview(
    val canAssemble: Boolean,
    val hasCaptions: Boolean,
    val parseError: String? = null,
    val scenesDetected: Int = 0,
    val voiceoverDurationSec: Double = 0.0,
    val imagesAvailable: Int = 0,
    val imagesMatched: Int = 0,
    val scenesMatched: Int = 0,
    val unmatchedScenes: List<Int> = emptyList(),
    val assignments: List<SceneAssetAssignment> = emptyList(),
)

data class AutoAssembleResult(
    val placedClips: Int,
    val matchedScenes: Int,
    val unmatchedScenes: List<Int>,
    val missingImagesCount: Int,
    val transitionsAdded: Int,
)

object AutoAssemble {
    private val HEADER_REGEX = Regex("^\\s*scene\\b(.*)$", RegexOption.IGNORE_CASE)
    private val VALID_SCENE_LINE = Regex("^\\s*scene\\s+(-?\\d+)\\s*:(.*)$", RegexOption.IGNORE_CASE)
    private val EXPLICIT_SCENE_NAME = Regex("(?:^|[^a-z0-9])scene[\\s_.-]*0*(\\d+)(?:[^0-9]|$)", RegexOption.IGNORE_CASE)
    private val LEADING_NUMBER_NAME = Regex("^0*(\\d+)(?:[\\s_.-]+|\\.).*$")
    private val PURE_NUMBER_NAME = Regex("^0*(\\d+)$")

    private val TRANSITION_ROTATION = listOf("dissolve", "soft_wipe", "blur_dissolve", "fade")

    fun hasSavedCaptions(snap: ProjectSnapshot): Boolean {
        val ct = snap.captionTrack ?: return false
        return ct.captions.isNotEmpty() && ct.transcript != null && ct.transcript!!.allWords().isNotEmpty()
    }

    fun voiceoverDurationSec(snap: ProjectSnapshot): Double {
        var maxEnd = 0L
        for (lane in snap.audioLanes) {
            for (c in lane.clips) {
                if (!c.muted && c.volume > 0.0) maxEnd = max(maxEnd, c.end)
            }
        }
        for (lane in snap.videoLanes) {
            for (c in lane.clips) {
                val item = snap.items[c.itemId]
                if (!c.muted && c.volume > 0.0 && c.kind == ClipKind.VIDEO && item?.hasAudio == true) {
                    maxEnd = max(maxEnd, c.end)
                }
            }
        }
        val capEnd = snap.captionTrack?.captions?.maxOfOrNull { it.end } ?: 0L
        val txEnd = snap.captionTrack?.transcript?.audioDurationSeconds ?: 0.0
        return max(max(maxEnd, capEnd).toDouble() / TPS.toDouble(), txEnd)
    }

    fun availableImageItems(snap: ProjectSnapshot): List<MediaItemRecord> {
        return snap.items.values
            .filter { it.kind == ClipKind.IMAGE && it.path.isNotBlank() && !it.name.startsWith("Freeze frame", ignoreCase = true) }
            .sortedWith { a, b ->
                val c = compareNatural(a.name, b.name)
                if (c != 0) c else a.id.compareTo(b.id)
            }
    }

    fun parseSceneMap(raw: String): SceneParseResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return SceneParseResult.Error("Paste a Scene Map first (for example: Scene 1: Your script here).")
        }

        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').lines()
        val entries = mutableListOf<Pair<Int, StringBuilder>>()
        val seenNumbers = HashSet<Int>()

        for (line in lines) {
            val validMatch = VALID_SCENE_LINE.matchEntire(line)
            if (validMatch != null) {
                val num = validMatch.groupValues[1].toIntOrNull()
                    ?: return SceneParseResult.Error("Invalid scene number in line: \"${line.trim()}\".")
                if (num <= 0) {
                    return SceneParseResult.Error("Scene numbers must be 1 or greater (found Scene $num).")
                }
                if (!seenNumbers.add(num)) {
                    return SceneParseResult.Error("Duplicate Scene $num found. Keep each scene number unique.")
                }
                val body = StringBuilder(validMatch.groupValues[2].trim())
                entries += num to body
                continue
            }

            if (HEADER_REGEX.matches(line)) {
                return SceneParseResult.Error("Malformed scene header: \"${line.trim()}\". Use \"Scene 1: text\".")
            }

            val clean = line.trim()
            if (clean.isEmpty()) continue
            if (entries.isEmpty()) {
                return SceneParseResult.Error("Expected \"Scene 1: ...\" header before \"$clean\".")
            }
            val current = entries.last().second
            if (current.isNotEmpty()) current.append(' ')
            current.append(clean)
        }

        if (entries.isEmpty()) {
            return SceneParseResult.Error("No valid scenes found. Format each entry as \"Scene 1: ...\".")
        }

        val result = ArrayList<SceneEntry>(entries.size)
        for ((num, sb) in entries) {
            val text = sb.toString().trim()
            if (text.isEmpty()) {
                return SceneParseResult.Error("Scene $num has no script text after the colon.")
            }
            result += SceneEntry(num, text)
        }
        result.sortBy { it.number }
        return SceneParseResult.Success(result)
    }

    fun previewAutoAssemble(snap: ProjectSnapshot, sceneMapText: String): AutoAssemblePreview {
        val hasCaps = hasSavedCaptions(snap)
        val voDur = voiceoverDurationSec(snap)
        val images = availableImageItems(snap)

        if (!hasCaps) {
            return AutoAssemblePreview(
                canAssemble = false,
                hasCaptions = false,
                voiceoverDurationSec = voDur,
                imagesAvailable = images.size,
            )
        }

        val parsed = parseSceneMap(sceneMapText)
        if (parsed is SceneParseResult.Error) {
            return AutoAssemblePreview(
                canAssemble = false,
                hasCaptions = true,
                parseError = parsed.message,
                voiceoverDurationSec = voDur,
                imagesAvailable = images.size,
            )
        }

        val scenes = (parsed as SceneParseResult.Success).scenes
        val transcript = snap.captionTrack!!.transcript!!
        val timings = matchScenesToTranscript(scenes, transcript, snap)
        val assignments = matchImagesToScenes(timings, images)
        val matchedCount = timings.count { it.matched }
        val unmatched = timings.filter { !it.matched }.map { it.scene.number }
        val matchedImageCount = assignments.count { it.matchedTiming.matched && it.item != null }

        return AutoAssemblePreview(
            canAssemble = matchedCount > 0 && matchedImageCount > 0,
            hasCaptions = true,
            parseError = null,
            scenesDetected = scenes.size,
            voiceoverDurationSec = voDur,
            imagesAvailable = images.size,
            imagesMatched = matchedImageCount,
            scenesMatched = matchedCount,
            unmatchedScenes = unmatched,
            assignments = assignments,
        )
    }

    fun applyAutoAssemble(
        store: ProjectStore,
        sceneMapText: String,
        applyKenBurns: Boolean = true,
        applyTransitions: Boolean = true,
    ): AutoAssembleResult {
        val snap = store.snapshot
        if (!hasSavedCaptions(snap)) {
            throw MobileException("Generate captions first before running Auto Assemble.")
        }
        val preview = previewAutoAssemble(snap, sceneMapText)
        if (preview.parseError != null) {
            throw MobileException(preview.parseError)
        }
        if (preview.scenesMatched == 0) {
            throw MobileException("None of the scenes matched the generated captions transcript.")
        }
        val usable = preview.assignments.filter { it.matchedTiming.matched && it.item != null }
        if (usable.isEmpty()) {
            throw MobileException("Import images first so Auto Assemble can match them to your scenes.")
        }

        var transitionsAdded = 0
        val unmatched = preview.unmatchedScenes
        val missingImages = preview.assignments.count { it.matchedTiming.matched && it.item == null }

        store.recordEdit("Auto assemble") { s ->
            val fd = s.frameDuration().coerceAtLeast(1L)
            val minClipTicks = (fd * 3L).coerceAtLeast(TPS / 10L)

            val voEndTicks = computeAudioEndTicks(s)
            val lastSceneEnd = usable.maxOf { it.matchedTiming.endTicks ?: 0L }
            val totalVisualEnd = max(voEndTicks, lastSceneEnd).coerceAtLeast(minClipTicks * usable.size)

            val rawStarts = LongArray(usable.size)
            rawStarts[0] = 0L
            for (i in 1 until usable.size) {
                val target = s.snap(usable[i].matchedTiming.startTicks ?: rawStarts[i - 1])
                rawStarts[i] = max(rawStarts[i - 1] + minClipTicks, target)
            }

            val rawEnds = LongArray(usable.size)
            for (i in 0 until usable.size - 1) {
                rawEnds[i] = rawStarts[i + 1]
            }
            rawEnds[usable.size - 1] = max(rawStarts.last() + minClipTicks, s.snap(totalVisualEnd))

            // Centered half-overlaps so transitions never shift downstream scene timestamps (zero A/V drift).
            val halves = LongArray(max(0, usable.size - 1))
            if (applyTransitions && usable.size > 1) {
                val desiredHalf = s.snap(((0.35 * TPS) / 2.0).toLong()).coerceAtLeast(fd)
                for (i in 0 until usable.size - 1) {
                    val leftDur = rawEnds[i] - rawStarts[i]
                    val rightDur = rawEnds[i + 1] - rawStarts[i + 1]
                    val maxHalf = s.snap(min(leftDur, rightDur) / 3L)
                    halves[i] = if (maxHalf >= fd && min(leftDur, rightDur) >= fd * 6L) {
                        min(desiredHalf, maxHalf)
                    } else {
                        0L
                    }
                }
            }

            if (s.videoLanes.isEmpty()) {
                s.videoLanes += VideoLaneRecord(id = s.allocId())
            }
            val main = s.videoLanes[0]
            main.clips.clear()
            main.transitions.clear()

            var prevMotionId = ""
            for (i in usable.indices) {
                val item = usable[i].item!!
                val leftHalf = if (i > 0) halves[i - 1] else 0L
                val rightHalf = if (i < usable.size - 1) halves[i] else 0L
                val clipStart = (rawStarts[i] - leftHalf).coerceAtLeast(0L)
                val clipEnd = (rawEnds[i] + rightHalf).coerceAtLeast(clipStart + fd)
                val motionId = if (applyKenBurns) {
                    pickVariedKenBurns(i, usable[i].scene.number, prevMotionId).also { prevMotionId = it }
                } else {
                    ""
                }

                main.clips += ClipRecord(
                    id = s.allocId(),
                    itemId = item.id,
                    kind = ClipKind.IMAGE,
                    start = clipStart,
                    duration = clipEnd - clipStart,
                    sourceIn = 0L,
                    speed = 1.0,
                    name = item.name,
                    motion = motionId,
                )
            }

            if (applyTransitions && main.clips.size > 1) {
                for (i in 0 until main.clips.size - 1) {
                    val half = halves[i]
                    if (half <= 0L) continue
                    val fromClip = main.clips[i]
                    val toClip = main.clips[i + 1]
                    val preset = TRANSITION_ROTATION[i % TRANSITION_ROTATION.size]
                    val dur = half * 2L
                    main.transitions += TransitionRecord(
                        id = s.allocId(),
                        preset = preset,
                        from = fromClip.id,
                        to = toClip.id,
                        start = toClip.start,
                        duration = dur,
                    )
                    transitionsAdded++
                }
            }

            TimelineEdits.rippleMain(s)
            s.selectedClip = null
            s.selectedTransition = null
            s.playhead = s.playhead.coerceIn(0L, s.duration())
        }

        return AutoAssembleResult(
            placedClips = usable.size,
            matchedScenes = preview.scenesMatched,
            unmatchedScenes = unmatched,
            missingImagesCount = missingImages,
            transitionsAdded = transitionsAdded,
        )
    }

    private fun computeAudioEndTicks(snap: ProjectSnapshot): Long {
        var maxEnd = 0L
        for (lane in snap.audioLanes) {
            for (c in lane.clips) {
                if (!c.muted && c.volume > 0.0) maxEnd = max(maxEnd, c.end)
            }
        }
        for (lane in snap.videoLanes) {
            for (c in lane.clips) {
                val item = snap.items[c.itemId]
                if (!c.muted && c.volume > 0.0 && c.kind == ClipKind.VIDEO && item?.hasAudio == true) {
                    maxEnd = max(maxEnd, c.end)
                }
            }
        }
        return maxEnd
    }

    internal fun pickVariedKenBurns(index: Int, sceneNumber: Int, previousId: String): String {
        val pool = PresetsCatalog.KEN_BURNS
        if (pool.isEmpty()) return ""
        val hash = ((index * 7 + sceneNumber * 13) % pool.size + pool.size) % pool.size
        val prevFamily = kenBurnsFamily(previousId)
        for (offset in pool.indices) {
            val cand = pool[(hash + offset) % pool.size]
            if (cand.id != previousId && kenBurnsFamily(cand.id) != prevFamily) {
                return cand.id
            }
        }
        val fallback = pool[(hash + 1) % pool.size]
        return if (fallback.id != previousId) fallback.id else pool.first().id
    }

    private fun kenBurnsFamily(id: String): Int = when {
        id == "kb_zoom_in" || id == "kb_zoom_out" -> 0
        id == "kb_pan_left" || id == "kb_pan_right" -> 1
        id == "kb_pan_up" || id == "kb_pan_down" -> 2
        id.startsWith("kb_diag_") -> 3
        else -> -1
    }

    private data class NormToken(
        val norm: String,
        val startSec: Double,
        val endSec: Double,
    )

    private data class SpanCandidate(
        val startIdx: Int,
        val endIdx: Int,
        val ratio: Double,
        val rawScore: Double,
    )

    internal fun matchScenesToTranscript(
        scenes: List<SceneEntry>,
        transcript: TranscriptData,
        snap: ProjectSnapshot,
    ): List<AlignedSceneTiming> {
        val rawWords = transcript.allWords()
        val tokens = flattenTranscriptTokens(rawWords)
        if (tokens.isEmpty() || scenes.isEmpty()) {
            return scenes.map {
                AlignedSceneTiming(it, null, null, null, null, 0.0, matched = false)
            }
        }

        val tokenizedScenes = scenes.map { tokenizeText(it.text) }
        val results = ArrayList<AlignedSceneTiming>(scenes.size)
        var cursor = 0

        for (i in scenes.indices) {
            val scene = scenes[i]
            val q = tokenizedScenes[i]
            if (q.isEmpty() || cursor >= tokens.size) {
                results += AlignedSceneTiming(scene, null, null, null, null, 0.0, matched = false)
                continue
            }

            val localSearchCap = min(tokens.size, cursor + max(36, q.size * 3 + 16))
            val best = findBestSpan(q, tokens, cursor, localSearchCap)

            val threshold = minMatchRatio(q.size)
            if (best == null || best.ratio < threshold) {
                results += AlignedSceneTiming(scene, null, null, null, null, best?.ratio ?: 0.0, matched = false)
                continue
            }

            // Lookahead skip protection: if this scene starts noticeably past cursor OR another next scene
            // matches the same start span significantly better (e.g. omitted Scene 17 colliding with Scene 18),
            // do not consume Scene i+1's tokens.
            var skippedBecauseNextWaiting = false
            if (i + 1 < scenes.size) {
                val nextQ = tokenizedScenes[i + 1]
                if (nextQ.isNotEmpty()) {
                    val nextCap = min(max(best.endIdx + 1, cursor + nextQ.size + 8), tokens.size)
                    val nextCand = findBestSpan(nextQ, tokens, cursor, nextCap)
                    if (nextCand != null && nextCand.ratio >= max(0.50, minMatchRatio(nextQ.size))) {
                        val delayedAndNextImmediate = best.startIdx > cursor + 3 &&
                            nextCand.startIdx <= cursor + 6 &&
                            nextCand.startIdx < best.startIdx
                        val nextClearlyWinsSameSpan = nextCand.startIdx <= best.startIdx + 4 &&
                            nextCand.ratio >= best.ratio + 0.06
                        if (delayedAndNextImmediate || nextClearlyWinsSameSpan) {
                            skippedBecauseNextWaiting = true
                        }
                    }
                }
            }

            if (skippedBecauseNextWaiting) {
                results += AlignedSceneTiming(scene, null, null, null, null, 0.0, matched = false)
                continue
            }

            val startSec = tokens[best.startIdx].startSec.coerceAtLeast(0.0)
            val endSec = tokens[best.endIdx].endSec.coerceAtLeast(startSec + 0.05)
            val startTicks = snap.snapNearest((startSec * TPS).toLong()).coerceAtLeast(0L)
            val endTicks = snap.snapNearest((endSec * TPS).toLong()).coerceAtLeast(startTicks + snap.frameDuration())

            results += AlignedSceneTiming(
                scene = scene,
                startSec = startSec,
                endSec = endSec,
                startTicks = startTicks,
                endTicks = endTicks,
                matchScore = best.ratio,
                matched = true,
            )
            cursor = (best.endIdx + 1).coerceAtMost(tokens.size)
        }

        return results
    }

    private fun minMatchRatio(tokenCount: Int): Double = when {
        tokenCount <= 1 -> 0.85
        tokenCount <= 3 -> 0.50
        else -> 0.36
    }

    private fun findBestSpan(
        query: List<String>,
        tokens: List<NormToken>,
        fromIdx: Int,
        toExclusive: Int,
    ): SpanCandidate? {
        val m = query.size
        val windowLen = toExclusive - fromIdx
        if (m == 0 || windowLen <= 0) return null

        val maxScore = m * 3.0
        var bestCand: SpanCandidate? = null

        // Single-word scene: pick earliest exact/close match inside window
        if (m == 1) {
            val qw = query[0]
            for (j in fromIdx until toExclusive) {
                val sim = tokenSimilarity(qw, tokens[j].norm)
                if (sim >= 2.0) {
                    val ratio = sim / 3.0
                    if (bestCand == null || sim > bestCand.rawScore) {
                        bestCand = SpanCandidate(j, j, ratio, sim)
                        if (sim >= 3.0) break
                    }
                }
            }
            return bestCand
        }

        // Collect plausible anchor positions inside [fromIdx, toExclusive) to avoid O(W * M) across irrelevant spans.
        // Anchor = any transcript token in range matching one of the first 5 query tokens (or any query token for short queries).
        val headLimit = min(m, 5)
        val candStarts = ArrayList<Int>()
        for (j in fromIdx until toExclusive) {
            val tn = tokens[j].norm
            var hit = false
            for (qi in 0 until headLimit) {
                if (tokenSimilarity(query[qi], tn) >= 2.0) {
                    hit = true
                    break
                }
            }
            if (hit) {
                if (candStarts.isEmpty() || j - candStarts.last() >= 1) {
                    candStarts += j
                }
            }
        }
        // Always include cursor itself if no early anchor fired (handles heavy ASR distortion on first few words)
        if (candStarts.isEmpty() || candStarts.first() > fromIdx + 2) {
            candStarts.add(0, fromIdx)
        }

        for (startPos in candStarts) {
            val spanLimit = min(toExclusive, startPos + max(m + 8, (m * 1.45).toInt()))
            val n = spanLimit - startPos
            if (n <= 0) continue

            val aligned = alignSemiGlobal(query, tokens, startPos, spanLimit) ?: continue
            val cand = SpanCandidate(aligned.startIdx, aligned.endIdx, aligned.rawScore / maxScore, aligned.rawScore)
            if (bestCand == null) {
                bestCand = cand
            } else {
                // Favor higher score, and among similarly strong scores favor the earlier position
                val materiallyBetter = cand.ratio > bestCand.ratio + 0.08
                val similarAndEarlier = abs(cand.ratio - bestCand.ratio) <= 0.05 && cand.startIdx < bestCand.startIdx
                if (materiallyBetter || similarAndEarlier) {
                    bestCand = cand
                }
            }
            // Early exit on a clean high-confidence match right near cursor
            if (bestCand.ratio >= 0.85 && bestCand.startIdx <= fromIdx + 3) {
                return bestCand
            }
        }

        return bestCand
    }

    private fun alignSemiGlobal(
        query: List<String>,
        tokens: List<NormToken>,
        startPos: Int,
        endExclusive: Int,
    ): SpanCandidate? {
        val m = query.size
        val n = endExclusive - startPos
        if (m == 0 || n == 0) return null

        val rows = m + 1
        val cols = n + 1
        val dp = DoubleArray(rows * cols)
        val traceStart = IntArray(rows * cols) { -1 }

        // Free leading gap in transcript slice so match can anchor cleanly at startIdx >= startPos
        for (j in 0 until cols) {
            dp[j] = 0.0
            traceStart[j] = j
        }
        for (i in 1 until rows) {
            dp[i * cols] = dp[(i - 1) * cols] - 1.4
            traceStart[i * cols] = 0
        }

        for (i in 1 until rows) {
            val qw = query[i - 1]
            val rowOff = i * cols
            val prevRowOff = (i - 1) * cols
            for (j in 1 until cols) {
                val sim = tokenSimilarity(qw, tokens[startPos + j - 1].norm)
                val diag = dp[prevRowOff + j - 1] + sim
                val skipQuery = dp[prevRowOff + j] - 1.4
                val skipRef = dp[rowOff + j - 1] - 1.2

                if (diag >= skipQuery && diag >= skipRef) {
                    dp[rowOff + j] = diag
                    traceStart[rowOff + j] = if (i == 1) j - 1 else traceStart[prevRowOff + j - 1]
                } else if (skipQuery >= skipRef) {
                    dp[rowOff + j] = skipQuery
                    traceStart[rowOff + j] = traceStart[prevRowOff + j]
                } else {
                    dp[rowOff + j] = skipRef
                    traceStart[rowOff + j] = traceStart[rowOff + j - 1]
                }
            }
        }

        val lastRow = m * cols
        var bestCol = 1
        var bestVal = Double.NEGATIVE_INFINITY
        for (j in 1 until cols) {
            if (dp[lastRow + j] > bestVal) {
                bestVal = dp[lastRow + j]
                bestCol = j
            }
        }
        if (bestVal <= 0.0) return null

        val sOffset = traceStart[lastRow + bestCol].coerceIn(0, bestCol - 1)
        val absStart = (startPos + sOffset).coerceIn(startPos, endExclusive - 1)
        val absEnd = (startPos + bestCol - 1).coerceIn(absStart, endExclusive - 1)
        return SpanCandidate(absStart, absEnd, bestVal / (m * 3.0), bestVal)
    }

    internal fun tokenSimilarity(a: String, b: String): Double {
        if (a == b) return 3.0
        if (a.isEmpty() || b.isEmpty()) return -1.5
        if (a.any { it.isDigit() } || b.any { it.isDigit() }) {
            return -2.0
        }
        if (a.length >= 3 && b.length >= 3) {
            if (a + "s" == b || b + "s" == a || a + "es" == b || b + "es" == a || a + "ed" == b || b + "ed" == a) {
                return 2.2
            }
        }
        val maxLen = max(a.length, b.length)
        if (abs(a.length - b.length) > 2) return -1.5
        val dist = levenshtein(a, b)
        return when {
            maxLen >= 4 && dist <= 1 -> 2.0
            maxLen >= 7 && dist <= 2 -> 1.2
            else -> -1.5
        }
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        val prev = IntArray(n + 1) { it }
        val cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, n + 1)
        }
        return prev[n]
    }

    private fun flattenTranscriptTokens(words: List<TranscriptWord>): List<NormToken> {
        val out = ArrayList<NormToken>(words.size)
        for (w in words) {
            val parts = tokenizeText(w.word)
            for (p in parts) {
                out += NormToken(p, w.startSec, w.endSec)
            }
        }
        return out
    }

    internal fun tokenizeText(text: String): List<String> {
        val unified = text
            .lowercase()
            .replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace('\u2014', ' ')
            .replace('\u2013', ' ')
            .replace('-', ' ')
            .replace('/', ' ')
        // Collapse numeric commas like 500,000 -> 500000
        val noNumCommas = unified.replace(Regex("(?<=\\d),(?=\\d)"), "")
        val rawTokens = noNumCommas.split(Regex("\\s+"))
        val out = ArrayList<String>(rawTokens.size)
        for (raw in rawTokens) {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                if (ch.isLetterOrDigit()) sb.append(ch)
            }
            val cleaned = sb.toString()
            if (cleaned.isNotEmpty()) out += cleaned
        }
        return out
    }

    internal fun matchImagesToScenes(
        timings: List<AlignedSceneTiming>,
        images: List<MediaItemRecord>,
    ): List<SceneAssetAssignment> {
        val usedItemIds = HashSet<Long>()
        val assigned = arrayOfNulls<MediaItemRecord>(timings.size)

        // Pass 1: explicit scene number or leading numeric index in image filename
        val numberedCandidates = images.mapNotNull { item ->
            extractSceneNumberHint(item.name)?.let { num -> num to item }
        }
        val byNumber = numberedCandidates.groupBy({ it.first }, { it.second })

        for (i in timings.indices) {
            val t = timings[i]
            if (!t.matched) continue
            val match = byNumber[t.scene.number]?.firstOrNull { it.id !in usedItemIds }
            if (match != null) {
                assigned[i] = match
                usedItemIds += match.id
            }
        }

        // Pass 2: sequential natural-sort fallback for remaining matched scenes
        val remaining = images.filter { it.id !in usedItemIds }
        var remIdx = 0
        for (i in timings.indices) {
            val t = timings[i]
            if (!t.matched || assigned[i] != null) continue
            if (remIdx < remaining.size) {
                assigned[i] = remaining[remIdx++]
            }
        }

        return timings.mapIndexed { idx, t ->
            SceneAssetAssignment(
                scene = t.scene,
                item = assigned[idx],
                matchedTiming = t,
            )
        }
    }

    internal fun extractSceneNumberHint(name: String): Int? {
        val base = name.substringBeforeLast('.').trim()
        if (base.isEmpty()) return null
        EXPLICIT_SCENE_NAME.find(base)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n in 1..9999) return n
        }
        LEADING_NUMBER_NAME.matchEntire(base)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n in 1..9999) return n
        }
        PURE_NUMBER_NAME.matchEntire(base)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n in 1..9999) return n
        }
        return null
    }

    internal fun compareNatural(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var ea = ia
                while (ea < a.length && a[ea].isDigit()) ea++
                var eb = ib
                while (eb < b.length && b[eb].isDigit()) eb++
                val sa = a.substring(ia, ea).trimStart('0').ifEmpty { "0" }
                val sb = b.substring(ib, eb).trimStart('0').ifEmpty { "0" }
                if (sa.length != sb.length) return sa.length.compareTo(sb.length)
                val cmp = sa.compareTo(sb)
                if (cmp != 0) return cmp
                val lenCmp = (ea - ia).compareTo(eb - ib)
                if (lenCmp != 0) return lenCmp
                ia = ea
                ib = eb
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la.compareTo(lb)
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }
}

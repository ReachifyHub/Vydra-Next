package boostlyte.vydra.core

const val TPS: Long = 254_016_000_000L

fun ticksPerSecond(): Long = TPS

fun engineVersion(): String = "0.0.2-kt"

fun initLogging() {
    // Logging uses Android Logcat directly in Kotlin.
}

fun trimMemory() {
    RenderCaches.trimAll()
    OfflineKokoroTts.trimMemory()
}

fun trimMemoryLight() {
    RenderCaches.trimForForegroundPressure()
    OfflineKokoroTts.trimMemory()
}

fun frameSizeFor(num: UInt, den: UInt): List<UInt> {
    val n = maxOf(1u, num).toDouble()
    val d = maxOf(1u, den).toDouble()
    fun even(x: Double): UInt = ((kotlin.math.round(x / 2.0) * 2.0).coerceIn(2.0, 7680.0)).toUInt()
    return if (n >= d) listOf(even(1080.0 * n / d), 1080u) else listOf(1080u, even(1080.0 * d / n))
}

class MobileException(message: String) : Exception(message)

class CancelToken {
    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    fun isCancelled(): Boolean = cancelled
}

enum class LaneKind { MAIN, OVERLAY, AUDIO }

enum class ClipKind { VIDEO, IMAGE, TEXT, AUDIO, BLANK, STICKER, ADJUSTMENT, MISSING }

enum class ExportQuality { LOW, MEDIUM, HIGH }

enum class TextAlign { LEFT, CENTER, RIGHT }

enum class CaptionPosition { TOP, MIDDLE, BOTTOM }

data class Frame(
    val width: UInt,
    val height: UInt,
    val time: Long,
    val rgba: ByteArray,
)

data class ImportedItem(
    val id: ULong,
    val name: String,
)

data class SequenceInfo(
    val id: ULong,
    val name: String,
    val width: UInt,
    val height: UInt,
    val rateNum: Long,
    val rateDen: Long,
    val duration: Long,
    val playhead: Long,
)

data class SessionStatus(
    val revision: ULong,
    val dirty: Boolean,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val undoLabel: String?,
    val redoLabel: String?,
    val messages: List<String>,
)

data class PresetInfo(
    val id: String,
    val name: String,
)

data class Placement(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
    val scale: Double,
    val rotation: Double,
)

data class TextStyle(
    val font: String,
    val fontStyle: String,
    val size: Double,
    val color: UInt,
    val background: UInt?,
    val stroke: UInt?,
    val shadow: Boolean,
    val align: TextAlign,
    val width: Double,
)

enum class CanvasBgMode { BLACK, COLOR, GRADIENT, BLUR }

data class CanvasBgSettings(
    val mode: CanvasBgMode = CanvasBgMode.BLACK,
    val color: UInt = 0xFF000000u,
    val color2: UInt = 0xFF1A1A2Eu,
    val blur: Double = 0.5,
)

data class AdjustSettings(
    val brightness: Double = 0.0,
    val contrast: Double = 0.0,
    val saturation: Double = 0.0,
    val highlights: Double = 0.0,
    val shadows: Double = 0.0,
    val temperature: Double = 0.0,
    val tint: Double = 0.0,
    val sharpen: Double = 0.0,
    val vignette: Double = 0.0,
    val fade: Double = 0.0,
    val grain: Double = 0.0,
) {
    val isIdentity: Boolean
        get() = kotlin.math.abs(brightness) < 0.01 &&
            kotlin.math.abs(contrast) < 0.01 &&
            kotlin.math.abs(saturation) < 0.01 &&
            kotlin.math.abs(highlights) < 0.01 &&
            kotlin.math.abs(shadows) < 0.01 &&
            kotlin.math.abs(temperature) < 0.01 &&
            kotlin.math.abs(tint) < 0.01 &&
            kotlin.math.abs(sharpen) < 0.01 &&
            kotlin.math.abs(vignette) < 0.01 &&
            kotlin.math.abs(fade) < 0.01 &&
            kotlin.math.abs(grain) < 0.01
}

data class CropRect(
    val left: Double = 0.0,
    val top: Double = 0.0,
    val right: Double = 1.0,
    val bottom: Double = 1.0,
) {
    val isFull: Boolean
        get() = left <= 0.001 && top <= 0.001 && right >= 0.999 && bottom >= 0.999
}

data class VolumeKeyframe(
    val timeOffsetTicks: Long,
    val volume: Double,
)

data class VisualKeyframe(
    val timeOffsetTicks: Long,
    val posX: Double,
    val posY: Double,
    val scale: Double,
    val rotation: Double,
    val opacity: Double,
)

data class SpeedCurvePoint(
    val pos: Double,
    val speed: Double,
)

enum class MaskShape { NONE, LINEAR, MIRROR, CIRCLE, RECTANGLE, HEART, STAR }

data class MaskSettings(
    val shape: MaskShape = MaskShape.NONE,
    val centerX: Double = 0.5,
    val centerY: Double = 0.5,
    val scaleX: Double = 0.7,
    val scaleY: Double = 0.7,
    val rotation: Double = 0.0,
    val feather: Double = 0.1,
    val cornerRadius: Double = 0.15,
    val invert: Boolean = false,
)

enum class BlendModeKind { NORMAL, MULTIPLY, SCREEN, OVERLAY, DARKEN, LIGHTEN, ADD, SOFT_LIGHT }

data class ChromaKeySettings(
    val enabled: Boolean = false,
    val keyColor: UInt = 0xFF00D040u,
    val similarity: Double = 0.35,
    val smoothness: Double = 0.15,
    val spill: Double = 0.35,
)

enum class CaptionAnimStyle { NONE, WORD_HIGHLIGHT, WORD_POP, KARAOKE_BOX, FADE_UP, TYPEWRITER }

enum class VoiceEffectPreset(val label: String) {
    NONE("Normal"),
    EQ_VOCAL_CRISP("Vocal crisp"),
    EQ_BASS_BOOST("Bass boost"),
    EQ_RADIO("Radio"),
    EQ_PHONE("Phone"),
    EQ_WARM("Warm studio"),
    VOICE_DEEP("Deep"),
    VOICE_HIGH("Chipmunk"),
    VOICE_ROBOT("Robot"),
    VOICE_ECHO("Echo"),
    VOICE_MEGAPHONE("Megaphone"),
}

data class AudioEqSettings(
    val preset: VoiceEffectPreset = VoiceEffectPreset.NONE,
    val bassDb: Double = 0.0,
    val midDb: Double = 0.0,
    val trebleDb: Double = 0.0,
) {
    val isActive: Boolean
        get() = preset != VoiceEffectPreset.NONE ||
            kotlin.math.abs(bassDb) >= 0.25 ||
            kotlin.math.abs(midDb) >= 0.25 ||
            kotlin.math.abs(trebleDb) >= 0.25
}

data class ClipInfo(
    val id: ULong,
    val item: ULong,
    val kind: ClipKind,
    val start: Long,
    val duration: Long,
    val sourceIn: Long,
    val mediaDuration: Long,
    val speed: Double,
    val name: String,
    val text: String,
    val path: String,
    val proxyPath: String = "",
    val mediaWidth: UInt,
    val mediaHeight: UInt,
    val hasAudio: Boolean,
    val muted: Boolean,
    val volume: Double,
    val fadeIn: Long,
    val fadeOut: Long,
    val opacity: Double,
    val mirrored: Boolean,
    val flipped: Boolean,
    val filter: String,
    val filterAmount: Double,
    val effect: String,
    val effectAmount: Double,
    val voiceover: Boolean,
    val speech: Boolean,
    val audioClip: ULong?,
    val adjust: AdjustSettings = AdjustSettings(),
    val crop: CropRect = CropRect(),
    val animIn: String = "",
    val animInDuration: Long = (0.5 * TPS).toLong(),
    val animOut: String = "",
    val animOutDuration: Long = (0.5 * TPS).toLong(),
    val denoise: Double = 0.0,
    val volumeKeyframes: List<VolumeKeyframe> = emptyList(),
    val visualKeyframes: List<VisualKeyframe> = emptyList(),
    val speedCurve: List<SpeedCurvePoint> = emptyList(),
    val mask: MaskSettings = MaskSettings(),
    val blendMode: BlendModeKind = BlendModeKind.NORMAL,
    val chromaKey: ChromaKeySettings = ChromaKeySettings(),
    val stickerId: String = "",
    val stickerColor: UInt = 0xFFFD6C32u,
    val beatMarkers: List<Long> = emptyList(),
    val audioEffect: AudioEqSettings = AudioEqSettings(),
    val motion: String = "",
)

data class LaneInfo(
    val track: ULong,
    val kind: LaneKind,
    val index: Int,
    val clips: List<ClipInfo>,
)

data class TransitionInfo(
    val id: ULong,
    val preset: String,
    val from: ULong?,
    val to: ULong?,
    val start: Long,
    val duration: Long,
)

data class CaptionInfo(
    val id: ULong,
    val start: Long,
    val duration: Long,
    val text: String,
)

data class TranscriptWord(
    val word: String,
    val startSec: Double,
    val endSec: Double,
)

data class TranscriptSegment(
    val startSec: Double,
    val endSec: Double,
    val text: String,
    val words: List<TranscriptWord> = emptyList(),
)

data class TranscriptData(
    val language: String = "en",
    val fullTranscript: String = "",
    val audioDurationSeconds: Double = 0.0,
    val projectId: String = "",
    val audioAssetId: String = "",
    val captionRecordId: String? = null,
    val segments: List<TranscriptSegment> = emptyList(),
) {
    fun allWords(): List<TranscriptWord> {
        val out = ArrayList<TranscriptWord>()
        for (seg in segments) {
            if (seg.words.isNotEmpty()) {
                out.addAll(seg.words)
            } else {
                val rawWords = seg.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (rawWords.isNotEmpty()) {
                    val span = (seg.endSec - seg.startSec).coerceAtLeast(0.05)
                    val totalChars = rawWords.sumOf { it.length }.coerceAtLeast(1)
                    var cur = seg.startSec
                    for ((idx, w) in rawWords.withIndex()) {
                        val end = if (idx == rawWords.lastIndex) {
                            seg.startSec + span
                        } else {
                            cur + span * (w.length.toDouble() / totalChars.toDouble())
                        }
                        out.add(TranscriptWord(w, cur, end.coerceAtLeast(cur + 0.01)))
                        cur = end
                    }
                }
            }
        }
        return out
    }
}

data class TimelineInfo(
    val revision: ULong,
    val width: UInt,
    val height: UInt,
    val rateNum: Long,
    val rateDen: Long,
    val duration: Long,
    val playhead: Long,
    val lanes: List<LaneInfo>,
    val transitions: List<TransitionInfo>,
    val selected: ULong?,
    val selectedTransition: ULong?,
    val captions: List<CaptionInfo>,
    val hasTranscriptTimestamps: Boolean = false,
    val transcriptWordCount: Int = 0,
    val transcriptLanguage: String = "",
    val canvasBg: CanvasBgSettings = CanvasBgSettings(),
)

data class ExportSettings(
    val shortSide: UInt,
    val fps: UInt,
    val quality: ExportQuality,
)

data class ExportPlan(
    val width: UInt,
    val height: UInt,
    val bitrateKbps: UInt,
    val estimatedBytes: ULong,
)

data class ExportStatus(
    val progress: Double,
    val finished: Boolean,
    val error: String?,
    val path: String,
)

data class ModelFile(
    val name: String,
    val url: String,
    val sha256: String,
    val size: ULong,
    val extract: Boolean = false,
)

data class ModelPackage(
    val id: String,
    val name: String,
    val description: String,
    val size: ULong,
    val missing: ULong,
    val installed: Boolean,
    val license: String,
    val source: String,
    val dir: String,
    val files: List<ModelFile>,
)

data class VoiceInfo(
    val id: String,
    val name: String,
    val description: String,
    val female: Boolean,
    val natural: Boolean,
    val installed: Boolean,
)

data class SpeechSettings(
    val text: String,
    val voice: String,
    val pace: Double,
    val pitch: Int,
)

data class SpeechAudio(
    val sampleRate: UInt,
    val pcm: ByteArray,
)

data class CaptionLook(
    val scale: Double,
    val position: CaptionPosition,
    val background: Boolean,
    val style: CaptionAnimStyle = CaptionAnimStyle.NONE,
    val highlightColor: UInt = 0xFFFFD60Au,
    val textColor: UInt = 0xFFFFFFFFu,
)

data class CaptionStatus(
    val progress: Double,
    val stage: String,
    val finished: Boolean,
    val error: String?,
    val captions: UInt,
)

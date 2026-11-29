package boostlyte.vydra.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boostlyte.vydra.R

/** Inter, Vydra's UI face (OFL; bundled at build time). */
val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_semibold, FontWeight.Bold),
)

/**
 * Vydra's colours, derived from the app icon: pure black backdrop, warm obsidian panels,
 * flame-orange accents (#FD6C32 / #FA8035), and colour-coded timeline clips.
 */
object Fc {
    // surfaces (warm obsidian tonal steps over the icon's #000000 black)
    val Black = Color(0xFF000000)
    /** Full-screen pages over the editor (export). */
    val Layer1 = Color(0xFF191513)
    /** Bottom panels, dialogs, menus, the text strip. */
    val Panel = Color(0xFF211C19)
    /** Rows and cards on panels. */
    val Raised = Color(0xFF2B2420)
    /** The band behind the navigation buttons under a panel. */
    val PanelBand = Color(0xFF14100E)
    /** Timeline lanes. */
    val Lane = Color(0xFF0E0B0A)
    val Hover = Color(0x1CFFFFFF)
    val Hairline = Color(0x26FD6C32)
    val Scrim = Color(0x99000000)
    /** Behind a bottom sheet: a light dim, the page stays readable. */
    val SheetScrim = Color(0x52000000)

    // text and icons
    val Title = Color(0xFFF6F2EF)
    val Body = Color(0xFFE0D9D4)
    val Secondary = Color(0xFFB5ABA5)
    val Detail = Color(0xFF8F847E)
    val Disabled = Color(0xFF4C433F)
    val Icon = Color(0xFFE0D9D4)

    // accent (sampled from Vydra launcher icon)
    val Accent = Color(0xFFFD6C32)
    val AccentLight = Color(0xFFFA8035)
    val Negative = Color(0xFFE53935)
    val Recording = Color(0xFFD9381E)

    // controls
    val SliderOn = Color(0xFFFA8035)
    val SliderOff = Color(0xFF4D413B)
    val SliderDisabled = Color(0xFF312925)
    val ThumbFill = Color(0xFF0E0B0A)
    val ThumbRing = Color(0xFFF6F2EF)
    val PillButton = Color(0xFF4D413B)
    val Handle = Color(0x66D6C7BE)
    val Chip = Color(0xFF39302C)
    val Divider = Color(0xFF463B36)

    // timeline
    val RulerTick = Color(0xFF756861)
    val RulerLabel = Color(0xFF978B84)
    val ClipRing = Color(0x2BFFFFFF)
    val Grip = Color(0xFF0E0B0A)
    val ThumbPlaceholder = Color(0xFF312925)
    val TransitionMark = Color(0x59FFFFFF)

    /** A clip kind's fill, ring and label/icon colours. */
    data class ClipColors(val fill: Color, val ring: Color, val content: Color)

    /** A video with sound (measured on the reference: navy, its waveform lane inside). */
    val VideoClip = ClipColors(Color(0xFF003041), Color(0xFF003041), Color(0xFF6BC7FF))
    /** A video without sound, or muted. */
    val SilentVideoClip = ClipColors(Color(0xFF312925), Color(0xFF312925), Color(0xFFEBEBEB))
    val BlankClip = ClipColors(Color(0xFF312925), ClipRing, Color(0xFFFA8035))
    val AudioClip = ClipColors(Color(0xFF00402D), Color(0xFF003426), Color(0xFFEBEBEB))
    val MutedClip = ClipColors(Color(0xFF312925), Color(0xFF312925), Color(0xFFEBEBEB))
    val TextClip = ClipColors(Color(0xFF4F005F), Color(0xFF4F005F), Color(0xFFF59FFF))
    val TextClipSelected = ClipColors(Color(0xFF660978), Color(0xFF660978), Color(0xFFF8BFFF))
    val CaptionClip = ClipColors(Color(0xFF4A3A00), Color(0xFF5C4A00), Color(0xFFFFE08A))
    val CaptionClipSelected = ClipColors(Color(0xFF5E4C00), Color(0xFF5E4C00), Color(0xFFFFEBB0))
    val StickerClip = ClipColors(Color(0xFF4A2511), Color(0xFF6E381B), Color(0xFFFFC19E))
    val StickerClipSelected = ClipColors(Color(0xFF633117), Color(0xFF633117), Color(0xFFFFD8C2))
    val AdjustmentClip = ClipColors(Color(0xFF1F2352), Color(0xFF343B87), Color(0xFFB4BFFF))
    val AdjustmentClipSelected = ClipColors(Color(0xFF2B3070), Color(0xFF2B3070), Color(0xFFD0D7FF))
    val MissingClip = ClipColors(Color(0xFF5F1F0C), Color(0xFF5F1F0C), Color(0xFFFA8035))
    val RecordingClip = ClipColors(Recording, Color(0xFFB71C1C), Color(0xFFEBEBEB))

    /** Waveform fill and outline, plain and selected. */
    data class WaveColors(val fill: Color, val line: Color, val fillSelected: Color, val lineSelected: Color)

    val AudioWave = WaveColors(Color(0xFF005F3C), Color(0xFF19D979), Color(0xFF007042), Color(0xFF4FEC9C))
    val VideoWave = WaveColors(Color(0xFF03638C), Color(0xFF6BC7FF), Color(0xFF0873A8), Color(0xFF98DBFF))
    val MutedWave = WaveColors(Color(0xFF6D6D6D), Color(0xFFD0D0D0), Color(0xFF8A8A8A), Color(0xFFEBEBEB))

    // motion
    val EaseOut = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EaseInOut = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
}

/** Vydra's text styles: Inter, no tracking, the sizes the screens use. */
object FcType {
    private fun s(size: Int, weight: FontWeight, line: Float = 1.3f) =
        TextStyle(fontFamily = Inter, fontSize = size.sp, lineHeight = (size * line).sp, fontWeight = weight, letterSpacing = 0.sp)

    val PanelTitle = s(20, FontWeight.Bold)
    val DialogTitle = s(20, FontWeight.Bold)
    val Body = s(16, FontWeight.Normal, 1.5f)
    val BodySmall = s(14, FontWeight.Normal, 1.5f)
    val Label = s(16, FontWeight.Normal)
    val Value = s(17, FontWeight.Normal)
    val ToolLabel = s(12, FontWeight.Normal, 1.5f)
    val TileLabel = s(14, FontWeight.Normal)
    val Caption = s(12, FontWeight.Medium)
    val Badge = s(11, FontWeight.Normal)
    val Ruler = s(14, FontWeight.Normal)
    val ClipLabel = s(11, FontWeight.Normal)
    val Header = s(18, FontWeight.Bold)
    val Button = s(16, FontWeight.Bold)
}

/** Sizes shared by the screens. */
object FcSize {
    val TopBar = 48.dp
    val TopButton = 40.dp
    val Transport = 48.dp
    val ToolTile = 80.dp
    val ToolChip = 40.dp
    val PanelCorner = 28.dp
    val PanelInset = 12.dp
    val PanelPadding = 24.dp
    val MainTrack = 64.dp
    val Track = 48.dp
    val TrackGap = 2.dp
    val Ruler = 15.dp
    val RulerGap = 4.dp
}

@Composable
fun VydraTheme(content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = Fc.Accent,
        onPrimary = Color.White,
        secondary = Fc.AccentLight,
        onSecondary = Fc.Black,
        background = Fc.Black,
        onBackground = Fc.Body,
        surface = Fc.Panel,
        onSurface = Fc.Body,
        surfaceVariant = Fc.Raised,
        onSurfaceVariant = Fc.Secondary,
        surfaceContainer = Fc.Panel,
        surfaceContainerHigh = Fc.Panel,
        error = Fc.Negative,
    )
    MaterialTheme(colorScheme = colors, content = content)
}

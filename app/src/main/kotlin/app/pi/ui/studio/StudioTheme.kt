package app.pi.ui.studio

import androidx.compose.ui.graphics.Color
import app.pi.bridge.studio.editor.StudioClipKind
import app.pi.ui.theme.PiPalette

/**
 * Dedicated dark graphite color tokens for the native HyperFrames Studio workspace,
 * aligned 1:1 with upstream `packages/studio/src/styles/theme.css`.
 *
 * Scoped strictly to Studio so the main chat/settings light & dark themes remain untouched.
 */
internal object StudioPalette {
    // Surfaces (Graphite dark hierarchy)
    val StageWellBg = Color(0xFF0E0E0F)
    val ShellBg = Color(0xFF151517)
    val Surface = Color(0xFF1D1D20)
    val SurfaceRaised = Color(0xFF27272B)
    val InputBg = Color(0xFF18181B)
    val TrackRowBg = Color(0xFF19191C)
    val TrackRowAltBg = Color(0xFF1C1C20)
    val GutterBg = Color(0xFF141416)
    val RulerBg = Color(0xFF18181B)

    // Borders & Hairlines
    val Hairline = Color(0x18FFFFFF)
    val BorderStrong = Color(0x2AFFFFFF)

    // Typography
    val TextPrimary = Color(0xFFF4F4F6)
    val TextSecondary = Color(0xFFC4C4CC)
    val TextMuted = Color(0xFF83838E)
    val TextOff = Color(0xFF565660)

    // Semantic Roles (verbatim upstream `theme.css` distinction: Accent != Selection != Playhead)
    val Accent = Color(0xFF34D399)       // HyperFrames emerald mint
    val OnAccent = Color(0xFF062319)
    val Selection = Color(0xFF4BA3D2)    // Upstream `#4ba3d2` selection blue
    val Playhead = Color(0xFFF4F4F6)     // Crisp editorial white playhead
    val Danger = Color(0xFFEF5350)
    val Warning = Color(0xFFF59E0B)
    val Annotation = Color(0xFFFF5A5F)   // High-contrast coral pins & markup boxes for AI

    // Timeline Clip Track Zone Colors (upstream `theme.css`: audio is violet, never chunky green!)
    val VideoFill = Color(0xFF1D3557)
    val VideoBorder = Color(0xFF4BA3D2)
    val ImageFill = Color(0xFF1E3A4C)
    val ImageBorder = Color(0xFF38BDF8)
    val TextFill = Color(0xFF163536)
    val TextBorder = Color(0xFF2DD4BF)
    val CompFill = Color(0xFF3A2914)
    val CompBorder = Color(0xFFF5A623)
    val GroupFill = Color(0xFF2B2838)
    val GroupBorder = Color(0xFFA78BFA)
    val ElementFill = Color(0xFF252830)
    val ElementBorder = Color(0xFF94A3B8)
    val AudioFill = Color(0xFF4E3572)    // Upstream `oklch(0.45 0.12 300)` violet audio clip
    val AudioBorder = Color(0xFF8B68BD)
    val AudioMutedFill = Color(0xFF3A3C40)
    val AudioWaveBar = Color(0xE8F5EDFF) // Upstream `rgba(245, 237, 255, ...)` crisp lavender wave

    fun clipColors(kind: StudioClipKind, muted: Boolean = false): Pair<Color, Color> = when (kind) {
        StudioClipKind.VIDEO -> VideoFill to VideoBorder
        StudioClipKind.IMAGE -> ImageFill to ImageBorder
        StudioClipKind.AUDIO -> (if (muted) AudioMutedFill else AudioFill) to AudioBorder
        StudioClipKind.TEXT -> TextFill to TextBorder
        StudioClipKind.SUBCOMPOSITION -> CompFill to CompBorder
        StudioClipKind.GROUP -> GroupFill to GroupBorder
        StudioClipKind.ELEMENT -> ElementFill to ElementBorder
    }

    /** Dark graphite `PiPalette` overriding the Studio subtree so every panel matches upstream `theme.css`. */
    val AsPiPalette: PiPalette by lazy {
        PiPalette.Dark.copy(
            accent = Accent,
            border = Hairline,
            borderAccent = Accent,
            borderMuted = BorderStrong,
            success = Accent,
            error = Danger,
            warning = Warning,
            muted = TextMuted,
            dim = TextOff,
            text = TextPrimary,
            selectedBg = Selection.copy(alpha = 0.22f),
            pageBg = ShellBg,
            cardBg = Surface,
            infoBg = SurfaceRaised,
        )
    }
}

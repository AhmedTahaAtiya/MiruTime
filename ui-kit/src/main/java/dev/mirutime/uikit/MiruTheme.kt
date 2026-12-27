package dev.mirutime.uikit

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme

// Theme modes. Paper/Night/Sepia carry the prototype token values verbatim;
// every color comes from a theme token. Nord/Catppuccin/Mocha mirror NoveLA's
// signature dark palettes (same hex roles). System follows the OS with
// Material dynamic color on Android 12+ and falls back to Paper/Night below.
enum class ThemeMode(
    @StringRes val titleRes: Int,
    @StringRes val hintRes: Int,
) {
    Paper(R.string.theme_paper, R.string.theme_paper_hint),
    Night(R.string.theme_night, R.string.theme_night_hint),
    Sepia(R.string.theme_sepia, R.string.theme_sepia_hint),
    Nord(R.string.theme_nord, R.string.theme_nord_hint),
    Catppuccin(R.string.theme_catppuccin, R.string.theme_catppuccin_hint),
    Mocha(R.string.theme_mocha, R.string.theme_mocha_hint),
    Tachiyomi(R.string.theme_tachiyomi, R.string.theme_tachiyomi_hint),
    GreenApple(R.string.theme_green_apple, R.string.theme_green_apple_hint),
    Lavender(R.string.theme_lavender, R.string.theme_lavender_hint),
    MidnightDusk(R.string.theme_midnight_dusk, R.string.theme_midnight_dusk_hint),
    StrawberryDaiquiri(R.string.theme_strawberry_daiquiri, R.string.theme_strawberry_daiquiri_hint),
    Tako(R.string.theme_tako, R.string.theme_tako_hint),
    TealTurquoise(R.string.theme_teal_turquoise, R.string.theme_teal_turquoise_hint),
    TidalWave(R.string.theme_tidal_wave, R.string.theme_tidal_wave_hint),
    Yotsuba(R.string.theme_yotsuba, R.string.theme_yotsuba_hint),
    Monochrome(R.string.theme_monochrome, R.string.theme_monochrome_hint),
    YinYang(R.string.theme_yinyang, R.string.theme_yinyang_hint),
    Cloudflare(R.string.theme_cloudflare, R.string.theme_cloudflare_hint),
    CottonCandy(R.string.theme_cottoncandy, R.string.theme_cottoncandy_hint),
    Doom(R.string.theme_doom, R.string.theme_doom_hint),
    Matrix(R.string.theme_matrix, R.string.theme_matrix_hint),
    Sapphire(R.string.theme_sapphire, R.string.theme_sapphire_hint),
    // Custom carries a user background image (file or link, persisted as a
    // URI string) on top of the Night palette; without one it is plain Night.
    Custom(R.string.theme_custom_bg, R.string.theme_custom_hint),
    System(R.string.theme_system, R.string.theme_system_hint),
}

@Composable
fun ThemeMode.title(): String = stringResource(titleRes)

@Composable
fun ThemeMode.hint(): String = stringResource(hintRes)

// Extra tokens that have no Material3 slot (muted text, warm rating accent,
// card accent family). No Color() literals live outside this file: cards and
// dashboard read everything through LocalMiruExtraColors. accent/onAccent
// follow each theme's secondary roles, warm follows primary.
@Immutable
data class MiruExtraColors(
    val muted: Color,
    val warm: Color,
    // Card accents: per-theme secondary roles, readable on surfaces.
    val accent: Color,
    val onAccent: Color,
    // On-cover tokens: scrim gradient end, scrim title, scrim source, dark
    // rating pill background.
    val scrim: Color,
    val onScrim: Color,
    val scrimMuted: Color,
    val pillBg: Color,
    val scrimStar: Color = Color(0xFFFFD166),
    // Photo-zone ink roles (custom background only): the per-band veil presses
    // each strip until white ink holds, so the zone only carries ink, soft ink
    // and the text shadow. Defaults = the dark-strip language classic
    // constructors had.
    val photoTop: PhotoZoneInk = DarkPhotoZone,
    val photoMid: PhotoZoneInk = DarkPhotoZone,
    val photoBottom: PhotoZoneInk = DarkPhotoZone,
)

// Cover tokens: gradient end and pill stay semi-transparent per user rule
// (readable text + element, cover shows through) — never opaque black.
// Chrome standard (header/nav on a custom image): one translucent veil so
// the element AND the background stay visible.
private val CardScrim = Color(0xFF000000).copy(alpha = 0.5f)
private val CardOnScrim = Color(0xFFFFFFFF)
private val CardScrimMuted = Color(0xFFC9C6BD)
private val CardPillBg = Color(0xFF000000).copy(alpha = 0.62f)

// === Photo zones: ink per strip over a custom background image ===
// BgPalette presses each band with its own black veil (light ink holds 4.5:1
// over the post-veil strip), so the ink is always white and only the veil
// adapts — no per-band token is derived.
@Immutable
data class PhotoZoneInk(
    // Strong ink for bare titles/values on the photo.
    val ink: Color,
    // Softened ink for descriptors (muted layer of the same language).
    val soft: Color,
    // Ink that holds the 4.5 floor over the post-veil strip gray.
    val pillInk: Color,
    // Text shadow for the strip: black, so light ink stays readable.
    val shadow: Shadow,
)

// Default zone = dark-strip language (white ink) — the look custom themes had
// before measurement, so failed/no-palette decodes and every classic-theme
// constructor stay put.
private val DarkPhotoZone = PhotoZoneInk(
    ink = Color(0xFFFFFFFF),
    soft = Color(0xFFFFFFFF).copy(alpha = 0.90f),
    pillInk = Color(0xFFFFFFFF),
    shadow = Shadow(
        color = Color(0xFF000000).copy(alpha = 0.85f),
        offset = Offset(0f, 2f),
        blurRadius = 10f,
    ),
)

// Custom-image chrome: no solid bars — a veil behind the app header so the
// picture breathes; the mid-screen veil stays thin (0.30).
// There is NO solid bottom veil: the floating tab bar carries per-item pill
// backings instead. Bare texts carry a drop shadow (withImageShadow) and
// interactive elements sit in frosted pills (OnImageFrost).
// Top: a high plateau (0.92) holds through the WHOLE chrome — the status
// strip, the gutters beside the plate and the plate itself (the veil box is
// status bar + 6dp + plate + 6dp, so the plate bottom sits at ~92..95% of
// it) — scrolled text is erased, not dimmed. Only the tail (last 8%) eases
// out below the plate as a soft apron, never a hard band.
private val DarkTopVeil = Brush.verticalGradient(
    0f to Color(0xFF000000).copy(alpha = 0.92f),
    0.92f to Color(0xFF000000).copy(alpha = 0.92f),
    0.955f to Color(0xFF000000).copy(alpha = 0.45f),
    0.985f to Color(0xFF000000).copy(alpha = 0.10f),
    1f to Color.Transparent,
)
private const val BgVeilAlpha = 0.30f

// Top chrome veil (shell): page content sliding under the header fades out
// instead of reading raw in the status-bar strip. On a photo the high
// plateau holds to the plate bottom and eases out in the tail; on classic
// themes the same shape in the flat background ink — invisible against the
// page.
@Composable
fun miruTopVeilBrush(opaque: Boolean = false): Brush =
    when {
        !LocalMiruOnImage.current || opaque -> {
            val bg = MaterialTheme.colorScheme.background
            Brush.verticalGradient(
                0f to bg,
                0.92f to bg,
                0.955f to bg.copy(alpha = 0.45f),
                0.985f to bg.copy(alpha = 0.10f),
                1f to Color.Transparent,
            )
        }
        else -> DarkTopVeil
    }

enum class MiruPhotoZone { Top, Mid, Bottom }

// Drop shadow for bare text on the photo, per zone: a black halo, so light
// ink stays readable. No-op on classic themes.
@Composable
fun TextStyle.withImageShadow(zone: MiruPhotoZone = MiruPhotoZone.Top): TextStyle {
    if (!LocalMiruOnImage.current) return this
    val z = photoZone(zone)
    return copy(shadow = z.shadow)
}

@Composable
private fun photoZone(zone: MiruPhotoZone): PhotoZoneInk = when (zone) {
    MiruPhotoZone.Top -> LocalMiruExtraColors.current.photoTop
    MiruPhotoZone.Mid -> LocalMiruExtraColors.current.photoMid
    MiruPhotoZone.Bottom -> LocalMiruExtraColors.current.photoBottom
}

// Muted ink for bare text on the photo: softened per strip, always the
// light family. Texts inside cards keep the theme muted — this is only for
// naked photo text.
@Composable
fun miruPhotoMuted(zone: MiruPhotoZone = MiruPhotoZone.Top): Color =
    if (LocalMiruOnImage.current) {
        photoZone(zone).soft
    } else {
        LocalMiruExtraColors.current.muted
    }

// Strong ink for bare titles/values on the photo; classic keeps onBackground.
@Composable
fun miruPhotoInk(zone: MiruPhotoZone = MiruPhotoZone.Top): Color =
    if (LocalMiruOnImage.current) {
        photoZone(zone).ink
    } else {
        MaterialTheme.colorScheme.onBackground
    }

// Ink for a SOLID fill on the photo (selected pills, badges): the theme's
// own on-color first, then white/black — whichever holds the floor. Never
// returns a failing ink: worst case picks the higher of the two ratios.
fun contrastInkFor(fill: Color, largeText: Boolean = false, preferred: List<Color> = emptyList()): Color {
    val floor = if (largeText) 3.0 else 4.5
    val candidates = (preferred + listOf(Color.White, Color.Black)).distinct()
    return candidates.firstOrNull { contrastRatio(it, fill) >= floor }
        ?: candidates.maxBy { contrastRatio(it, fill) }
}

// Frosted pill backing drawn BEHIND the content: the blur touches only the
// backing layer, text and icons stay crisp. Feathered edges melt the pill
// into the photo. The tone comes from the dynamic surface role
// (surfaceContainerHigh with alpha) — never fixed black — so frosts breathe
// the picture's palette. Shape is a moderate 12dp radius by default (full
// ovals banned). contentPadding applies inside the pill on the photo
// only, so classic layouts stay pixel-perfect. Classic: plain passthrough.
@Composable
fun OnImageFrost(
    modifier: Modifier = Modifier,
    alpha: Float = PlateAlpha,
    blur: Dp = 8.dp,
    shape: Shape = RoundedCornerShape(MiruRadius.Control),
    // Explicit adaptive backing (photo zones): overrides the dynamic-surface
    // default so ghost pills can turn light on bright strips. Ignored on classic.
    backingColor: Color? = null,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!LocalMiruOnImage.current) {
        Box(modifier = modifier, contentAlignment = contentAlignment, content = content)
    } else {
        // Floor rule: a frost carrying text is never thinner than 86% — call
        // sites that still pass 0.55–0.60 (old haze values) are lifted here
        // so every legacy pill/label becomes a real plate.
        val base = backingColor ?: MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = alpha)
        val tone = base.copy(alpha = base.alpha.coerceAtLeast(FrostFloor))
        Box(modifier = modifier, contentAlignment = contentAlignment) {
            Box(
                Modifier
                    .matchParentSize()
                    .background(tone, shape)
                    .blur(blur),
            )
            Box(Modifier.padding(contentPadding)) {
                content()
            }
        }
    }
}

val LocalMiruOnImage = compositionLocalOf { false }

// Migration (and other text-heavy drill-ins) can opt out of the 92% photo
// plate so cards/search fields stay readable over busy art. Null keeps the
// normal theme behavior.
val LocalMiruCardSurface = compositionLocalOf<Color?> { null }

// Plates over a custom image: the theme surface at 84%. Every text color of
// the photo theme is verified against this plate composited over BOTH black
// and white (plateBackdrops), so whatever the picture does behind it, the
// ink on it holds its floor. Classic themes return the plain opaque surface.
const val PlateAlpha = 0.90f
private const val FrostFloor = 0.86f

@Composable
fun miruCardSurface(): Color {
    LocalMiruCardSurface.current?.let { return it }
    val surface = MaterialTheme.colorScheme.surface
    return if (LocalMiruOnImage.current) surface.copy(alpha = PlateAlpha) else surface
}

@Composable
fun miruCardElevation(): Dp = if (LocalMiruOnImage.current) 4.dp else 2.dp

@Composable
fun Modifier.miruCardShadow(shape: Shape): Modifier =
    this.shadow(if (LocalMiruOnImage.current) 4.dp else 2.dp, shape, clip = false)

// One look for every theme: floating plates (header, tab bar, cards) lift off
// the background with a soft shadow. On a photo the 92% plate carries the
// edge; a 4dp lift stays a separation, not a thick frame. Classic themes use
// a 2dp lift and the hairline below.
@Composable
fun miruPlateBorder(): BorderStroke? =
    if (LocalMiruOnImage.current) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.20f))
    } else {
        val edge = MaterialTheme.colorScheme.outlineVariant
        BorderStroke(1.dp, if (edge == Color.White) edge.copy(alpha = 0.35f) else edge)
    }

@Composable
fun miruCardBorder(): BorderStroke =
    if (LocalMiruOnImage.current) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
    } else {
        val edge = MaterialTheme.colorScheme.outlineVariant
        val factor = if (edge == Color.White) 0.22f else 0.40f
        BorderStroke(1.dp, edge.copy(alpha = edge.alpha * factor))
    }

private val PaperScheme = lightColorScheme(
    background = Color(0xFFF5F3ED),
    surface = Color(0xFFFBFAF6),
    surfaceVariant = Color(0xFFEFEDE6),
    surfaceContainerLow = Color(0xFFEFEDE6),
    onBackground = Color(0xFF242622),
    onSurface = Color(0xFF242622),
    onSurfaceVariant = Color(0xFF424640),
    outline = Color(0xFFDEDED5),
    outlineVariant = Color(0xFFDEDED5),
    primary = Color(0xFF53604B),
    onPrimary = Color(0xFFFBFAF6),
    primaryContainer = Color(0xFFE6E9DF),
    onPrimaryContainer = Color(0xFF53604B),
    secondary = Color(0xFFA17C4D),
    error = Color(0xFFA65A4C),
)

private val PaperExtra = MiruExtraColors(
    muted = Color(0xFF64675F),
    warm = Color(0xFF53604B),
    accent = Color(0xFF7A5F36),
    onAccent = Color(0xFFFBFAF6),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val NightScheme = darkColorScheme(
    background = Color(0xFF171916),
    surface = Color(0xFF20231F),
    surfaceVariant = Color(0xFF292C27),
    surfaceContainerLow = Color(0xFF292C27),
    onBackground = Color(0xFFE9E9E1),
    onSurface = Color(0xFFE9E9E1),
    onSurfaceVariant = Color(0xFFD0D2C9),
    outline = Color(0xFF383C35),
    outlineVariant = Color(0xFF4A4F46),
    primary = Color(0xFFB2BCA8),
    onPrimary = Color(0xFF171916),
    primaryContainer = Color(0xFF30372E),
    onPrimaryContainer = Color(0xFFB2BCA8),
    secondary = Color(0xFFD2AD7C),
    error = Color(0xFFDB8C7E),
)

private val NightExtra = MiruExtraColors(
    muted = Color(0xFFA4A79E),
    warm = Color(0xFFB2BCA8),
    accent = Color(0xFFD2AD7C),
    onAccent = Color(0xFF171916),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val SepiaScheme = lightColorScheme(
    background = Color(0xFFEDE5D6),
    surface = Color(0xFFF6F0E4),
    surfaceVariant = Color(0xFFE9DFCC),
    surfaceContainerLow = Color(0xFFE9DFCC),
    onBackground = Color(0xFF302D27),
    onSurface = Color(0xFF302D27),
    onSurfaceVariant = Color(0xFF4A4439),
    outline = Color(0xFFD8CEBB),
    outlineVariant = Color(0xFFC3B69F),
    primary = Color(0xFF6D6952),
    onPrimary = Color(0xFFF6F0E4),
    primaryContainer = Color(0xFFE2DAC5),
    onPrimaryContainer = Color(0xFF6D6952),
    secondary = Color(0xFF9A7446),
    error = Color(0xFFA65A4C),
)

private val SepiaExtra = MiruExtraColors(
    muted = Color(0xFF6E6557),
    warm = Color(0xFF6D6952),
    accent = Color(0xFF83613A),
    onAccent = Color(0xFFF6F0E4),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

// Nord/Catppuccin/Mocha mirror NoveLA's signature dark palettes (same hex
// roles, subset our UI reads).
private val NordScheme = darkColorScheme(
    background = Color(0xFF242933),
    surface = Color(0xFF2E3440),
    surfaceVariant = Color(0xFF414C5C),
    surfaceContainerLow = Color(0xFF38404F),
    onBackground = Color(0xFFECEFF4),
    onSurface = Color(0xFFECEFF4),
    onSurfaceVariant = Color(0xFFECEFF4),
    outline = Color(0xFF6D717B),
    outlineVariant = Color(0xFF90939A),
    primary = Color(0xFF88C0D0),
    onPrimary = Color(0xFF2E3440),
    primaryContainer = Color(0xFF2A5060),
    onPrimaryContainer = Color(0xFFB8E0EA),
    secondary = Color(0xFF81A1C1),
    error = Color(0xFFBF616A),
)

private val NordExtra = MiruExtraColors(
    muted = Color(0xFF9AA5B8),
    warm = Color(0xFF88C0D0),
    accent = Color(0xFF81A1C1),
    onAccent = Color(0xFF2E3440),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val CatppuccinScheme = darkColorScheme(
    background = Color(0xFF141420),
    surface = Color(0xFF1E1E2E),
    surfaceVariant = Color(0xFF313244),
    surfaceContainerLow = Color(0xFF28283D),
    onBackground = Color(0xFFCDD6F4),
    onSurface = Color(0xFFCDD6F4),
    onSurfaceVariant = Color(0xFFCDD6F4),
    outline = Color(0xFFCBA6F7),
    outlineVariant = Color(0xFF585B70),
    primary = Color(0xFFCBA6F7),
    onPrimary = Color(0xFF11111B),
    primaryContainer = Color(0xFF4A2080),
    onPrimaryContainer = Color(0xFFE8D0FF),
    secondary = Color(0xFF89B4FA),
    error = Color(0xFFF38BA8),
)

private val CatppuccinExtra = MiruExtraColors(
    muted = Color(0xFFA6ADC8),
    warm = Color(0xFFCBA6F7),
    accent = Color(0xFF89B4FA),
    onAccent = Color(0xFF001E4A),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val MochaScheme = darkColorScheme(
    background = Color(0xFF140E09),
    surface = Color(0xFF201711),
    surfaceVariant = Color(0xFF52443C),
    surfaceContainerLow = Color(0xFF2B2018),
    onBackground = Color(0xFFEFDFD6),
    onSurface = Color(0xFFF0DFD6),
    onSurfaceVariant = Color(0xFFD7C3B8),
    outline = Color(0xFF9F8D83),
    outlineVariant = Color(0xFF52443C),
    primary = Color(0xFFFFB77F),
    onPrimary = Color(0xFF4E2600),
    primaryContainer = Color(0xFF6C3A08),
    onPrimaryContainer = Color(0xFFFFDCC3),
    secondary = Color(0xFFF6BC70),
    error = Color(0xFFFFB4AB),
)

private val MochaExtra = MiruExtraColors(
    muted = Color(0xFFB8A99E),
    warm = Color(0xFFFFB77F),
    accent = Color(0xFFF6BC70),
    onAccent = Color(0xFF462B00),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

// Remaining NoveLA mirrors: signature dark palettes, same hex roles
// (subset our UI reads). Extras derive accent/warm from theme roles; muted
// is a dim tone of each theme.
private val TachiyomiScheme = darkColorScheme(
    background = Color(0xFF0B0C0E),
    surface = Color(0xFF15171A),
    surfaceVariant = Color(0xFF252930),
    surfaceContainerLow = Color(0xFF1E2126),
    onBackground = Color(0xFFEBEEF1),
    onSurface = Color(0xFFEBEEF1),
    onSurfaceVariant = Color(0xBFE1E6EB),
    outline = Color(0xFF4B535E),
    outlineVariant = Color(0xFF3A414A),
    primary = Color(0xFF0088FF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF003A7A),
    onPrimaryContainer = Color(0xFFB0D0F0),
    secondary = Color(0xFF0088FF),
    error = Color(0xFFCF6679),
)

private val TachiyomiExtra = MiruExtraColors(
    muted = Color(0xFF8A939E),
    warm = Color(0xFF0088FF),
    accent = Color(0xFF0088FF),
    onAccent = Color(0xFF001E3D),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val GreenAppleScheme = darkColorScheme(
    background = Color(0xFF0B100C),
    surface = Color(0xFF151D16),
    surfaceVariant = Color(0xFF3F493F),
    surfaceContainerLow = Color(0xFF1E2820),
    onBackground = Color(0xFFDFE4DB),
    onSurface = Color(0xFFDFE4DB),
    onSurfaceVariant = Color(0xFFBECABC),
    outline = Color(0xFF889487),
    outlineVariant = Color(0xFF3F493F),
    primary = Color(0xFF7ADB8F),
    onPrimary = Color(0xFF003917),
    primaryContainer = Color(0xFF005320),
    onPrimaryContainer = Color(0xFF80FF9A),
    secondary = Color(0xFF7ADB8F),
    error = Color(0xFFFFB4AB),
)

private val GreenAppleExtra = MiruExtraColors(
    muted = Color(0xFF93A295),
    warm = Color(0xFF7ADB8F),
    accent = Color(0xFF7ADB8F),
    onAccent = Color(0xFF003917),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val LavenderScheme = darkColorScheme(
    background = Color(0xFF0D0D20),
    surface = Color(0xFF171633),
    surfaceVariant = Color(0xFF3D2F6B),
    surfaceContainerLow = Color(0xFF211F42),
    onBackground = Color(0xFFE7E0EC),
    onSurface = Color(0xFFE7E0EC),
    onSurfaceVariant = Color(0xFFCBC3D6),
    outline = Color(0xFF958E9F),
    outlineVariant = Color(0xFF4A4453),
    primary = Color(0xFFA177FF),
    onPrimary = Color(0xFF3D0090),
    primaryContainer = Color(0xFF3E2080),
    onPrimaryContainer = Color(0xFFE8D0FF),
    secondary = Color(0xFFA177FF),
    error = Color(0xFFFFB4AB),
)

private val LavenderExtra = MiruExtraColors(
    muted = Color(0xFFA89DBD),
    warm = Color(0xFFA177FF),
    accent = Color(0xFFA177FF),
    onAccent = Color(0xFF2A1656),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val MidnightDuskScheme = darkColorScheme(
    background = Color(0xFF121018),
    surface = Color(0xFF1C1824),
    surfaceVariant = Color(0xFF281624),
    surfaceContainerLow = Color(0xFF271F30),
    onBackground = Color(0xFFE5E1E5),
    onSurface = Color(0xFFE5E1E5),
    onSurfaceVariant = Color(0xFFD6C1C4),
    outline = Color(0xFF9F8C8F),
    outlineVariant = Color(0xFF3D1A28),
    primary = Color(0xFFF02475),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF8A0035),
    onPrimaryContainer = Color(0xFFFFD9E1),
    secondary = Color(0xFFF02475),
)

private val MidnightDuskExtra = MiruExtraColors(
    muted = Color(0xFFAB9DA0),
    warm = Color(0xFFF02475),
    accent = Color(0xFFF02475),
    onAccent = Color(0xFF0D0B10),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val StrawberryDaiquiriScheme = darkColorScheme(
    background = Color(0xFF181313),
    surface = Color(0xFF241D1D),
    surfaceVariant = Color(0xFF322727),
    surfaceContainerLow = Color(0xFF302626),
    onBackground = Color(0xFFF7DCDD),
    onSurface = Color(0xFFF7DCDD),
    onSurfaceVariant = Color(0xFFE1BEC0),
    outline = Color(0xFFA9898B),
    outlineVariant = Color(0xFF594042),
    primary = Color(0xFFFFB2B8),
    onPrimary = Color(0xFF67001D),
    primaryContainer = Color(0xFFA00030),
    onPrimaryContainer = Color(0xFFFFD0D8),
    secondary = Color(0xFFED4A65),
    error = Color(0xFFFFB4AB),
)

private val StrawberryDaiquiriExtra = MiruExtraColors(
    muted = Color(0xFFB29597),
    warm = Color(0xFFFFB2B8),
    accent = Color(0xFFED4A65),
    onAccent = Color(0xFF201A1A),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val TakoScheme = darkColorScheme(
    background = Color(0xFF191924),
    surface = Color(0xFF232332),
    surfaceVariant = Color(0xFF2A2A3C),
    surfaceContainerLow = Color(0xFF2D2D40),
    onBackground = Color(0xFFE3E0F2),
    onSurface = Color(0xFFE3E0F2),
    onSurfaceVariant = Color(0xFFCBC4CE),
    outline = Color(0xFF958F99),
    outlineVariant = Color(0xFF3D3848),
    primary = Color(0xFFF3B375),
    onPrimary = Color(0xFF38294E),
    primaryContainer = Color(0xFF5C3D1E),
    onPrimaryContainer = Color(0xFFFFD9B0),
    secondary = Color(0xFFC8A0D8),
    error = Color(0xFFFFB4AB),
)

private val TakoExtra = MiruExtraColors(
    muted = Color(0xFFA79DA8),
    warm = Color(0xFFF3B375),
    accent = Color(0xFFC8A0D8),
    onAccent = Color(0xFF2D1040),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val TealTurquoiseScheme = darkColorScheme(
    background = Color(0xFF16181B),
    surface = Color(0xFF202428),
    surfaceVariant = Color(0xFF233133),
    surfaceContainerLow = Color(0xFF283035),
    onBackground = Color(0xFFDFDEDA),
    onSurface = Color(0xFFDFDEDA),
    onSurfaceVariant = Color(0xFFDFDEDA),
    outline = Color(0xFF899391),
    outlineVariant = Color(0xFF2A4040),
    primary = Color(0xFF40E0D0),
    onPrimary = Color(0xFF004D48),
    primaryContainer = Color(0xFF004D48),
    onPrimaryContainer = Color(0xFF80F0E8),
    secondary = Color(0xFF40E0D0),
)

private val TealTurquoiseExtra = MiruExtraColors(
    muted = Color(0xFF9BA6A2),
    warm = Color(0xFF40E0D0),
    accent = Color(0xFF40E0D0),
    onAccent = Color(0xFF000000),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val TidalWaveScheme = darkColorScheme(
    background = Color(0xFF00142B),
    surface = Color(0xFF062242),
    surfaceVariant = Color(0xFF082B4B),
    surfaceContainerLow = Color(0xFF0D2E54),
    onBackground = Color(0xFFD5E3FF),
    onSurface = Color(0xFFD5E3FF),
    onSurfaceVariant = Color(0xFFBFC8CC),
    outline = Color(0xFF8A9296),
    outlineVariant = Color(0xFF1A3A5C),
    primary = Color(0xFF5ED4FC),
    onPrimary = Color(0xFF003544),
    primaryContainer = Color(0xFF004D61),
    onPrimaryContainer = Color(0xFFB8EAFF),
    secondary = Color(0xFF5ED4FC),
)

private val TidalWaveExtra = MiruExtraColors(
    muted = Color(0xFF93A0A6),
    warm = Color(0xFF5ED4FC),
    accent = Color(0xFF5ED4FC),
    onAccent = Color(0xFF003544),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val YotsubaScheme = darkColorScheme(
    background = Color(0xFF191311),
    surface = Color(0xFF251D1A),
    surfaceVariant = Color(0xFF332723),
    surfaceContainerLow = Color(0xFF312622),
    onBackground = Color(0xFFEDE0DD),
    onSurface = Color(0xFFEDE0DD),
    onSurfaceVariant = Color(0xFFD8C2BC),
    outline = Color(0xFFA08C87),
    outlineVariant = Color(0xFF4A3028),
    primary = Color(0xFFFFB59D),
    onPrimary = Color(0xFF5F1600),
    primaryContainer = Color(0xFF862200),
    onPrimaryContainer = Color(0xFFFFDBCF),
    secondary = Color(0xFFFFB59D),
)

private val YotsubaExtra = MiruExtraColors(
    muted = Color(0xFFAC978F),
    warm = Color(0xFFFFB59D),
    accent = Color(0xFFFFB59D),
    onAccent = Color(0xFF5F1600),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val MonochromeScheme = darkColorScheme(
    background = Color(0xFF000000),
    surface = Color(0xFF000000),
    surfaceVariant = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF000000),
    onBackground = Color(0xFFFFFFFF),
    onSurface = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFFFFFFFF),
    outline = Color(0xFFFFFFFF),
    outlineVariant = Color(0xFFFFFFFF),
    primary = Color(0xFFFFFFFF),
    onPrimary = Color(0xFF000000),
    primaryContainer = Color(0xFFFFFFFF),
    onPrimaryContainer = Color(0xFF000000),
    secondary = Color(0xFFFFFFFF),
    error = Color(0xFFFFFFFF),
)

private val MonochromeExtra = MiruExtraColors(
    muted = Color(0xFF9A9A9A),
    warm = Color(0xFFFFFFFF),
    accent = Color(0xFFFFFFFF),
    onAccent = Color(0xFF000000),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val YinYangScheme = darkColorScheme(
    background = Color(0xFF141414),
    surface = Color(0xFF1F1F1F),
    surfaceVariant = Color(0xFF313131),
    surfaceContainerLow = Color(0xFF2A2A2A),
    onBackground = Color(0xFFE6E6E6),
    onSurface = Color(0xFFE6E6E6),
    onSurfaceVariant = Color(0xFFD1D1D1),
    outline = Color(0xFF999999),
    outlineVariant = Color(0xFF444444),
    primary = Color(0xFFFFFFFF),
    onPrimary = Color(0xFF5A5A5A),
    primaryContainer = Color(0xFFFFFFFF),
    onPrimaryContainer = Color(0xFF000000),
    secondary = Color(0xFFFFFFFF),
)

private val YinYangExtra = MiruExtraColors(
    muted = Color(0xFF9A9A9A),
    warm = Color(0xFFFFFFFF),
    accent = Color(0xFFFFFFFF),
    onAccent = Color(0xFF5A5A5A),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val CloudflareScheme = darkColorScheme(
    background = Color(0xFF131318),
    surface = Color(0xFF1D1D25),
    surfaceVariant = Color(0xFF3F3F46),
    surfaceContainerLow = Color(0xFF272731),
    onBackground = Color(0xFFEFF2F5),
    onSurface = Color(0xFFEFF2F5),
    onSurfaceVariant = Color(0xFFD0CDD4),
    outline = Color(0xFF8A7060),
    outlineVariant = Color(0xFF3A3028),
    primary = Color(0xFFF38020),
    onPrimary = Color(0xFF2A1800),
    primaryContainer = Color(0xFF6A3500),
    onPrimaryContainer = Color(0xFFFFE0C0),
    secondary = Color(0xFFF5A623),
)

private val CloudflareExtra = MiruExtraColors(
    muted = Color(0xFF9E928A),
    warm = Color(0xFFF38020),
    accent = Color(0xFFF5A623),
    onAccent = Color(0xFF2A1800),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val CottonCandyScheme = darkColorScheme(
    background = Color(0xFF140D0E),
    surface = Color(0xFF201617),
    surfaceVariant = Color(0xFF524343),
    surfaceContainerLow = Color(0xFF2B1E20),
    onBackground = Color(0xFFF0DEDE),
    onSurface = Color(0xFFF0DEDF),
    onSurfaceVariant = Color(0xFFD7C1C1),
    outline = Color(0xFFA08C8C),
    outlineVariant = Color(0xFF524343),
    primary = Color(0xFFFFB3B4),
    onPrimary = Color(0xFF561D21),
    primaryContainer = Color(0xFF733336),
    onPrimaryContainer = Color(0xFFFFDAD9),
    secondary = Color(0xFF80D4D8),
    error = Color(0xFFFFB4AB),
)

private val CottonCandyExtra = MiruExtraColors(
    muted = Color(0xFFA89393),
    warm = Color(0xFFFFB3B4),
    accent = Color(0xFF80D4D8),
    onAccent = Color(0xFF003739),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val DoomScheme = darkColorScheme(
    background = Color(0xFF121212),
    surface = Color(0xFF1D1D1D),
    surfaceVariant = Color(0xFF303030),
    surfaceContainerLow = Color(0xFF272727),
    onBackground = Color(0xFFFFFFFF),
    onSurface = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFFD0CCCC),
    outline = Color(0xFF8A4040),
    outlineVariant = Color(0xFF3D2020),
    primary = Color(0xFFFF0000),
    onPrimary = Color(0xFFFAFAFA),
    primaryContainer = Color(0xFF5C0000),
    onPrimaryContainer = Color(0xFFFFB3B3),
    secondary = Color(0xFFCC2200),
)

private val DoomExtra = MiruExtraColors(
    muted = Color(0xFF9C9A9A),
    warm = Color(0xFFFF0000),
    accent = Color(0xFFCC2200),
    onAccent = Color(0xFFFAFAFA),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val MatrixScheme = darkColorScheme(
    background = Color(0xFF0A0D0A),
    surface = Color(0xFF141914),
    surfaceVariant = Color(0xFF212121),
    surfaceContainerLow = Color(0xFF1C231C),
    onBackground = Color(0xFFFFFFFF),
    onSurface = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFFD0D0D0),
    outline = Color(0xFF006600),
    outlineVariant = Color(0xFF002200),
    primary = Color(0xFF00FF00),
    onPrimary = Color(0xFF001A00),
    primaryContainer = Color(0xFF003300),
    onPrimaryContainer = Color(0xFF80FF80),
    secondary = Color(0xFF00CC00),
)

private val MatrixExtra = MiruExtraColors(
    muted = Color(0xFF8F9C8F),
    warm = Color(0xFF00FF00),
    accent = Color(0xFF00CC00),
    onAccent = Color(0xFF001A00),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

private val SapphireScheme = darkColorScheme(
    background = Color(0xFF14171C),
    surface = Color(0xFF1E2229),
    surfaceVariant = Color(0xFF424242),
    surfaceContainerLow = Color(0xFF272D36),
    onBackground = Color(0xFFFFFFFF),
    onSurface = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFFD0D0D0),
    outline = Color(0xFF607080),
    outlineVariant = Color(0xFF2A3848),
    primary = Color(0xFF1E88E5),
    onPrimary = Color(0xFF002244),
    primaryContainer = Color(0xFF003A7A),
    onPrimaryContainer = Color(0xFFC0E0FF),
    secondary = Color(0xFF42A5F5),
)

private val SapphireExtra = MiruExtraColors(
    muted = Color(0xFF93A0AC),
    warm = Color(0xFF1E88E5),
    accent = Color(0xFF42A5F5),
    onAccent = Color(0xFF002244),
    scrim = CardScrim,
    onScrim = CardOnScrim,
    scrimMuted = CardScrimMuted,
    pillBg = CardPillBg,
)

val LocalMiruExtraColors = staticCompositionLocalOf { PaperExtra }

private data class ThemeColors(val scheme: ColorScheme, val extra: MiruExtraColors)

// === Photo theme: derived from the picture, verified against the plates ===
// Photo theme contrast rules:
//  1. Plates are ALWAYS dark: hue from the picture's accent swatch, saturation
//     clamped 0.12–0.45, lightness on a fixed ladder (0.08 / 0.13 / 0.16 /
//     0.22 / 0.27). They can never become mid-tones where neither white nor
//     black ink works.
//  2. Every ink/accent is generated from hue + lightness and then passed
//     through ensureContrastOn() against all plates via plateBackdrops() —
//     worst case over black photo AND the post-veil ceiling: ink 7:1,
//     muted/primary/error 4.5:1.
//  3. Accent fills double as text (links, "Open"), so they are held to the
//     TEXT floor, not the graphics floor.
//  4. onX colors are chosen by contrastInkFor against their own fill.
private fun photoThemeColors(p: BgPalette): ThemeColors {
    val a = p.accent.toHsl()
    val hue = a[0]
    val tint = a[1].coerceIn(0.12f, 0.45f)
    val background = hslColor(hue, tint, 0.08f)
    val surface = hslColor(hue, tint, 0.13f)
    val surfaceLow = hslColor(hue, tint, 0.16f)
    val surfaceHigh = hslColor(hue, tint, 0.22f)
    val surfaceHighest = hslColor(hue, tint, 0.27f)
    val outlineVariant = hslColor(hue, tint, 0.31f)
    val outline = hslColor(hue, tint, 0.38f)
    val backs = plateBackdrops(listOf(surface, surfaceLow, surfaceHigh, surfaceHighest), PlateAlpha)

    val onSurface = hslColor(hue, 0.06f, 0.94f).ensureContrastOn(backs, ContrastFloor.Strong)
    val onSurfaceVariant = hslColor(hue, 0.06f, 0.84f).ensureContrastOn(backs, ContrastFloor.Body)
    val muted = hslColor(hue, 0.06f, 0.74f).ensureContrastOn(backs, ContrastFloor.Body)

    val accentSat = a[1].coerceIn(0.45f, 0.90f)
    val primary = hslColor(hue, accentSat, 0.72f).ensureContrastOn(backs, ContrastFloor.Body)
    val onPrimary = contrastInkFor(primary, false, listOf(Color(0xFF171916)))
    val primaryContainer = hslColor(hue, (accentSat * 0.7f).coerceIn(0.20f, 0.50f), 0.24f)
    val onPrimaryContainer = hslColor(hue, 0.50f, 0.90f)
        .ensureContrastOn(listOf(primaryContainer), ContrastFloor.Strong)
    val error = Color(0xFFDB8C7E).ensureContrastOn(backs, ContrastFloor.Body)

    val scheme = NightScheme.copy(
        background = background,
        onBackground = onSurface,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceLow,
        onSurfaceVariant = onSurfaceVariant,
        surfaceContainerLow = surfaceLow,
        surfaceContainer = surfaceLow,
        surfaceContainerHigh = surfaceHigh,
        surfaceContainerHighest = surfaceHighest,
        outline = outline,
        outlineVariant = outlineVariant,
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = primary,
        onSecondary = onPrimary,
        error = error,
    )
    val extra = NightExtra.copy(
        accent = primary,
        onAccent = onPrimary,
        warm = primary,
        muted = muted,
    )
    return ThemeColors(scheme, extra)
}

// Vertical black veil, one stop per measured band (screen position).
private fun photoVeilBrush(bands: List<Float>?): Brush {
    val alphas = bands ?: List(BgBands) { BgVeilAlpha }
    val n = alphas.size
    val stops = Array(n) { i -> ((i + 0.5f) / n) to Color.Black.copy(alpha = alphas[i]) }
    return Brush.verticalGradient(*stops)
}

@Composable
private fun themeColorsFor(mode: ThemeMode, bgPalette: BgPalette? = null): ThemeColors {
    // Custom with a decoded image palette: the whole theme is built from
    // the picture M3-dynamic-color style — the vibrant seed re-tints the
    // primary/accent roles AND the dark/muted swatches carry the surface
    // family and dividers. Every role falls back to its Night value on a
    // missing/bad swatch (never a crash, never unreadable).
    if (mode == ThemeMode.Custom && bgPalette != null) return photoThemeColors(bgPalette)
    return when (mode) {
        ThemeMode.Paper -> ThemeColors(PaperScheme, PaperExtra)
        ThemeMode.Night -> ThemeColors(NightScheme, NightExtra)
        ThemeMode.Sepia -> ThemeColors(SepiaScheme, SepiaExtra)
        ThemeMode.Nord -> ThemeColors(NordScheme, NordExtra)
        ThemeMode.Catppuccin -> ThemeColors(CatppuccinScheme, CatppuccinExtra)
        ThemeMode.Mocha -> ThemeColors(MochaScheme, MochaExtra)
        ThemeMode.Tachiyomi -> ThemeColors(TachiyomiScheme, TachiyomiExtra)
        ThemeMode.GreenApple -> ThemeColors(GreenAppleScheme, GreenAppleExtra)
        ThemeMode.Lavender -> ThemeColors(LavenderScheme, LavenderExtra)
        ThemeMode.MidnightDusk -> ThemeColors(MidnightDuskScheme, MidnightDuskExtra)
        ThemeMode.StrawberryDaiquiri -> ThemeColors(StrawberryDaiquiriScheme, StrawberryDaiquiriExtra)
        ThemeMode.Tako -> ThemeColors(TakoScheme, TakoExtra)
        ThemeMode.TealTurquoise -> ThemeColors(TealTurquoiseScheme, TealTurquoiseExtra)
        ThemeMode.TidalWave -> ThemeColors(TidalWaveScheme, TidalWaveExtra)
        ThemeMode.Yotsuba -> ThemeColors(YotsubaScheme, YotsubaExtra)
        ThemeMode.Monochrome -> ThemeColors(MonochromeScheme, MonochromeExtra)
        ThemeMode.YinYang -> ThemeColors(YinYangScheme, YinYangExtra)
        ThemeMode.Cloudflare -> ThemeColors(CloudflareScheme, CloudflareExtra)
        ThemeMode.CottonCandy -> ThemeColors(CottonCandyScheme, CottonCandyExtra)
        ThemeMode.Doom -> ThemeColors(DoomScheme, DoomExtra)
        ThemeMode.Matrix -> ThemeColors(MatrixScheme, MatrixExtra)
        ThemeMode.Sapphire -> ThemeColors(SapphireScheme, SapphireExtra)
        // Custom rides the Night palette; the image (if any) is drawn
        // separately behind the content.
        ThemeMode.Custom -> ThemeColors(NightScheme, NightExtra)
        ThemeMode.System -> {
            val dark = isSystemInDarkTheme()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val context = LocalContext.current
                if (dark) {
                    ThemeColors(dynamicDarkColorScheme(context), NightExtra)
                } else {
                    ThemeColors(dynamicLightColorScheme(context), PaperExtra)
                }
            } else if (dark) {
                ThemeColors(NightScheme, NightExtra)
            } else {
                ThemeColors(PaperScheme, PaperExtra)
            }
        }
    }
}

@Composable
fun MiruTheme(
    mode: ThemeMode,
    background: ThemeBackground = ThemeBackground.None,
    // Decoded by the host (SAF/cache stays in :app); null falls back to the
    // flat palette while the picture loads or when it cannot be decoded.
    backgroundBitmap: ImageBitmap? = null,
    // Numbers inside the theme must use the interface language, not the device
    // one, so the host passes its chosen locale down.
    locale: Locale = Locale.getDefault(),
    // Null inherits the enclosing theme family (nested previews/sheets); the
    // top-level default comes from LocalMiruFontFamily (Noto Sans).
    fontFamily: FontFamily? = null,
    content: @Composable () -> Unit,
) {
    val resolvedFontFamily = fontFamily ?: LocalMiruFontFamily.current
    val typography = remember(resolvedFontFamily) { miruTypography(resolvedFontFamily) }
    val bgSource = (background as? ThemeBackground.Image)?.source
    // Palette rides the same source: image colors re-tint Custom (Night
    // fallback while loading or on bad swatches — never a crash).
    val bgPalette = if (mode == ThemeMode.Custom) rememberBgPalette(bgSource) else null
    val colors = themeColorsFor(mode, bgPalette)
    val veilBrush = remember(bgPalette) { photoVeilBrush(bgPalette?.veilBands) }
    val bgBitmap = if (background is ThemeBackground.Image) backgroundBitmap else null
    CompositionLocalProvider(
        LocalMiruExtraColors provides colors.extra,
        LocalMiruOnImage provides (bgBitmap != null),
        LocalMiruLocale provides locale,
        LocalMiruFontFamily provides resolvedFontFamily,
    ) {
        MaterialTheme(
            colorScheme = colors.scheme,
            typography = typography,
            shapes = MiruShapes,
        ) {
            // One stable wrapper for the lifetime of this theme: switching
            // between a photo background and a flat palette must not dispose
            // the caller's subtree (it would drop the shell's sheet/nav state).
            // The layers are conditional, the content slot is not.
            Box(
                modifier = when {
                    bgBitmap != null -> Modifier.fillMaxSize()
                    background is ThemeBackground.Image -> Modifier
                        .fillMaxSize()
                        .background(colors.scheme.background)
                    else -> Modifier
                },
            ) {
                // The full-bleed layer exists only with a real bitmap: an
                // unconditional fillMaxSize Box would also stretch size-wrapping
                // hosts (theme preview tiles nest MiruTheme inside LazyRow items).
                // A requested image that is still loading or failed to decode
                // falls back to the flat palette so transparent chrome never
                // floats over the window background.
                if (bgBitmap != null) {
                    Image(
                        bitmap = bgBitmap,
                        contentDescription = null,
                        modifier = Modifier.matchParentSize(),
                        contentScale = ContentScale.Crop,
                    )
                    // Adaptive veil: alpha per screen band is MEASURED from the
                    // picture (BgPalette.veilBands) so light ink holds 4.5:1
                    // over its brightest pixels. Dark art keeps the thin 0.28,
                    // bright art gets up to 0.64 — and only where it is bright.
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(veilBrush),
                    )
                }
                content()
            }
        }
    }
}

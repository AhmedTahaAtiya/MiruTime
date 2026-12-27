package dev.mirutime.uikit

import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp
import dev.mirutime.uikit.R

// === Type system ===
// Default family for the whole app: Noto Sans. It is the font Google designed
// so that no script renders as "tofu", and it is what Android already uses as
// the system fallback for scripts we cannot bundle (CJK, Arabic, Hebrew,
// Thai, Indic). A title in a Latin/Cyrillic face next to a CJK fallback used
// to look like two unrelated fonts; with Noto the mixed lines stay one voice.
// Bundled files cover Latin + Latin Ext (incl. Vietnamese), Cyrillic + Ext
// and Greek, instanced per weight and un-hinted (Android does not use TT
// hints), OFL licensed. Offline render stays deterministic.
//
// The user can pick another family in Settings; the scale and weights below
// stay the same and only the family changes.
val MiruDefaultFontFamily = FontFamily(
    Font(R.font.noto_sans_regular, FontWeight.Normal),
    Font(R.font.noto_sans_medium, FontWeight.Medium),
    Font(R.font.noto_sans_semibold, FontWeight.SemiBold),
    Font(R.font.noto_sans_bold, FontWeight.Bold),
)

// Noto has tall ascenders/descenders (Cyrillic and Vietnamese diacritics
// need the room), so line height is centred inside the line box instead of
// being trimmed: a stacked accent never clips and one-line labels sit at the
// optical middle of their container in every script.
private val Centered = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

private fun style(
    fontFamily: FontFamily?,
    weight: FontWeight,
    size: Int,
    line: Int,
    tracking: Double = 0.0,
) = TextStyle(
    fontFamily = fontFamily,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = tracking.sp,
    lineHeightStyle = Centered,
)

// Scale (sp / line height). Nothing readable is below 12; 11 is for caps
// micro-labels only. The card meta/num is a deliberate 10 sp exception.
// Every screen takes its text from here — no per-screen fontSize overrides.
//
//   displaySmall  24/30  Bold      cover placeholder initial, big numbers
//   headlineSmall 24/32  Regular   blocking error title (Material3 base size)
//   titleLarge    18/24  Bold      book / screen titles
//   titleMedium   16/22  SemiBold  section + card titles
//   titleSmall    14/20  SemiBold  small titles, list-card titles, stat values
//   bodyLarge     16/24  Regular   long reading text
//   bodyMedium    14/21  Regular   default body
//   bodySmall     12/17  Regular   captions, secondary lines
//   labelLarge    14/20  Medium    buttons, links
//   labelMedium   12/16  Medium    chips, tags, counters
//   labelSmall    11/14  SemiBold  caps eyebrows (+0.5 tracking)
fun miruTypography(fontFamily: FontFamily): Typography = Typography(
    displaySmall = style(fontFamily, FontWeight.Bold, 24, 30),
    headlineSmall = style(fontFamily, FontWeight.Normal, 24, 32),
    titleLarge = style(fontFamily, FontWeight.Bold, 18, 24, tracking = -0.1),
    titleMedium = style(fontFamily, FontWeight.SemiBold, 16, 22),
    titleSmall = style(fontFamily, FontWeight.SemiBold, 14, 20),
    bodyLarge = style(fontFamily, FontWeight.Normal, 16, 24),
    bodyMedium = style(fontFamily, FontWeight.Normal, 14, 21),
    bodySmall = style(fontFamily, FontWeight.Normal, 12, 17),
    labelLarge = style(fontFamily, FontWeight.Medium, 14, 20, tracking = 0.1),
    labelMedium = style(fontFamily, FontWeight.Medium, 12, 16),
    labelSmall = style(fontFamily, FontWeight.SemiBold, 11, 14, tracking = 0.5),
)

val MiruTypography = miruTypography(MiruDefaultFontFamily)

val LocalMiruFontFamily = staticCompositionLocalOf { MiruDefaultFontFamily }

// Card roles. The card typography scale (Bento / Breezy):
// 13.5 title, 11 meta/num/rating, 10 cover-meta. Raw tokens carry no family;
// the public getters apply the theme family at the call site.
internal object MiruCardTypeRaw {
    val Title = style(null, FontWeight.SemiBold, 13, 18).copy(
        fontSize = 13.5.sp,
        // Greedy line breaking: MiruCardTitleText handles cross-script syllable
        // hyphenation and compound wrapping so line 1 stays filled on API 26+.
        lineBreak = LineBreak.Simple,
        hyphens = Hyphens.Auto,
    )
    val Meta = style(null, FontWeight.Normal, 11, 14)
    val Rating = style(null, FontWeight.SemiBold, 11, 14).copy(fontSize = 11.sp)
    // Source chip on a cover: one step smaller than the list meta.
    val CoverMeta = style(null, FontWeight.Normal, 10, 13)
    val Num = style(null, FontWeight.SemiBold, 11, 14)
}

object MiruCardType {
    val Title: TextStyle @Composable get() = MiruCardTypeRaw.Title.withThemeFont()
    val Meta: TextStyle @Composable get() = MiruCardTypeRaw.Meta.withThemeFont()
    val Rating: TextStyle @Composable get() = MiruCardTypeRaw.Rating.withThemeFont()
    val CoverMeta: TextStyle @Composable get() = MiruCardTypeRaw.CoverMeta.withThemeFont()
    val Num: TextStyle @Composable get() = MiruCardTypeRaw.Num.withThemeFont()

    @Composable
    private fun TextStyle.withThemeFont(): TextStyle =
        copy(fontFamily = LocalMiruFontFamily.current)
}

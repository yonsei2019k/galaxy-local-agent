package com.user.localagent.ui

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.user.localagent.runtime.R

/** Shared light palette. Legacy names remain aliases for feature screens using the earlier theme. */
object ZipHapColors {
    val Background = ZipHapTokens.Bg                 // pearl canvas beneath white panels
    val Surface = ZipHapTokens.Surface               // cards, sheets, dialogs
    val Elevated = ZipHapTokens.SurfaceSunken        // quiet inset surface for messages and controls
    val SurfaceSoft = ZipHapTokens.SurfaceSunken     // filled inputs, secondary buttons, tags
    val TextPrimary = ZipHapTokens.Text
    val TextSecondary = ZipHapTokens.TextSub
    /** Visible input and switch outlines on both panel and inset backgrounds. */
    val Outline = Color(0xFF767981)
    /** Shared panel hairline. */
    val OutlineSoft = ZipHapTokens.Divider

    // 2.0 additions.
    val SurfaceSunken = ZipHapTokens.SurfaceSunken
    val Divider = ZipHapTokens.Divider
    /** Disabled text, placeholders and decorative glyphs. */
    val TextFaint = ZipHapTokens.TextFaint
    val Placeholder = ZipHapTokens.TextFaint

    val Cobalt = ZipHapTokens.Cobalt
    val CobaltSoft = ZipHapTokens.CobaltSoft
    val OnCobalt = Color(0xFFFFFFFF)
    val Coral = ZipHapTokens.Coral
    val CoralSoft = ZipHapTokens.CoralSoft
    val Mint = ZipHapTokens.Mint                     // text-safe; also status dots
    val MintSoft = ZipHapTokens.MintSoft
    val Sun = ZipHapTokens.Sun                       // fill only, with TextPrimary on it
    val SunText = ZipHapTokens.SunText
    val SunSoft = ZipHapTokens.SunSoft
    val Lilac = ZipHapTokens.Lilac
    val LilacSoft = ZipHapTokens.LilacSoft
    /** Monochrome UI (2026-11-27): the one action is an ink pill; icon tiles are grey with ink icons. */
    val Ink = ZipHapTokens.Ink
    val OnInk = ZipHapTokens.OnInk
    val Soft = ZipHapTokens.Soft
    val SoftStrong = ZipHapTokens.SoftStrong
    val Error = Color(0xFFC62828)
    val ErrorSoft = Color(0xFFFDE7E7)

    // Keep existing feature screens source-compatible: the old names now map onto the bright palette.
    val DeepNavy = Background
    val NavySurface = Surface
    val NavyElevated = Elevated
    val Periwinkle = Cobalt
}

/*
 * Surface roles: white for anything that floats or groups (cards, sheets, dialogs, menus where Material allows),
 * sunken #F1F3F7 for filled controls (filled TextField, Switch track, tags). Material reads surfaceContainerHighest
 * for filled TextField/Card, surfaceContainerHigh for AlertDialog and surfaceContainerLow for ModalBottomSheet.
 */
private val ZipHapScheme = lightColorScheme(
    primary = ZipHapColors.Ink,
    onPrimary = ZipHapColors.OnInk,
    primaryContainer = ZipHapColors.Soft,
    onPrimaryContainer = ZipHapColors.TextPrimary,
    secondary = ZipHapColors.Coral,
    onSecondary = Color.White,
    secondaryContainer = ZipHapColors.CoralSoft,
    onSecondaryContainer = Color(0xFF8C2A12),
    tertiary = ZipHapColors.Mint,
    onTertiary = Color.White,
    tertiaryContainer = ZipHapColors.MintSoft,
    onTertiaryContainer = Color(0xFF075C43),
    background = ZipHapColors.Background,
    onBackground = ZipHapColors.TextPrimary,
    surface = ZipHapColors.Surface,
    onSurface = ZipHapColors.TextPrimary,
    surfaceVariant = ZipHapColors.SurfaceSunken,
    onSurfaceVariant = ZipHapColors.TextSecondary,
    surfaceTint = ZipHapColors.Ink,
    surfaceBright = Color.White,
    surfaceDim = ZipHapTokens.SoftStrong,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainer = ZipHapColors.Surface,
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = ZipHapColors.SurfaceSunken,
    inverseSurface = ZipHapColors.TextPrimary,
    inverseOnSurface = Color.White,
    inversePrimary = Color(0xFFB9C6FF),
    outline = ZipHapColors.Outline,
    outlineVariant = ZipHapColors.Divider,
    scrim = ZipHapColors.TextPrimary,
    error = ZipHapColors.Error,
    onError = Color.White,
    errorContainer = ZipHapColors.ErrorSoft,
    onErrorContainer = Color(0xFF8C1D18),
)
/**
 * The only place font families are chosen. `ui` is body text and controls (SUIT Variable 2.0.5, weights 400-700 via
 * variation settings); `display` is the large playful accent (Jua, single weight) for the 집순이 name, greeting and
 * empty-state titles. Both are bundled SIL OFL 1.1 fonts (no runtime font network); licenses are in assets/licenses.
 */
@OptIn(ExperimentalTextApi::class)
object ZipFonts {
    private fun suit(weight: Int) = Font(
        R.font.suit_variable,
        weight = FontWeight(weight),
        variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
    )

    val ui: FontFamily = FontFamily(suit(400), suit(500), suit(600), suit(700), suit(800), suit(900))
    val display: FontFamily = FontFamily(Font(R.font.jua_regular))
}

private fun zipStyle(size: Float, weight: Int, lineHeight: Float, tight: Boolean, family: FontFamily = ZipFonts.ui) =
    TextStyle(
        fontFamily = family,
        fontWeight = FontWeight(weight),
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        letterSpacing = if (tight) ZipHapTokens.LsTight.em else 0.sp,
    )

/** Large headings (2026-11-27): SUIT 800 at -0.035em. Jua stays only for the character's name. */
private fun zipDisplay(size: Float, lineHeight: Float) =
    zipStyle(size, ZipHapTokens.FwHeavy, lineHeight, tight = false).copy(letterSpacing = ZipHapTokens.LsDisplay.em)

private fun headingLine(size: Float) = size * ZipHapTokens.LhTight

/**
 * Design 2.0 type scale (2026-12-05): the only four sizes the shared components use. Values come from the `type`
 * tokens, the same as the web `--type-*` variables: display 28/900, title 17/700, body 15/400 (strong 600 for row
 * titles), small 12/400 (strong 600 for chips and labels).
 */
object ZipType {
    val Display: TextStyle = zipStyle(
        ZipHapTokens.TypeDisplaySize.value, ZipHapTokens.TypeDisplayWeight, ZipHapTokens.TypeDisplayLine.value, tight = false,
    ).copy(letterSpacing = ZipHapTokens.LsDisplay.em)
    val Title: TextStyle = zipStyle(
        ZipHapTokens.TypeTitleSize.value, ZipHapTokens.TypeTitleWeight, ZipHapTokens.TypeTitleLine.value, tight = true,
    )
    val Body: TextStyle = zipStyle(
        ZipHapTokens.TypeBodySize.value, ZipHapTokens.TypeBodyWeight, ZipHapTokens.TypeBodyLine.value, tight = false,
    )
    val BodyStrong: TextStyle = Body.copy(fontWeight = FontWeight(ZipHapTokens.TypeBodyWeightStrong))
    val Small: TextStyle = zipStyle(
        ZipHapTokens.TypeSmallSize.value, ZipHapTokens.TypeSmallWeight, ZipHapTokens.TypeSmallLine.value, tight = false,
    )
    val SmallStrong: TextStyle = Small.copy(fontWeight = FontWeight(ZipHapTokens.TypeSmallWeightStrong))
}

/**
 * Token type scale: hero 28, screen title 24/700 (headlineSmall), title 20/700 (titleLarge), subtitle 17/700
 * (titleMedium), body 15/400 line 24 (bodyLarge; bodyMedium is the same size with a denser 22 line for UI copy),
 * small 13 (bodySmall), caption 12/500 (labelSmall). labelLarge 15/700 is the button label and labelMedium 13/700
 * the section title. Headings use the tight letter spacing; Korean body text keeps 0.
 */
private val ZipHapTypography = run {
    val bold = ZipHapTokens.FwBold
    val medium = ZipHapTokens.FwMedium
    val regular = ZipHapTokens.FwRegular
    Typography(
        displayLarge = zipDisplay(40f, 48f),
        displayMedium = zipDisplay(34f, 42f),
        displaySmall = zipDisplay(28f, headingLine(28f)),
        headlineLarge = zipDisplay(28f, headingLine(28f)),
        headlineMedium = zipDisplay(26f, headingLine(26f)),
        headlineSmall = zipDisplay(24f, headingLine(24f)),
        titleLarge = zipDisplay(20f, headingLine(20f)),
        titleMedium = zipStyle(17f, bold, 23f, tight = true),
        titleSmall = zipStyle(15f, bold, 21f, tight = false),
        bodyLarge = zipStyle(15f, regular, 15f * ZipHapTokens.LhBody, tight = false),
        bodyMedium = zipStyle(15f, regular, 22f, tight = false),
        bodySmall = zipStyle(13f, regular, 19f, tight = false),
        labelLarge = zipStyle(15f, bold, 20f, tight = false),
        labelMedium = zipStyle(13f, bold, 18f, tight = false),
        labelSmall = zipStyle(12f, medium, 16f, tight = false),
    )
}

private val ZipHapShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(ZipHapTokens.RadiusChip),
    medium = RoundedCornerShape(ZipHapTokens.RadiusControl),
    large = RoundedCornerShape(ZipHapTokens.RadiusCard),
    extraLarge = RoundedCornerShape(ZipHapTokens.RadiusSheet),
)

/** Fixed brand theme with readable bundled Korean and Latin typography. */
@Composable
fun ZipHapTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ZipHapScheme,
        typography = ZipHapTypography,
        shapes = ZipHapShapes,
        content = content
    )
}

/** Compact feature-page heading; the chat workspace supplies its own single-row header. */
@Composable
fun ZipHapHeader(
    title: String,
    status: String,
    busy: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        if (status.isNotBlank() || busy) Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(11.dp), color = ZipHapColors.Cobalt, strokeWidth = 1.5.dp)
            }
            Text(status, style = MaterialTheme.typography.bodySmall, color = ZipHapColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
/** Shared panel for settings, saved items and other grouped content. */
@Composable
fun ZipHapCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        border = androidx.compose.foundation.BorderStroke(1.dp, ZipHapColors.Divider),
        color = ZipHapColors.Surface,
        contentColor = ZipHapColors.TextPrimary,
    ) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
internal fun ZipHapSectionTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun ZipHapStatusTag(
    label: String,
    color: Color = ZipStatusTone.Neutral.content,
    background: Color = ZipStatusTone.Neutral.background,
) {
    // Same pill as ZipStatusChip; the neutral default stays visible on grey cards as well as on white pages.
    Surface(shape = CircleShape, color = background, contentColor = color) {
        Text(label, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

/** Assistant prose stays full-width; only the user's message receives a quiet gray bubble. */
@Composable
fun ZipHapChatBubble(text: String, fromUser: Boolean, modifier: Modifier = Modifier) {
    if (fromUser) {
        Row(modifier.fillMaxWidth().padding(start = 40.dp), horizontalArrangement = Arrangement.End) {
            Surface(shape = RoundedCornerShape(20.dp), color = ZipHapColors.Elevated, contentColor = ZipHapColors.TextPrimary) {
                SelectionContainer {
                    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 11.dp), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    } else {
        SelectionContainer(modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            MarkdownText(text, Modifier.fillMaxWidth())
        }
    }
}
/** Empty state with an optional caller supplied next step. */
@Composable
fun ZipHapEmptyState(
    icon: ImageVector,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null
) {
    ZipHapCard(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp).defaultMinSize(minHeight = 132.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(Modifier.size(56.dp).background(ZipHapColors.CobaltSoft, RoundedCornerShape(18.dp)), contentAlignment = Alignment.Center) {
                androidx.compose.material3.Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = ZipHapColors.Cobalt,
                    modifier = Modifier.size(28.dp)
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(5.dp))
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = ZipHapColors.TextSecondary,
                textAlign = TextAlign.Center
            )
            action?.let {
                Spacer(Modifier.height(14.dp))
                it()
            }
        }
    }
}




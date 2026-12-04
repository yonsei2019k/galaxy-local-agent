package com.user.localagent.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SheetState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.user.localagent.runtime.R
import kotlin.math.pow

/*
 * Shared building blocks for native screens.
 *
 * Design 2.0 (2026-12-05, plan .local/sdd/2026-12-05-design-v2) keeps six components with the same names and
 * sizes as the web parts in web-ui/src/ui/:
 *   1. ZipTopBar      <-> TopBar      left menu/back button, centre slot, one optional right action
 *   2. ZipLargeTitle  <-> LargeTitle  28/900 heading
 *   3. ZipListRow     <-> ListRow     clay icon 28, title, secondary text, one right slot (chip, value or chevron),
 *      ZipListGroup   <-> ListGroup   light grey group, no dividers, 4 between rows and 24 between groups
 *   4. ZipStatusChip  <-> StatusChip  ok / attention / neutral
 *   5. ZipPill        <-> Pill        primary (black) and secondary (light grey), regular 48 or small 36
 *   6. ZipSheet       <-> Sheet       drag handle, title, list rows
 * Icon rule: clay icons (`zi_clay_*`) only at the leading edge of list rows and in empty states; black line icons
 * (`zi_*`, stroke 1.8) only inside buttons. ZipIconTile and the ZipTone tiles are deprecated; Phase 3 removes the
 * remaining uses (scripts/design-icon-rule-report.py counts them).
 */

// ---------------------------------------------------------------------------------------------------------------
// Tones and color math
// ---------------------------------------------------------------------------------------------------------------

/**
 * Role tone for icon tiles and soft chips: [soft] is the tile background and [content] the icon/text color on it.
 * Every pair is at least 4.5:1 so the same pair can carry text (token coral-text is #B83C1D for that reason).
 * Deprecated by design 2.0: list rows lead with clay icons instead of toned tiles.
 */
enum class ZipTone(val soft: Color, val content: Color) {
    Cobalt(ZipHapTokens.CobaltSoft, ZipHapTokens.CobaltText),
    Coral(ZipHapTokens.CoralSoft, ZipHapTokens.CoralText),
    Mint(ZipHapTokens.MintSoft, ZipHapTokens.MintText),
    Sun(ZipHapTokens.SunSoft, ZipHapTokens.SunText),
    Lilac(ZipHapTokens.LilacSoft, ZipHapTokens.LilacText),
    Neutral(ZipHapTokens.SurfaceSunken, ZipHapTokens.TextSub),
}

/**
 * The one status chip palette (design 2.0 `status-*` tokens, same as the web StatusChip). Ok: 연결됨/허용됨/끝남;
 * Attention: 확인 필요 (soft amber, not an alarm); Neutral: 연결 안 됨/권한 필요 and plain labels. Every pair carries
 * text at >= 4.5:1 and every fill differs from the white page and the grey group.
 */
enum class ZipStatusTone(val background: Color, val content: Color) {
    Ok(ZipHapTokens.StatusOkSoft, ZipHapTokens.StatusOk),
    Attention(ZipHapTokens.StatusAttentionSoft, ZipHapTokens.StatusAttention),
    Neutral(ZipHapTokens.StatusNeutralSoft, ZipHapTokens.StatusNeutral),
}

/** A short status label and how it should look. */
data class ZipStatus(val label: String, val tone: ZipStatusTone = ZipStatusTone.Neutral)

/** List row metrics (design 2.0): same numbers as `.zu-row` in web-ui/src/ui/ui.css. */
object ZipListRowStyle {
    val MinHeight: Dp = ZipHapTokens.RowMinHeight
    /** Clay icon at the leading edge. */
    val IconSize: Dp = ZipHapTokens.ClayIcon
    val TitleSize = ZipHapTokens.TypeBodySize
    const val TitleWeight = ZipHapTokens.TypeBodyWeightStrong
    /** Gap between rows inside one group; rows are never separated by lines. */
    val RowGap: Dp = ZipHapTokens.RowGap
    /** Gap between groups. */
    val GroupGap: Dp = ZipHapTokens.GroupGap
    val HorizontalPadding: Dp = ZipHapTokens.Space3
    val IconGap: Dp = ZipHapTokens.Space3
}

/** Pill colors and sizes (design 2.0): primary is black, secondary is the light grey of groups. */
object ZipPillStyle {
    val RegularHeight: Dp = ZipHapTokens.PillHeight
    val SmallHeight: Dp = ZipHapTokens.PillSmallHeight
    val TouchTarget: Dp = ZipHapTokens.TouchMin
    val Primary: Color = ZipHapTokens.Primary
    val OnPrimary: Color = ZipHapTokens.OnPrimary
    /** Secondary pill on the white page. */
    val OnPage: Color = ZipHapTokens.Group
    /** Secondary pill inside a grey group, one step darker so it stays visible. */
    val OnGroup: Color = ZipHapTokens.GroupPressed
    val Content: Color = ZipHapTokens.TextStrong
}

enum class ZipPillKind { Primary, Secondary }

enum class ZipPillSize { Regular, Small }

/** WCAG 2.x relative luminance of an opaque sRGB color. */
internal fun zipRelativeLuminance(color: Color): Double {
    fun channel(value: Float): Double {
        val c = value.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
}

/** WCAG 2.x contrast ratio between two opaque colors (1.0 to 21.0). */
internal fun zipContrastRatio(a: Color, b: Color): Double {
    val la = zipRelativeLuminance(a)
    val lb = zipRelativeLuminance(b)
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}

/**
 * Draws token shadow layers ([ZipHapTokens.ShadowCard], [ZipHapTokens.ShadowSheet], [ZipHapTokens.ShadowFloat])
 * behind the element, matching the CSS box-shadow values. Apply before `clip`/`background`.
 */
fun Modifier.zipShadow(layers: List<ZipShadow>, shape: Shape): Modifier =
    layers.fold(this) { modifier, layer ->
        modifier.dropShadow(shape, Shadow(radius = layer.blur, color = layer.color, offset = DpOffset(0.dp, layer.offsetY)))
    }

// ---------------------------------------------------------------------------------------------------------------
// Icons and illustrations
// ---------------------------------------------------------------------------------------------------------------

/** Tintable duotone icon (`R.drawable.zi_*`). Pass `contentDescription = null` when a label next to it says the same. */
@Composable
fun ZipIcon(
    @DrawableRes icon: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    size: Dp = 24.dp,
) {
    Icon(painterResource(icon), contentDescription, modifier.size(size), tint = tint)
}

/** Fixed-color spot illustration (`R.drawable.zi_ill_*`). Never tinted; null description marks it decorative. */
@Composable
fun ZipIllustration(
    @DrawableRes illustration: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    Image(painterResource(illustration), contentDescription, modifier)
}

/**
 * Tile colors in the monochrome UI (2026-11-27, same rule as the web): a grey tile with an ink icon. Coral keeps its
 * tint because it means "needs the owner" or a failure; the other tones only named a category.
 */
internal fun zipTileColors(tone: ZipTone): Pair<Color, Color> =
    if (tone == ZipTone.Coral) tone.soft to tone.content else ZipHapColors.Soft to ZipHapColors.TextPrimary

/**
 * 40dp rounded tile (radius 12): grey background and a 22dp duotone ink icon (coral tone keeps its tint).
 *
 * Deprecated (design 2.0): list rows lead with a clay icon ([ZipListRow] `clay`), buttons hold plain line icons.
 * Not annotated with @Deprecated so the build stays warning-free while Phase 3 moves the remaining callers;
 * scripts/design-icon-rule-report.py counts them and must reach 0 before this function is deleted.
 */
@Composable
fun ZipIconTile(
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    tone: ZipTone = ZipTone.Cobalt,
    contentDescription: String? = null,
    size: Dp = ZipHapTokens.IconTile,
    iconSize: Dp = 22.dp,
) {
    val (background, content) = zipTileColors(tone)
    Box(
        modifier.size(size).clip(RoundedCornerShape(ZipHapTokens.RadiusTile)).background(background),
        contentAlignment = Alignment.Center,
    ) {
        ZipIcon(icon, contentDescription, tint = content, size = iconSize)
    }
}

/**
 * Security tile for approval, sign-in, payment and vault surfaces: a dark rounded tile holding the metal lock
 * (`R.drawable.zi_ill_metal_lock`, fixed gradient colors, never tinted). Decorative; the text next to it carries the meaning.
 */
@Composable
fun ZipMetalLockTile(modifier: Modifier = Modifier, size: Dp = 36.dp) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(ZipHapTokens.RadiusTile)).background(ZipHapTokens.Night),
        contentAlignment = Alignment.Center,
    ) {
        ZipIllustration(com.user.localagent.runtime.R.drawable.zi_ill_metal_lock, contentDescription = null, modifier = Modifier.size(size * 0.82f))
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Screen, titles and sections
// ---------------------------------------------------------------------------------------------------------------

/** 2. Large title (design 2.0): 28/900, marked as a heading. Same as the web `LargeTitle`. */
@Composable
fun ZipLargeTitle(text: String, modifier: Modifier = Modifier, subtitle: String? = null) {
    if (subtitle == null) {
        Text(text, modifier.semantics { heading() }, style = ZipType.Display, color = ZipHapTokens.TextStrong)
    } else {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(ZipHapTokens.Space1)) {
            Text(text, Modifier.semantics { heading() }, style = ZipType.Display, color = ZipHapTokens.TextStrong)
            Text(subtitle, style = ZipType.Body, color = ZipHapTokens.TextSecondary)
        }
    }
}

/** What the left button of [ZipTopBar] does: open the drawer or go back. */
enum class ZipTopBarLeading { Menu, Back }

/**
 * Round light grey icon button: a 40dp circle drawn inside a 48dp touch target, holding one black line icon.
 * Used for the top bar buttons; [description] is the spoken label.
 */
@Composable
fun ZipIconButton(
    @DrawableRes icon: Int,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(
        modifier.minimumInteractiveComponentSize()
            .size(ZipHapTokens.IconButton)
            .clip(RoundedCornerShape(ZipHapTokens.RadiusPill))
            .background(ZipHapTokens.Group)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.45f),
        contentAlignment = Alignment.Center,
    ) {
        ZipIcon(icon, contentDescription = description, tint = ZipHapTokens.TextStrong, size = 20.dp)
    }
}

/**
 * 1. Top bar (design 2.0): left menu or back button, a centre slot and at most one right action, 56dp high.
 * Same as the web `TopBar`. Put [ZipTopBarTitle] (or the character) in [center]; [action] is one icon button or
 * one small pill. [leadingModifier] carries the left button's test tag.
 */
@Composable
fun ZipTopBar(
    leading: ZipTopBarLeading,
    onLeading: () -> Unit,
    leadingDescription: String,
    modifier: Modifier = Modifier,
    leadingModifier: Modifier = Modifier,
    center: (@Composable () -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = ZipHapTokens.TopBarHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ZipHapTokens.Space2),
    ) {
        val icon = if (leading == ZipTopBarLeading.Menu) R.drawable.zi_menu else R.drawable.zi_back
        ZipIconButton(icon, leadingDescription, onLeading, leadingModifier)
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { center?.invoke() }
        if (action != null) action() else Spacer(Modifier.size(ZipHapTokens.TouchMin))
    }
}

/** Title text for the centre of [ZipTopBar]: 17/700, one line, a heading. */
@Composable
fun ZipTopBarTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.semantics { heading() },
        style = ZipType.Title,
        color = ZipHapTokens.TextStrong,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 4. Status chip (design 2.0): short plain words in a soft pill, 24dp high, small strong text. Same as the web `StatusChip`. */
@Composable
fun ZipStatusChip(label: String, tone: ZipStatusTone = ZipStatusTone.Neutral, modifier: Modifier = Modifier) {
    Box(
        modifier.heightIn(min = ZipHapTokens.ChipHeight).clip(RoundedCornerShape(ZipHapTokens.RadiusPill))
            .background(tone.background).padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = ZipType.SmallStrong, color = tone.content, maxLines = 1)
    }
}

@Composable
fun ZipStatusChip(status: ZipStatus, modifier: Modifier = Modifier) = ZipStatusChip(status.label, status.tone, modifier)

/** Container and content colors of a pill. */
internal fun zipPillColors(kind: ZipPillKind, onGroup: Boolean, destructive: Boolean = false): Pair<Color, Color> = when {
    destructive -> ZipHapColors.Coral to Color.White
    kind == ZipPillKind.Primary -> ZipPillStyle.Primary to ZipPillStyle.OnPrimary
    onGroup -> ZipPillStyle.OnGroup to ZipPillStyle.Content
    else -> ZipPillStyle.OnPage to ZipPillStyle.Content
}

/**
 * Visual-only small secondary pill. Use it inside a row that is itself the button, so the row carries the touch
 * target and the click label. [onGroup] picks the darker grey for pills inside a grey group.
 */
@Composable
fun ZipPillLabel(text: String, modifier: Modifier = Modifier, onGroup: Boolean = false) {
    val (container, content) = zipPillColors(ZipPillKind.Secondary, onGroup)
    Box(
        modifier.heightIn(min = ZipPillStyle.SmallHeight).clip(RoundedCornerShape(ZipHapTokens.RadiusPill))
            .background(container).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = ZipType.BodyStrong, color = content, maxLines = 1)
    }
}

/**
 * 5. Pill button (design 2.0): [ZipPillKind.Primary] is black with white text, [ZipPillKind.Secondary] light grey
 * ([onGroup] = one step darker inside a grey group). Regular is 48dp, Small is drawn 36dp inside a 48dp touch
 * target. An optional black line [icon] sits before the label. Same as the web `Pill`.
 * [destructive] keeps the existing coral confirm style for delete and similar steps.
 */
@Composable
fun ZipPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ZipPillKind = ZipPillKind.Primary,
    size: ZipPillSize = ZipPillSize.Regular,
    enabled: Boolean = true,
    onGroup: Boolean = false,
    fullWidth: Boolean = false,
    @DrawableRes icon: Int? = null,
    contentDescription: String? = null,
    destructive: Boolean = false,
) {
    val (container, content) = zipPillColors(kind, onGroup, destructive)
    val height = if (size == ZipPillSize.Regular) ZipPillStyle.RegularHeight else ZipPillStyle.SmallHeight
    val label = if (contentDescription == null) Modifier else Modifier.clearAndSetSemantics { this.contentDescription = contentDescription }
    Row(
        (if (fullWidth) modifier.fillMaxWidth() else modifier)
            .minimumInteractiveComponentSize()
            .heightIn(min = height)
            .clip(RoundedCornerShape(ZipHapTokens.RadiusPill))
            .background(container)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (size == ZipPillSize.Regular) 20.dp else 14.dp)
            .alpha(if (enabled) 1f else 0.45f),
        horizontalArrangement = Arrangement.spacedBy(ZipHapTokens.Space2, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { ZipIcon(it, contentDescription = null, tint = content, size = 20.dp) }
        Text(text, label, style = ZipType.BodyStrong, color = content, maxLines = 1, textAlign = TextAlign.Center)
    }
}

/** Title style of list rows: body 15 at the strong weight 600. */
@Composable
fun zipRowTitleStyle() = ZipType.BodyStrong

/** Small grey bold section title (13/700, text-sub) placed above its card. */
@Composable
fun ZipSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.semantics { heading() },
        style = MaterialTheme.typography.labelMedium,
        color = ZipHapColors.TextSecondary,
    )
}

/**
 * Full screen on the page color with a large title header (no app bar line). With [onBack] a 48dp back button row
 * sits above the title; [actions] go on the right of that row (or of the title when there is no back button).
 * Content is a column with the 16dp gutter and 24dp between sections. When [scrollable] is false the column fills
 * the remaining height and the caller scrolls (use this to host a LazyColumn). Window insets are left to the host.
 */
@Composable
fun ZipScreen(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    scrollable: Boolean = true,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxSize().background(ZipHapColors.Background)) {
        if (onBack != null) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    ZipIcon(R.drawable.zi_back, contentDescription = "뒤로", tint = ZipHapColors.TextPrimary)
                }
                Spacer(Modifier.weight(1f))
                actions()
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(
                start = ZipHapTokens.Gutter,
                end = if (onBack == null) 4.dp else ZipHapTokens.Gutter,
                top = if (onBack == null) 20.dp else 4.dp,
                bottom = 12.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ZipLargeTitle(title)
                subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ZipHapColors.TextSecondary) }
            }
            if (onBack == null) actions()
        }
        val body = Modifier.fillMaxWidth().weight(1f)
        Column(
            (if (scrollable) body.verticalScroll(scrollState) else body)
                .padding(start = ZipHapTokens.Gutter, end = ZipHapTokens.Gutter, top = 4.dp, bottom = ZipHapTokens.SpaceSection),
            verticalArrangement = Arrangement.spacedBy(ZipHapTokens.SpaceSection),
            content = content,
        )
    }
}

/**
 * A section title and its panel use the same spacing and shape as the other page groups.
 * Rows inside bring their own 16dp padding; separate them with [ZipInsetDivider] only. For free text or forms pass
 * `contentPadding = PaddingValues(16.dp)`.
 */
@Composable
fun ZipSection(
    title: String? = null,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = ZipSectionRowPadding,
    rowGap: Dp = if (contentPadding == ZipSectionRowPadding) ZipListRowStyle.RowGap else 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        title?.let { ZipSectionTitle(it, Modifier.padding(horizontal = 4.dp)) }
        ZipCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(contentPadding), verticalArrangement = Arrangement.spacedBy(rowGap), content = content)
        }
    }
}

/** Default padding of a [ZipSection] that holds rows. */
val ZipSectionRowPadding = PaddingValues(vertical = 6.dp)

/** Small visual gap between rows in a shared gray section. */
@Composable
fun ZipInsetDivider(modifier: Modifier = Modifier, inset: Dp = ZipHapTokens.Space4) {
    Spacer(modifier.padding(horizontal = inset).height(2.dp))
}

@Composable
internal fun ZipMenuIcon(@DrawableRes icon: Int, tone: ZipTone, size: Dp = ZipListRowStyle.IconSize) {
    val clay = when (icon) {
        R.drawable.zi_link, R.drawable.zi_group -> R.drawable.zi_clay_contacts
        R.drawable.zi_calendar -> R.drawable.zi_clay_calendar
        R.drawable.zi_search -> R.drawable.zi_clay_explore
        R.drawable.zi_history, R.drawable.zi_download, R.drawable.zi_folder -> R.drawable.zi_clay_archive
        R.drawable.zi_microphone -> R.drawable.zi_clay_mic
        R.drawable.zi_settings, R.drawable.zi_shield -> R.drawable.zi_clay_settings
        R.drawable.zi_image -> R.drawable.zi_clay_image
        R.drawable.zi_sparkle -> R.drawable.zi_clay_sparkle
        else -> null
    }
    if (clay == null || tone == ZipTone.Coral) {
        ZipIconTile(icon, tone = tone, size = size, iconSize = 20.dp)
    } else {
        ZipIllustration(clay, null, Modifier.size(size))
    }
}


// ---------------------------------------------------------------------------------------------------------------
// Rows
// ---------------------------------------------------------------------------------------------------------------

/** The one thing on the right of a [ZipListRow]: a status chip, a short value or a chevron. */
sealed interface ZipListRowTrailing {
    data class Chip(val status: ZipStatus) : ZipListRowTrailing
    data class Value(val text: String) : ZipListRowTrailing
    data object Chevron : ZipListRowTrailing
}

@Composable
private fun ZipRowLayout(
    title: String,
    subtitle: String?,
    leading: (@Composable () -> Unit)?,
    enabled: Boolean,
    modifier: Modifier,
    trailing: @Composable (() -> Unit)?,
    showChevron: Boolean,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = ZipListRowStyle.MinHeight)
            .padding(horizontal = ZipListRowStyle.HorizontalPadding, vertical = 6.dp)
            .alpha(if (enabled) 1f else 0.45f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ZipListRowStyle.IconGap),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = zipRowTitleStyle(), color = ZipHapTokens.TextStrong)
            subtitle?.let { Text(it, style = ZipType.Small, color = ZipHapTokens.TextSecondary) }
        }
        trailing?.invoke()
        if (showChevron) ZipIcon(R.drawable.zi_chevron_right, contentDescription = null, tint = ZipHapTokens.TextSecondary, size = 20.dp)
    }
}

/**
 * 3. Grouped list row (design 2.0): optional clay icon (28dp, `R.drawable.zi_clay_*`) at the leading edge, title
 * (15/600), optional secondary text (12) and at most one [trailing] item. With [onClick] the whole row is one button
 * and shows a chevron unless [trailing] says otherwise; disabled rows are dimmed and not clickable.
 * Put rows in a [ZipListGroup]. Same as the web `ListRow`.
 */
@Composable
fun ZipListRow(
    title: String,
    modifier: Modifier = Modifier,
    @DrawableRes clay: Int? = null,
    secondary: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: ZipListRowTrailing? = if (onClick != null) ZipListRowTrailing.Chevron else null,
    enabled: Boolean = true,
    onClickLabel: String? = null,
) {
    val click = if (onClick != null) {
        Modifier.clip(RoundedCornerShape(ZipHapTokens.Space4))
            .clickable(enabled = enabled, onClickLabel = onClickLabel, role = Role.Button, onClick = onClick)
    } else Modifier
    val end: (@Composable () -> Unit)? = when (trailing) {
        is ZipListRowTrailing.Chip -> ({ ZipStatusChip(trailing.status) })
        is ZipListRowTrailing.Value -> ({ Text(trailing.text, style = ZipType.Body, color = ZipHapTokens.TextSecondary, maxLines = 1) })
        ZipListRowTrailing.Chevron, null -> null
    }
    ZipRowLayout(
        title, secondary,
        clay?.let { icon -> { ZipIllustration(icon, contentDescription = null, modifier = Modifier.size(ZipListRowStyle.IconSize)) } },
        enabled, modifier.then(click), end, showChevron = trailing == ZipListRowTrailing.Chevron,
    )
}

/**
 * A group of [ZipListRow]s on the light grey `group` color (radius 20), 4dp between rows and no dividers.
 * Separate groups by 24dp ([ZipListRowStyle.GroupGap]). [label] is an optional small heading above the group.
 * Same as the web `ListGroup`.
 */
@Composable
fun ZipListGroup(
    modifier: Modifier = Modifier,
    label: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ZipHapTokens.Space2)) {
        label?.let {
            Text(it, Modifier.padding(horizontal = ZipListRowStyle.HorizontalPadding).semantics { heading() },
                style = ZipType.SmallStrong, color = ZipHapTokens.TextSecondary)
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(ZipHapTokens.RadiusCard)).background(ZipHapTokens.Group)
                .padding(ZipListRowStyle.RowGap),
            verticalArrangement = Arrangement.spacedBy(ZipListRowStyle.RowGap),
            content = content,
        )
    }
}

/**
 * Legacy list row with a line icon on a tone tile (mapped to a clay icon where one exists, see [ZipMenuIcon]).
 * Design 2.0 replaces it with [ZipListRow]; Phase 3 moves the remaining callers.
 */
@Composable
fun ZipRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    @DrawableRes icon: Int? = null,
    iconTone: ZipTone = ZipTone.Cobalt,
    trailing: @Composable (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    showChevron: Boolean = onClick != null,
    enabled: Boolean = true,
) {
    val click = if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier
    ZipRowLayout(title, subtitle, icon?.let { { ZipMenuIcon(it, iconTone) } }, enabled, modifier.then(click), trailing, showChevron)
}

/** Ink switch colors (monochrome); the unchecked track keeps a 3:1 outline so the control stays visible on white. */
@Composable
fun zipSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = Color.White,
    checkedTrackColor = ZipHapColors.Ink,
    checkedBorderColor = Color.Transparent,
    checkedIconColor = ZipHapColors.Ink,
    uncheckedThumbColor = ZipHapColors.Outline,
    uncheckedTrackColor = ZipHapColors.SurfaceSunken,
    uncheckedBorderColor = ZipHapColors.Outline,
)

/** Row with a trailing ink switch; the whole row toggles (Role.Switch), so the touch target is the full row. */
@Composable
fun ZipSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    @DrawableRes icon: Int? = null,
    iconTone: ZipTone = ZipTone.Cobalt,
    enabled: Boolean = true,
) {
    ZipRowLayout(
        title, subtitle, icon?.let { { ZipMenuIcon(it, iconTone) } }, enabled,
        modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
        trailing = { Switch(checked = checked, onCheckedChange = null, enabled = enabled, colors = zipSwitchColors()) },
        showChevron = false,
    )
}

// ---------------------------------------------------------------------------------------------------------------
// Buttons (kept names; they draw the design 2.0 pill)
// ---------------------------------------------------------------------------------------------------------------

/** Primary action: [ZipPill] primary (coral when [destructive]), regular 48dp, full width by default. */
@Composable
fun ZipPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fullWidth: Boolean = true,
    destructive: Boolean = false,
    @DrawableRes icon: Int? = null,
) = ZipPill(text, onClick, modifier, ZipPillKind.Primary, ZipPillSize.Regular, enabled = enabled, fullWidth = fullWidth,
    icon = icon, destructive = destructive)

/** Secondary action: [ZipPill] secondary (light grey), regular 48dp, full width by default. */
@Composable
fun ZipSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fullWidth: Boolean = true,
    @DrawableRes icon: Int? = null,
) = ZipPill(text, onClick, modifier, ZipPillKind.Secondary, ZipPillSize.Regular, enabled = enabled, fullWidth = fullWidth, icon = icon)

/** Low-emphasis text action in ink, at least 48dp tall. */
@Composable
fun ZipTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        shape = RoundedCornerShape(ZipHapTokens.RadiusChip),
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (destructive) ZipTone.Coral.content else ZipHapColors.TextPrimary,
            disabledContentColor = ZipHapColors.TextFaint,
        ),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

// ---------------------------------------------------------------------------------------------------------------
// Text field
// ---------------------------------------------------------------------------------------------------------------

/**
 * Filled input: sunken fill, no border or indicator line, radius 16; focus draws a 2dp cobalt ring (error: 2dp red).
 * Placeholder uses [ZipHapColors.Placeholder] (4.61:1 on the fill). [label] floats inside the field.
 */
@Composable
fun ZipTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    @DrawableRes leadingIcon: Int? = null,
    trailing: @Composable (() -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(ZipHapTokens.RadiusControl)
    val ring = when {
        isError -> ZipHapColors.Error
        focused -> ZipHapColors.Cobalt
        else -> Color.Transparent
    }
    val none = Color.Transparent
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth().border(2.dp, ring, shape),
        enabled = enabled,
        readOnly = readOnly,
        textStyle = MaterialTheme.typography.bodyMedium,
        label = label?.let { { Text(it) } },
        placeholder = placeholder?.let { { Text(it, color = ZipHapColors.Placeholder) } },
        leadingIcon = leadingIcon?.let { { ZipIcon(it, contentDescription = null, tint = ZipHapColors.TextSecondary, size = 22.dp) } },
        trailingIcon = trailing,
        supportingText = supportingText?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        minLines = minLines,
        interactionSource = interaction,
        shape = shape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = ZipHapColors.SurfaceSunken,
            unfocusedContainerColor = ZipHapColors.SurfaceSunken,
            disabledContainerColor = ZipHapColors.SurfaceSunken,
            errorContainerColor = ZipHapColors.SurfaceSunken,
            focusedIndicatorColor = none,
            unfocusedIndicatorColor = none,
            disabledIndicatorColor = none,
            errorIndicatorColor = none,
            cursorColor = ZipHapColors.Cobalt,
            focusedLabelColor = ZipHapTokens.CobaltText,
            unfocusedLabelColor = ZipHapColors.TextSecondary,
            focusedTextColor = ZipHapColors.TextPrimary,
            unfocusedTextColor = ZipHapColors.TextPrimary,
            disabledTextColor = ZipHapColors.TextFaint,
            focusedSupportingTextColor = ZipHapColors.TextSecondary,
            unfocusedSupportingTextColor = ZipHapColors.TextSecondary,
            errorSupportingTextColor = ZipHapColors.Error,
            errorLabelColor = ZipHapColors.Error,
        ),
    )
}

// ---------------------------------------------------------------------------------------------------------------
// Bottom sheet
// ---------------------------------------------------------------------------------------------------------------

/**
 * 6. Bottom sheet (design 2.0): white, top radius 20, a 36x4 drag handle, an optional [title] (17/700) and list rows
 * (put [ZipListRow]s in the content, or a [ZipListGroup]). Used in place of AlertDialog. Same as the web `Sheet`.
 * [actions] render as a full-width row under the content (put ZipSecondaryButton/ZipPrimaryButton
 * with `Modifier.weight(1f)` and `fullWidth = false`). To animate closing from a button, call
 * `scope.launch { sheetState.hide() }.invokeOnCompletion { onDismissRequest() }` with the passed [sheetState].
 * The body scrolls when it is taller than the sheet; pass `scrollable = false` when the content hosts a LazyColumn.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ZipSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    actions: (@Composable RowScope.() -> Unit)? = null,
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = ZipHapTokens.RadiusCard, topEnd = ZipHapTokens.RadiusCard),
        containerColor = ZipHapTokens.Page,
        contentColor = ZipHapTokens.TextStrong,
        tonalElevation = 0.dp,
        scrimColor = ZipHapColors.TextPrimary.copy(alpha = 0.32f),
        dragHandle = {
            BottomSheetDefaults.DragHandle(
                width = ZipHapTokens.SheetHandleWidth,
                height = ZipHapTokens.SheetHandleHeight,
                color = ZipHapTokens.GroupPressed,
            )
        },
    ) {
        val panelOpacity = animateFloatAsState(
            targetValue = if (sheetState.targetValue == SheetValue.Hidden) 0.9f else 1f,
            animationSpec = tween(ZipHapTokens.MotionBaseMs, easing = ZipEaseOut),
            label = "sheet opacity",
        )
        val body = Modifier.fillMaxWidth().graphicsLayer { alpha = panelOpacity.value }
        Column(
            (if (scrollable) body.verticalScroll(rememberScrollState()) else body)
                .padding(start = ZipHapTokens.Gutter, end = ZipHapTokens.Gutter, bottom = ZipHapTokens.Space6),
            verticalArrangement = Arrangement.spacedBy(ZipHapTokens.Space3),
        ) {
            title?.let {
                Text(it, Modifier.padding(horizontal = ZipListRowStyle.HorizontalPadding).semantics { heading() },
                    style = ZipType.Title, color = ZipHapTokens.TextStrong)
            }
            content()
            actions?.let {
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(ZipHapTokens.Space2),
                    verticalAlignment = Alignment.CenterVertically,
                    content = it,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Empty state
// ---------------------------------------------------------------------------------------------------------------

/** Empty screen or section: a spot illustration (decorative), heavy SUIT title, grey body (omitted when blank) and an optional action. */
@Composable
fun ZipEmptyState(
    @DrawableRes illustration: Int,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = ZipHapTokens.Space6, vertical = ZipHapTokens.Space7),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ZipIllustration(illustration, contentDescription = null, modifier = Modifier.size(width = 160.dp, height = 120.dp))
        Spacer(Modifier.height(ZipHapTokens.Space4))
        Text(
            title,
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize, lineHeight = MaterialTheme.typography.titleLarge.lineHeight),
            color = ZipHapColors.TextPrimary,
            textAlign = TextAlign.Center,
        )
        if (body.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = ZipHapColors.TextSecondary, textAlign = TextAlign.Center)
        }
        action?.let {
            Spacer(Modifier.height(ZipHapTokens.Space5))
            it()
        }
    }
}

/**
 * Small ink pill for a security step that sits under the chat (concept match 2026-11-28, S7): the
 * "사이트 로그인 다시 열기" strip is no longer a full-width grey band. The pill is centered on the white
 * chat background and keeps the 48dp touch height; text and behavior come from the caller.
 */
object ZipInkPillStyle {
    val Container = ZipPillStyle.Primary
    val Content = ZipPillStyle.OnPrimary
    val DisabledContainer = ZipHapTokens.SoftStrong
    val DisabledContent = ZipHapColors.TextSecondary
    val Background = ZipHapColors.Surface
}

@Composable
fun ZipInkPillButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) =
    ZipPill(text, onClick, modifier, ZipPillKind.Primary, ZipPillSize.Regular, enabled = enabled)

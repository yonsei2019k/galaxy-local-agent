// Generated from design/tokens.json by scripts/gen-design-tokens.py. Do not edit.
package com.user.localagent.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One layer of a drop shadow: vertical offset, blur radius and ARGB color (alpha baked in). */
data class ZipShadow(val offsetY: Dp, val blur: Dp, val color: Color)

object ZipHapTokens {
    val Bg = Color(0xFFF7F6F3) // deprecated: design 2.0: the page is white; use page
    val Surface = Color(0xFFFFFFFF)
    val SurfaceSunken = Color(0xFFF1F0EC)
    val Divider = Color(0xFFEAE8E2) // deprecated: design 2.0: no lines; groups are separated by space
    val Text = Color(0xFF222327)
    val TextSub = Color(0xFF53565E)
    val TextFaint = Color(0xFF64656C)
    val Muted = Color(0xFF595B62)
    val Line = Color(0xFFDEDCD5) // deprecated: design 2.0: no lines or borders
    val Cobalt = Color(0xFF3355F0)
    val CobaltText = Color(0xFF2E4BE0)
    val CobaltSoft = Color(0xFFE6EBFF) // deprecated: goes with ZipIconTile tiles; use clay icons
    val Coral = Color(0xFFC9401F)
    val CoralText = Color(0xFFB83C1D)
    val CoralSoft = Color(0xFFFFE9E2) // deprecated: goes with ZipIconTile tiles; use clay icons
    val Mint = Color(0xFF0B7F5D)
    val MintText = Color(0xFF0B7A5B)
    val MintSoft = Color(0xFFDDF7EE) // deprecated: use status-ok-soft
    val Sun = Color(0xFFFFB020)
    val SunText = Color(0xFF8A5A00)
    val SunSoft = Color(0xFFFFF3D6) // deprecated: use status-attention-soft
    val Lilac = Color(0xFF7C4DEB) // deprecated: goes with ZipIconTile tiles; use clay icons
    val LilacText = Color(0xFF6D3FE0) // deprecated: goes with ZipIconTile tiles; use clay icons
    val LilacSoft = Color(0xFFF0E9FF) // deprecated: goes with ZipIconTile tiles; use clay icons
    val Ink = Color(0xFF252529)
    val InkHover = Color(0xFF38383D)
    val OnInk = Color(0xFFFFFFFF)
    val Soft = Color(0xFFF0EFEB)
    val SoftStrong = Color(0xFFE5E3DE)
    val WallTop = Color(0xFFFBE9DC)
    val WallBottom = Color(0xFFF6D9C6)
    val Floor = Color(0xFFEAC3A6)
    val Rug = Color(0xFFF3D2BD)
    val Night = Color(0xFF141318)
    val NightCard = Color(0xFF22212A)
    val NightText = Color(0xFFF5F4F8)
    val NightMuted = Color(0xFFB4B1BF)
    val Page = Color(0xFFFFFFFF)
    val Group = Color(0xFFF4F4F7)
    val GroupPressed = Color(0xFFEBEBEF)
    val Primary = Color(0xFF111114)
    val PrimaryPressed = Color(0xFF2A2A30)
    val OnPrimary = Color(0xFFFFFFFF)
    val TextStrong = Color(0xFF111114)
    val TextSecondary = Color(0xFF6A6874)
    val StatusOk = Color(0xFF177A46)
    val StatusOkSoft = Color(0xFFE3F6EB)
    val StatusAttention = Color(0xFF8A5300)
    val StatusAttentionSoft = Color(0xFFFFF1D6)
    val StatusNeutral = Color(0xFF55535E)
    val StatusNeutralSoft = Color(0xFFEBEBEF)
    val FocusRing = Color(0xFF8C8A99)
    val ShadowCard = listOf(ZipShadow(1.dp, 3.dp, Color(0x0A24211D)), ZipShadow(4.dp, 14.dp, Color(0x0924211D)))
    val ShadowSheet = listOf(ZipShadow(-8.dp, 32.dp, Color(0x1F171B33)))
    val ShadowFloat = listOf(ZipShadow(4.dp, 14.dp, Color(0x29171B33)), ZipShadow(1.dp, 3.dp, Color(0x14171B33)))
    const val FontUi = "'SUIT Variable', 'SUIT', 'Pretendard', system-ui, sans-serif"
    const val FontDisplay = "'Jua', 'SUIT Variable', sans-serif"
    val TypeDisplaySize = 28.sp
    const val TypeDisplayWeight = 900
    val TypeDisplayLine = 34.sp
    val TypeTitleSize = 17.sp
    const val TypeTitleWeight = 700
    val TypeTitleLine = 24.sp
    val TypeBodySize = 15.sp
    const val TypeBodyWeight = 400
    val TypeBodyLine = 22.sp
    const val TypeBodyWeightStrong = 600
    val TypeSmallSize = 12.sp
    const val TypeSmallWeight = 400
    val TypeSmallLine = 16.sp
    const val TypeSmallWeightStrong = 600
    val Space1 = 4.dp
    val Space2 = 8.dp
    val Space3 = 12.dp
    val Space4 = 16.dp
    val Space5 = 20.dp // deprecated: design 2.0 spacing is 4, 8, 12, 16, 24
    val Space6 = 24.dp
    val Space7 = 32.dp // deprecated: design 2.0 spacing is 4, 8, 12, 16, 24
    val Space8 = 40.dp // deprecated: design 2.0 spacing is 4, 8, 12, 16, 24
    val SpaceSection = 24.dp
    val Gutter = 16.dp
    val RowGap = 4.dp
    val GroupGap = 24.dp
    val FsCaption = 12.sp
    val FsSmall = 13.sp // deprecated: design 2.0 has four sizes; use type small (12)
    val FsBody = 15.sp
    val FsSubtitle = 17.sp
    val FsTitle = 20.sp // deprecated: design 2.0 has four sizes; use type title (17) or display (28)
    val FsScreen = 24.sp // deprecated: design 2.0 has four sizes; use type display (28)
    val FsHero = 28.sp
    val RadiusScene = 32.dp // deprecated: design 2.0 radii are card 20 and pill 999
    val RadiusCard = 20.dp
    val RadiusControl = 16.dp // deprecated: design 2.0 radii are card 20 and pill 999
    val RadiusChip = 12.dp // deprecated: design 2.0 radii are card 20 and pill 999
    val RadiusSheet = 28.dp // deprecated: design 2.0 sheets use radius card
    val RadiusPill = 999.dp
    val RadiusTile = 12.dp // deprecated: goes with ZipIconTile tiles; use clay icons
    val ControlHeight = 52.dp
    val RowMinHeight = 56.dp
    val IconTile = 40.dp // deprecated: goes with ZipIconTile tiles; use clay-icon (28)
    val TouchMin = 48.dp
    val TopBarHeight = 56.dp
    val IconButton = 40.dp
    val ClayIcon = 28.dp
    val PillHeight = 48.dp
    val PillSmallHeight = 36.dp
    val ChipHeight = 24.dp
    val SheetHandleWidth = 36.dp
    val SheetHandleHeight = 4.dp
    const val FwRegular = 400
    const val FwMedium = 500 // deprecated: design 2.0 weights are 900, 700, 600 and 400
    const val FwBold = 700
    const val FwHeavy = 800 // deprecated: design 2.0 weights are 900, 700, 600 and 400
    const val LhBody = 1.6f
    const val LhTight = 1.3f
    const val LsTight = -0.01f
    const val LsDisplay = -0.035f
    const val MotionFastMs = 120
    const val MotionBaseMs = 220
    const val MotionSlowMs = 360
}

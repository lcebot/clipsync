package io.github.lcebot.clipsync.ui.common

import androidx.compose.ui.unit.dp

/*
 * Sizes for icons that sit side by side or take each other's place, so that each group looks evenly
 * large. Glyphs fill their square very differently: a delete bin is narrow, a copy glyph nearly fills
 * its square. Measured with build/tools/icon_metrics.py, the square root of the convex hull of a
 * glyph's ink, as a fraction of its side, says how large it looks; each icon is drawn at the size
 * that brings that to its group's target. The targets keep every line within about a tenth of the
 * 2dp a 24dp icon draws, which is about how far a size can move before the glyph reads as bolder or
 * lighter than its neighbour.
 */

// The Log's toolbar, at a look of 16.5dp. Copy fills 0.840 of its side once its lines are thickened
// by the half unit stroke in ic_copy.xml, so at 19.6dp its lines come to 2dp; without the stroke it
// would shrink to lines of 1.65dp. Clear fills 0.631.
internal val CLEAR_ICON = 26.dp
internal val COPY_ICON = 19.6.dp

// The key field's two actions, at 16.5dp: dice 0.741, visibility 0.646, visibility off 0.719. The
// last two take each other's place in one button.
internal val DICE_ICON = 22.3.dp
internal val SHOW_ICON = 25.5.dp
internal val HIDE_ICON = 22.9.dp

// The two navigation rows' round icons, at 15dp to sit inside their 40dp circle: pair 0.563,
// setup 0.650.
internal val PAIR_ICON = 26.6.dp
internal val SETUP_ICON = 23.1.dp

// A notice's icon, which crossfades between the two, at 16dp: warning 0.601, error 0.740.
internal val WARNING_ICON = 26.6.dp
internal val ERROR_ICON = 21.6.dp

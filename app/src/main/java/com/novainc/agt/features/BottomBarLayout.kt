package com.novainc.agt.features

/**
 * Pure layout policy for the bottom bar (P2.5). No Compose types,
 * so the policy is unit testable.
 *
 * The bar gives every tab an equal weighted share of the full
 * width. A label is shown on one line and ellipsized inside its
 * own share, never clipped by a neighbour and never overlapping:
 * each tab's content box is exactly its share. The policy numbers
 * below are the contract the composable renders by:
 *
 * - at the narrowest supported width (320 dp) and the maximum tab
 *   count (7), every share is at least [MIN_TAB_WIDTH_DP] wide,
 *   enough for the 22 dp icon and a readable ellipsized label;
 * - horizontal padding inside a tab is [TAB_PADDING_DP] per side,
 *   leaving the rest of the share to the label.
 *
 * The validator's label cap (24 chars) is unchanged: with
 * ellipsizing, a long label degrades to a shortened label inside
 * its own share instead of breaking the bar.
 */
object BottomBarLayout {

    /** Narrowest width the bar is designed for, in dp. */
    const val MIN_SUPPORTED_WIDTH_DP = 320

    /** Horizontal padding inside one tab, per side, in dp. */
    const val TAB_PADDING_DP = 4

    /** Icon size in the bar, in dp. */
    const val ICON_SIZE_DP = 22

    /** Smallest acceptable width of one tab share, in dp. */
    const val MIN_TAB_WIDTH_DP = 40

    /** Width of one tab share at [barWidthDp] with [tabCount] tabs. */
    fun tabWidthDp(barWidthDp: Int, tabCount: Int): Int {
        if (tabCount <= 0 || barWidthDp <= 0) return 0
        return barWidthDp / tabCount
    }

    /** Width available to the label inside one tab share. */
    fun labelWidthDp(barWidthDp: Int, tabCount: Int): Int =
        maxOf(0, tabWidthDp(barWidthDp, tabCount) - 2 * TAB_PADDING_DP)

    /**
     * True when the bar fits its contract at [barWidthDp]: the tab
     * count is within the grammar cap and every share is at least
     * [MIN_TAB_WIDTH_DP] wide.
     */
    fun fits(barWidthDp: Int, tabCount: Int): Boolean =
        tabCount in 1..FeatureGrammar.MAX_TABS &&
            tabWidthDp(barWidthDp, tabCount) >= MIN_TAB_WIDTH_DP
}

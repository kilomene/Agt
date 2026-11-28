package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass B bottom bar policy (P2.5): equal weighted shares, one-line
 * ellipsized labels, no clipping or overlap at the maximum tab
 * count on the narrowest supported width.
 */
class BottomBarLayoutTest {

    @Test
    fun sevenTabsFitTheNarrowestSupportedWidth() {
        assertTrue(
            BottomBarLayout.fits(
                BottomBarLayout.MIN_SUPPORTED_WIDTH_DP,
                FeatureGrammar.MAX_TABS
            )
        )
        assertEquals(
            320 / 7,
            BottomBarLayout.tabWidthDp(320, FeatureGrammar.MAX_TABS)
        )
    }

    @Test
    fun sharesAreEqualAndCoverTheBar() {
        // Equal weights: every share is the same width, and the
        // shares together never exceed the bar (no overlap) and
        // leave less than one share unused (no dead gap).
        for (count in 1..FeatureGrammar.MAX_TABS) {
            val w = BottomBarLayout.tabWidthDp(360, count)
            assertTrue(w * count <= 360)
            assertTrue(w * count > 360 - count)
        }
    }

    @Test
    fun labelSpaceStaysPositiveAtTheMaximum() {
        val label = BottomBarLayout.labelWidthDp(
            BottomBarLayout.MIN_SUPPORTED_WIDTH_DP, FeatureGrammar.MAX_TABS
        )
        assertTrue(label >= BottomBarLayout.ICON_SIZE_DP)
    }

    @Test
    fun beyondTheGrammarCapDoesNotFit() {
        assertFalse(
            BottomBarLayout.fits(320, FeatureGrammar.MAX_TABS + 1)
        )
        assertFalse(BottomBarLayout.fits(320, 0))
    }

    @Test
    fun defaultFiveTabsFitComfortably() {
        assertTrue(BottomBarLayout.fits(320, 5))
        assertEquals(64, BottomBarLayout.tabWidthDp(320, 5))
    }
}

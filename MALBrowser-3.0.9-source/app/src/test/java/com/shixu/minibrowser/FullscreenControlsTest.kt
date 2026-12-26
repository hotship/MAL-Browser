package com.shixu.minibrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullscreenControlsTest {
    private val tap = TwoFingerTap(10f)

    private fun down() = tap.start(1000L, 5, 80f, 122f)
    private fun second() = tap.add(1080L, 3, 190f, 140f)

    @Test fun ignoreHiddenImeAndLegacyNavigationStripButKeepKeyboard() {
        assertEquals(0, keyboardInset(false, 800, 0))
        assertEquals(0, keyboardInset(true, 115, 144))
        assertEquals(0, keyboardInset(true, 144, 144))
        assertEquals(730, keyboardInset(true, 730, 144))
        assertEquals(115, keyboardInset(true, 115, 0))
    }

    @Test fun stationaryTwoFingerTapFiresOnceInEitherLiftOrder() {
        down()
        second()
        tap.track(3, 189f, 142f)
        tap.track(5, 80f, 120f)
        assertTrue(tap.finish(1270))
        assertFalse(tap.finish(1280))
        down()
        second()
        tap.track(3, 190f, 140f)
        assertTrue(tap.finish(1230))
    }

    @Test fun ordinaryTapAndScrollNeverToggleTheToolbar() {
        down()
        assertFalse(tap.finish(1080))
        down()
        tap.track(5, 115f, 122f)
        second()
        assertFalse(tap.finish(1200))
    }

    @Test fun pinchRemainsCancelledEvenAfterReturningToStart() {
        down()
        second()
        tap.track(3, 202f, 140f)
        tap.track(3, 190f, 140f)
        assertFalse(tap.finish(1150))
    }

    @Test fun rejectThirdFingerSlowTapAndCancelledStream() {
        down()
        second()
        tap.add(1100, 7, 35f, 110f)
        assertFalse(tap.finish(1150))
        down()
        second()
        assertFalse(tap.finish(1550))
        down()
        tap.add(1200, 3, 190f, 140f)
        assertFalse(tap.finish(1220))
        down()
        second()
        tap.cancel()
        assertFalse(tap.finish(1250))
    }
}

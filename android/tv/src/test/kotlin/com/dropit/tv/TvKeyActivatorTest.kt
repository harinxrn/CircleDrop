package com.dropit.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class TvKeyActivatorTest {
    @Test
    fun activatesOnceForDpadCenterEnterAndNumpadEnter() {
        val keys = listOf(
            TvKeyActivator.KEYCODE_DPAD_CENTER,
            TvKeyActivator.KEYCODE_ENTER,
            TvKeyActivator.KEYCODE_NUMPAD_ENTER,
        )
        for (k in keys) {
            val act = TvKeyActivator()
            assertEquals(KeyDecision.CONSUMED, act.onKey(k, TvKeyActivator.ACTION_DOWN, 0))
            assertEquals(KeyDecision.CONSUMED, act.onKey(k, TvKeyActivator.ACTION_DOWN, 1))
            assertEquals(KeyDecision.ACTIVATE, act.onKey(k, TvKeyActivator.ACTION_UP, 0))
            // Duplicate UP must not double-fire.
            assertEquals(KeyDecision.CONSUMED, act.onKey(k, TvKeyActivator.ACTION_UP, 0))
        }
    }

    @Test
    fun ignoresNonActivationKeysAndStrayUp() {
        val act = TvKeyActivator()
        assertEquals(KeyDecision.IGNORED, act.onKey(19 /* DPAD_UP */, TvKeyActivator.ACTION_DOWN, 0))
        assertEquals(KeyDecision.IGNORED, act.onKey(4 /* BACK */, TvKeyActivator.ACTION_UP, 0))
        // UP without DOWN does not activate.
        assertEquals(KeyDecision.CONSUMED, act.onKey(TvKeyActivator.KEYCODE_DPAD_CENTER, TvKeyActivator.ACTION_UP, 0))
    }
}

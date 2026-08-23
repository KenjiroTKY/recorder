package com.hqrecorder.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** TEST_SPEC.md 2.8: レベルメーターの赤色化・クリッピング回数表示のためのClippingTrackerに対するユニットテスト（issue #32）。 */
class ClippingTrackerTest {

    @Test
    fun initialState_isNotActiveAndCountIsZero() {
        val tracker = ClippingTracker()
        assertFalse(tracker.isActive(nowMs = 0L))
        assertEquals(0, tracker.count)
    }

    @Test
    fun onClip_becomesActiveImmediatelyAndIncrementsCount() {
        val tracker = ClippingTracker(holdMs = 1000L)
        tracker.onClip(nowMs = 1_000L)
        assertTrue(tracker.isActive(nowMs = 1_000L))
        assertEquals(1, tracker.count)
    }

    @Test
    fun isActive_staysTrueWithinHoldWindow() {
        val tracker = ClippingTracker(holdMs = 1000L)
        tracker.onClip(nowMs = 1_000L)
        assertTrue(tracker.isActive(nowMs = 1_999L))
    }

    @Test
    fun isActive_becomesFalseAfterHoldWindowElapses() {
        val tracker = ClippingTracker(holdMs = 1000L)
        tracker.onClip(nowMs = 1_000L)
        assertFalse(tracker.isActive(nowMs = 2_000L))
    }

    @Test
    fun onClip_repeatedWithinHoldWindow_extendsActiveDurationAndAccumulatesCount() {
        val tracker = ClippingTracker(holdMs = 1000L)
        tracker.onClip(nowMs = 1_000L)
        tracker.onClip(nowMs = 1_500L)
        assertTrue(tracker.isActive(nowMs = 2_400L))
        assertFalse(tracker.isActive(nowMs = 2_500L))
        assertEquals(2, tracker.count)
    }

    @Test
    fun reset_clearsActiveStateAndCount() {
        val tracker = ClippingTracker(holdMs = 1000L)
        tracker.onClip(nowMs = 1_000L)
        tracker.onClip(nowMs = 1_200L)
        tracker.reset()
        assertFalse(tracker.isActive(nowMs = 1_200L))
        assertEquals(0, tracker.count)
    }
}

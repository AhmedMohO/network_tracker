package com.anonymous.network_tracker

import com.anonymous.network_tracker.data.util.RangeUtils
import com.anonymous.network_tracker.ui.UsageState
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageStateTest {
    @Test fun refreshingUsesTheCorrectDayAfterTheClockMovesBack() {
        val state = UsageState()
        val firstDay = RangeUtils.midnight(1_700_000_000_000)
        state.refresh(RangeUtils.midnight(firstDay, 1) + 60_000)
        val earlier = firstDay + 60_000
        state.refresh(earlier)

        assertEquals(firstDay, state.activeRange(1).start)
        assertEquals(earlier, state.activeRange(1).end)
    }

    @Test fun refreshesInTheSameMillisecondCanStillReload() {
        val state = UsageState()
        val instant = state.now
        state.refresh(instant)
        val revision = state.refreshRevision
        state.refresh(instant)

        assertEquals(instant, state.now)
        assertEquals(revision + 1, state.refreshRevision)
    }
}

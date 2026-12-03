package com.bgwgames.netalarm

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class NextTimeTest {
    private val wed0700 = LocalDateTime.of(2026, 12, 2, 7, 0) // a Wednesday

    @Test fun laterToday() = assertEquals(LocalDateTime.of(2026, 12, 2, 7, 30), Sync.nextTime("07:30", emptyList(), wed0700))
    @Test fun alreadyPassedGoesTomorrow() = assertEquals(LocalDateTime.of(2026, 12, 3, 6, 0), Sync.nextTime("06:00", emptyList(), wed0700))
    @Test fun sameMinuteGoesTomorrow() = assertEquals(LocalDateTime.of(2026, 12, 3, 7, 0), Sync.nextTime("07:00", emptyList(), wed0700))
    @Test fun nextSunday() = assertEquals(LocalDateTime.of(2026, 12, 6, 7, 30), Sync.nextTime("07:30", listOf(0), wed0700))
    @Test fun repeatTodayStillAhead() = assertEquals(LocalDateTime.of(2026, 12, 2, 7, 30), Sync.nextTime("07:30", listOf(3), wed0700))
    @Test fun repeatTodayPassedGoesNextWeek() = assertEquals(LocalDateTime.of(2026, 12, 9, 6, 0), Sync.nextTime("06:00", listOf(3), wed0700))
}

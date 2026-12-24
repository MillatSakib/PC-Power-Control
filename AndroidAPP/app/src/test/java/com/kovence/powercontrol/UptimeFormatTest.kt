package com.kovence.powercontrol

import com.kovence.powercontrol.ui.screens.formatUptime
import org.junit.Assert.assertEquals
import org.junit.Test

class UptimeFormatTest {
    private val minute = 60L
    private val hour = 3_600L
    private val day = 86_400L

    @Test
    fun formatsSecondsMinutesHoursDays() {
        assertEquals("0s", formatUptime(-5))
        assertEquals("42s", formatUptime(42))
        assertEquals("5m 12s", formatUptime(5 * minute + 12))
        assertEquals("4h 48m", formatUptime(4 * hour + 48 * minute))
        assertEquals("2d 0h", formatUptime(2 * day))
        assertEquals("29d 23h", formatUptime(29 * day + 23 * hour))
    }

    @Test
    fun formatsMonthsAndYearsWithoutOverflow() {
        assertEquals("1mo 0d", formatUptime(30 * day))
        assertEquals("1mo 15d", formatUptime(45 * day))
        assertEquals("11mo 29d", formatUptime(359 * day))
        assertEquals("1y 0d", formatUptime(365 * day))
        assertEquals("1y 29d", formatUptime(394 * day))
        assertEquals("1y 1mo", formatUptime(395 * day))
        assertEquals("1y 11mo", formatUptime(729 * day))
        assertEquals("2y 0d", formatUptime(730 * day))
    }
}

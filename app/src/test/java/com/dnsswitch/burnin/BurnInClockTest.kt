package com.dnsswitch.burnin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** BurnInClock：24/12 小时制、补零、AM/PM 边界 */
class BurnInClockTest {

    private val zone = TimeZone.getTimeZone("Asia/Shanghai")

    private fun at(hour: Int, minute: Int, second: Int): Long =
        Calendar.getInstance(zone).apply {
            clear()
            set(2026, Calendar.JANUARY, 2, hour, minute, second)
        }.timeInMillis

    @Test
    fun h24_withSeconds_midnight() {
        val d = BurnInClock.format(at(0, 0, 0), seconds = true, h24 = true, zone = zone)
        assertEquals("00:00:00", d.time)
        assertNull(d.suffix)
    }

    @Test
    fun h24_withoutSeconds() {
        val d = BurnInClock.format(at(23, 59, 30), seconds = false, h24 = true, zone = zone)
        assertEquals("23:59", d.time)
        assertNull(d.suffix)
    }

    @Test
    fun h12_midnightIsTwelveAm() {
        val d = BurnInClock.format(at(0, 5, 0), seconds = true, h24 = false, zone = zone)
        assertEquals("12:05:00", d.time)
        assertEquals("AM", d.suffix)
    }

    @Test
    fun h12_noonIsTwelvePm() {
        val d = BurnInClock.format(at(12, 0, 0), seconds = true, h24 = false, zone = zone)
        assertEquals("12:00:00", d.time)
        assertEquals("PM", d.suffix)
    }

    @Test
    fun h12_afternoonWrapsToPm() {
        val d = BurnInClock.format(at(13, 5, 9), seconds = true, h24 = false, zone = zone)
        assertEquals("01:05:09", d.time)
        assertEquals("PM", d.suffix)
    }

    @Test
    fun h12_lateNight() {
        val d = BurnInClock.format(at(23, 59, 59), seconds = true, h24 = false, zone = zone)
        assertEquals("11:59:59", d.time)
        assertEquals("PM", d.suffix)
    }

    @Test
    fun hoursAreZeroPaddedToKeepWidthStable() {
        val d = BurnInClock.format(at(9, 5, 3), seconds = true, h24 = true, zone = zone)
        assertEquals("09:05:03", d.time)
    }
}

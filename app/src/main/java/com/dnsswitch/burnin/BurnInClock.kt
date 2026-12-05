package com.dnsswitch.burnin

import java.util.Calendar
import java.util.TimeZone

/**
 * 像素时钟的显示内容计算。
 *
 * 抽成纯函数是为了能脱离 Android 做单测——12/24 小时制的边界（00:00、12:00、23:59）
 * 最容易写错，而这类错误在真机上肉眼很难发现。
 */
object BurnInClock {

    /** @param suffix 12 小时制下的 AM / PM；24 小时制为 null */
    data class Display(val time: String, val suffix: String?)

    fun format(
        millis: Long,
        seconds: Boolean,
        h24: Boolean,
        zone: TimeZone = TimeZone.getDefault()
    ): Display {
        val c = Calendar.getInstance(zone).apply { timeInMillis = millis }
        val hour24 = c.get(Calendar.HOUR_OF_DAY)
        val minute = c.get(Calendar.MINUTE)
        val second = c.get(Calendar.SECOND)

        val hour = if (h24) {
            hour24
        } else {
            val h = hour24 % 12
            if (h == 0) 12 else h // 00:xx → 12:xx AM，12:xx → 12:xx PM
        }

        // 小时始终补零到两位，避免跨小时时数字宽度变化导致整体左右跳动
        val time = if (seconds) {
            "${two(hour)}:${two(minute)}:${two(second)}"
        } else {
            "${two(hour)}:${two(minute)}"
        }
        val suffix = if (h24) null else if (hour24 < 12) "AM" else "PM"
        return Display(time, suffix)
    }

    private fun two(v: Int): String = if (v < 10) "0$v" else v.toString()
}

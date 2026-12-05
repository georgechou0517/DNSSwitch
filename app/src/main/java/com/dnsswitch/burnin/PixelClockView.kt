package com.dnsswitch.burnin

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/**
 * 5×7 点阵像素时钟。
 *
 * 每个字符用点阵描述，按视图尺寸自动缩放并居中；像素之间留约 8% 的间隙形成 LED 点阵观感。
 * 不依赖任何字体，因此不受系统字体差异影响，也天然是"像素风"。
 */
class PixelClockView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private var main = ""
    private var suffix: String? = null

    fun setDisplay(main: String, suffix: String?) {
        if (main == this.main && suffix == this.suffix) return
        this.main = main
        this.suffix = suffix
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (main.isEmpty()) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val mainCols = columnsOf(main)
        val sfx = suffix
        val suffixCols = sfx?.let { columnsOf(it) } ?: 0
        val gapCols = if (sfx != null) 2f else 0f

        // 以"主字号的一个点"为单位，算出整体宽度（后缀按 SUFFIX_SCALE 缩放）
        val totalCols = mainCols + gapCols + suffixCols * SUFFIX_SCALE
        if (totalCols <= 0f) return
        val dot = minOf(w * 0.86f / totalCols, h * 0.62f / ROWS)
        if (dot <= 0f) return

        var x = (w - totalCols * dot) / 2f
        val top = (h - ROWS * dot) / 2f
        drawText(canvas, main, x, top, dot)

        if (sfx != null) {
            x += (mainCols + gapCols) * dot
            val sd = dot * SUFFIX_SCALE
            // 后缀贴底部对齐，视觉上像单位标记
            drawText(canvas, sfx, x, top + ROWS * dot - ROWS * sd, sd)
        }
    }

    private fun drawText(canvas: Canvas, text: String, startX: Float, top: Float, dot: Float) {
        val cell = dot * 0.92f
        var x = startX
        for (ch in text) {
            val glyph = GLYPHS[ch] ?: continue
            for (row in glyph.indices) {
                val line = glyph[row]
                for (col in line.indices) {
                    if (line[col] != '1') continue
                    val left = x + col * dot
                    val topY = top + row * dot
                    canvas.drawRect(left, topY, left + cell, topY + cell, paint)
                }
            }
            x += (glyphWidth(ch) + 1) * dot
        }
    }

    /** 字符串占多少个点列（含字符间距） */
    private fun columnsOf(text: String): Int {
        var n = 0
        for (ch in text) n += glyphWidth(ch) + 1
        return if (n > 0) n - 1 else 0
    }

    private fun glyphWidth(ch: Char): Int = (GLYPHS[ch] ?: GLYPHS[' ']!!).first().length

    private companion object {
        const val ROWS = 7
        const val SUFFIX_SCALE = 0.45f

        /** 5×7 点阵；':' 用 1 列宽，与数字之间自然留白 */
        val GLYPHS: Map<Char, List<String>> = mapOf(
            '0' to listOf("01110", "10001", "10011", "10101", "11001", "10001", "01110"),
            '1' to listOf("00100", "01100", "00100", "00100", "00100", "00100", "01110"),
            '2' to listOf("01110", "10001", "00001", "00010", "00100", "01000", "11111"),
            '3' to listOf("11111", "00010", "00100", "00010", "00001", "10001", "01110"),
            '4' to listOf("00010", "00110", "01010", "10010", "11111", "00010", "00010"),
            '5' to listOf("11111", "10000", "11110", "00001", "00001", "10001", "01110"),
            '6' to listOf("00110", "01000", "10000", "11110", "10001", "10001", "01110"),
            '7' to listOf("11111", "00001", "00010", "00100", "01000", "01000", "01000"),
            '8' to listOf("01110", "10001", "10001", "01110", "10001", "10001", "01110"),
            '9' to listOf("01110", "10001", "10001", "01111", "00001", "00010", "01100"),
            ':' to listOf("0", "0", "1", "0", "1", "0", "0"),
            'A' to listOf("01110", "10001", "10001", "11111", "10001", "10001", "10001"),
            'P' to listOf("11110", "10001", "10001", "11110", "10000", "10000", "10000"),
            'M' to listOf("10001", "11011", "10101", "10101", "10001", "10001", "10001"),
            ' ' to listOf("00", "00", "00", "00", "00", "00", "00")
        )
    }
}

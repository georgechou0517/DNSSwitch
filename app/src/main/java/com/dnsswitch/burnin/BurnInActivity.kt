package com.dnsswitch.burnin

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.dnsswitch.R
import com.dnsswitch.config.BurnInMode
import com.dnsswitch.config.ConfigManager
import com.dnsswitch.vpn.DnsVpnService

/**
 * 防休眠防烧屏全屏黑屏。
 *
 * 为什么是"纯黑界面"而不是"播放纯黑视频"：视频解码器输出的黑通常是 limited range（Y=16）
 * 转出来的，在 OLED 上并不保证是 0 号像素，还多一层解码耗电；一个纯黑 View 才是可控的
 * #000000，OLED 屏幕的像素会真正熄灭。
 *
 * 行为：
 * - 横屏、全屏、隐藏系统栏、`FLAG_KEEP_SCREEN_ON` 保持常亮（防休眠断流）
 * - 单击屏幕 → 白色气泡提示「按返回键退出」，数秒后淡出
 * - [BurnInMode.OLED]：纯黑 + 亮度压到最低，点按提示时才临时提亮
 * - [BurnInMode.CLOCK]：黑底 + 像素电子钟，每秒跟随系统时间
 * - 退出：返回键。VPN 若已停止会自动退出，避免黑屏让人误以为仍在运行
 */
class BurnInActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var hint: TextView
    private var clock: PixelClockView? = null
    private var mode = BurnInMode.NONE

    private val hideHint = Runnable {
        hint.animate().alpha(0f).setDuration(400)
            .withEndAction { hint.visibility = View.INVISIBLE }.start()
        if (mode == BurnInMode.OLED) setBrightness(OLED_DARK)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val cfg = ConfigManager.config.burnIn
            val d = BurnInClock.format(System.currentTimeMillis(), cfg.clockSeconds, cfg.clock24h)
            clock?.setDisplay(d.time, d.suffix)
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    /** VPN 停了就没必要继续黑屏（否则用户会以为还在工作） */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!DnsVpnService.isRunning) {
                finish()
                return
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ConfigManager.init(applicationContext)
        mode = ConfigManager.config.burnIn.mode

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        // 刘海区域也用黑填充，避免顶部留出一条非黑
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        if (mode == BurnInMode.OLED) setBrightness(OLED_DARK)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        applyImmersive(root)

        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = Color.BLACK
            window.navigationBarColor = Color.BLACK
        }

        if (mode == BurnInMode.CLOCK) {
            val view = PixelClockView(this)
            root.addView(
                view,
                FrameLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.42f).toInt())
                    .apply { gravity = Gravity.CENTER }
            )
            clock = view
            handler.post(ticker)
        }

        hint = TextView(this).apply {
            setText(R.string.burnin_hint)
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(dp(6).toFloat(), 1f)
            setPadding(dp(22), dp(14), dp(22), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0x26FFFFFF) // 12% 白：黑色背景上足够看出气泡边界，又不刺眼
            }
            alpha = 0f
            visibility = View.INVISIBLE
            setOnClickListener { showHint() }
        }
        root.addView(
            hint,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
                .apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(64)
                }
        )
        root.setOnClickListener { showHint() }

        // 首次进入先提示一次退出方式，否则纯黑屏上用户不知道怎么办
        handler.postDelayed({ showHint() }, ENTRY_HINT_DELAY_MS)
        // 只有「因启动服务而进入」或「进来时 VPN 正在跑」才需要盯 VPN 状态：
        // 手动进入预览时钟 / 纯黑时不该被自动退出打断
        if (intent?.getBooleanExtra(EXTRA_EXPECT_VPN, false) == true || DnsVpnService.isRunning) {
            handler.postDelayed(watchdog, WATCHDOG_GRACE_MS)
        }
    }

    /**
     * 隐藏状态栏 / 导航栏。
     *
     * 同时用新旧两套 API：新版 WindowInsetsController 在 API 30+ 稳定生效；
     * 旧版 systemUiVisibility 兜住 API 24~29，且能保证视图尚未 attach 时设置也不丢。
     */
    private fun applyImmersive(root: View) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    /** 用户划出系统栏后焦点回来时重新隐藏，保持全屏 */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive(window.decorView)
    }

    private fun showHint() {
        handler.removeCallbacks(hideHint)
        if (mode == BurnInMode.OLED) setBrightness(OLED_TAP)
        hint.animate().cancel()
        hint.visibility = View.VISIBLE
        hint.animate().alpha(1f).setDuration(180).start()
        handler.postDelayed(hideHint, HINT_VISIBLE_MS)
    }

    private fun setBrightness(v: Float) {
        runCatching {
            val lp = window.attributes
            lp.screenBrightness = v
            window.attributes = lp
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        /** true = 由「启动 DNS 服务」拉起，VPN 没跑起来就自动退出；手动的预览不加这个 */
        const val EXTRA_EXPECT_VPN = "expect_vpn"

        const val TICK_INTERVAL_MS = 250L
        const val WATCHDOG_GRACE_MS = 8000L
        const val WATCHDOG_INTERVAL_MS = 3000L
        const val ENTRY_HINT_DELAY_MS = 600L
        const val HINT_VISIBLE_MS = 3500L

        /** 窗口亮度：0 = 系统允许的最暗 */
        const val OLED_DARK = 0f

        /** 点按提示时临时提亮，否则提示在 0 亮度下等于看不见 */
        const val OLED_TAP = 0.18f
    }
}

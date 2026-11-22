package com.cameratouchguard.app.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.cameratouchguard.app.MainActivity
import com.cameratouchguard.app.Prefs
import com.cameratouchguard.app.GuardBus
import com.cameratouchguard.app.R
import com.cameratouchguard.app.overlay.DynamicIslandView

/**
 * 核心守护服务：
 *  1. 前台应用检测（策略链 Root -> Shizuku -> 无障碍 -> 普通模式）
 *  2. 前台在白名单中 => “武装”：添加顶部传感条 + 上半屏拦截窗 + 灵动岛提示
 *  3. 传感条捕获触摸：手掌（面积/多指评分达阈值）=> 展开灵动岛并拦截上半屏触摸
 *  4. 未触发时手指操作通过手势回放透传给下层应用
 *  5. 手掌离开/面积瞬间变小 => 取消防误触并播放退出动画
 */
class GuardService : Service() {

    private lateinit var prefs: Prefs
    private lateinit var detector: PalmDetector
    private var fgManager: ForegroundManager? = null
    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var windowContext: Context? = null
    private var density = 3f
    private var halfHeightPx = 0
    private var stripHeightPx = 0

    private var interceptView: View? = null
    private var stripView: View? = null
    private var islandView: DynamicIslandView? = null
    private var lpIntercept: WindowManager.LayoutParams? = null
    private var lpStrip: WindowManager.LayoutParams? = null
    private var lpIsland: WindowManager.LayoutParams? = null

    private var state = STATE_IDLE
    private var stripStreamActive = false
    private var interceptStreamActive = false
    private var prevStripScore = 0f
    private var prevInterceptScore = 0f
    private var lockoutUntil = 0L

    private val notifManager get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        detector = PalmDetector(prefs)
        density = resources.displayMetrics.density
        prepareWindowContext()
        createChannel()
        GuardBus.serviceRunning = true
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(
                    NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
                ensureStarted()
            }
        }
        return START_STICKY
    }

    private fun ensureStarted() {
        if (fgManager == null) {
            ShellRunner.channel = ShellRunner.Channel.NONE
            fgManager = ForegroundManager(
                this,
                onForeground = { pkg -> main.post { handleForeground(pkg) } },
                onModeChanged = { mode -> main.post { handleModeChanged(mode) } }
            ).also { it.start() }
        }
    }

    // ---------------- 状态机 ----------------

    private fun handleForeground(pkg: String?) {
        GuardBus.foregroundPkg = pkg
        val inList = pkg != null && pkg in prefs.whitelist
        when {
            inList && state == STATE_IDLE -> arm()
            !inList && state != STATE_IDLE -> disarmAll()
        }
        updateNotification()
        GuardBus.notifyUi()
    }

    private fun handleModeChanged(mode: String) {
        ShellRunner.channel = when (mode) {
            "Root" -> ShellRunner.Channel.ROOT
            "Shizuku" -> ShellRunner.Channel.SHIZUKU
            else -> ShellRunner.Channel.NONE
        }
        updateNotification()
        GuardBus.notifyUi()
    }

    private fun arm() {
        val manager = wm ?: return
        if (interceptView != null) return

        halfHeightPx = manager.currentWindowMetrics.bounds.height() / 2
        stripHeightPx = (prefs.stripHeightDp * density).toInt().coerceIn(24, 400)

        val lpI = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = false)
        val lpS = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, stripHeightPx, touchable = true)
        val lpW = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = false)

        interceptView = InterceptView(this).also {
            lpIntercept = lpI
            manager.addView(it, lpI)
        }
        stripView = StripView(this).also {
            lpStrip = lpS
            manager.addView(it, lpS)
        }
        islandView = DynamicIslandView(this).also { iv ->
            iv.setOpacity(prefs.opacity)
            lpIsland = lpW
            manager.addView(iv, lpW)
            iv.onShownAsPill()
        }
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        GuardBus.notifyUi()
    }

    private fun disarmAll() {
        detachWindows()
        state = STATE_IDLE
        stripStreamActive = false
        interceptStreamActive = false
        GuardBus.guardState = GuardBus.STATE_IDLE
        GuardBus.notifyUi()
    }

    private fun detachWindows() {
        val manager = wm ?: return
        listOfNotNull(interceptView, stripView, islandView).forEach {
            try {
                manager.removeView(it)
            } catch (t: Throwable) {
            }
        }
        interceptView = null
        stripView = null
        islandView = null
        lpIntercept = null
        lpStrip = null
        lpIsland = null
    }

    /** 展开拦截 + 灵动岛动画 */
    private fun engage() {
        if (state != STATE_ARMED) return
        state = STATE_ENGAGED
        GuardBus.guardState = GuardBus.STATE_ENGAGED
        stripView?.let { strip ->
            (strip as StripView).cancelReplay()
        }
        lpIntercept?.let { lp ->
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            wm?.updateViewLayout(interceptView, lp)
        }
        islandView?.setOpacity(prefs.opacity)
        islandView?.expand()
        updateNotification()
        GuardBus.notifyUi()
    }

    /** 取消防误触 + 退出动画 */
    private fun disengage() {
        if (state != STATE_ENGAGED) return
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        lpIntercept?.let { lp ->
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            interceptView?.let { wm?.updateViewLayout(it, lp) }
        }
        islandView?.collapse()
        stripStreamActive = false
        interceptStreamActive = false
        prevStripScore = 0f
        prevInterceptScore = 0f
        lockoutUntil = System.currentTimeMillis() + LOCKOUT_MS
        updateNotification()
        GuardBus.notifyUi()
    }

    // ---------------- 触摸事件入口 ----------------

    fun onTouch(e: MotionEvent, fromStrip: Boolean) {
        val sc = detector.score(e, density)
        val action = e.actionMasked
        val now = System.currentTimeMillis()

        if (fromStrip) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                stripStreamActive = true
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                stripStreamActive = false
            }
        } else {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                interceptStreamActive = true
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                interceptStreamActive = false
            }
        }

        when (state) {
            STATE_ARMED -> {
                if (fromStrip && action == MotionEvent.ACTION_DOWN) {
                    (stripView as? StripView)?.beginGesture(e)
                }
                if (fromStrip && sc >= prefs.sensitivity && now >= lockoutUntil) {
                    engage()
                    return
                }
            }
            STATE_ENGAGED -> {
                val prev = if (fromStrip) prevStripScore else prevInterceptScore
                // 面积瞬间变小 => 立即取消（带退出动画）
                val collapsed = detector.collapsed(prev, sc)
                val allUp = !stripStreamActive && !interceptStreamActive
                if (collapsed || allUp) {
                    disengage()
                    return
                }
            }
            else -> Unit
        }
        if (fromStrip) prevStripScore = sc else prevInterceptScore = sc
    }

    // ---------------- 视图 ----------------

    private inner class StripView(ctx: Context) : View(ctx) {
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var downAt = 0L
        private var tracking = false

        fun beginGesture(e: MotionEvent) {
            downX = e.x
            downY = e.y
            lastX = e.x
            lastY = e.y
            downAt = System.currentTimeMillis()
            tracking = true
        }

        fun cancelReplay() {
            tracking = false
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val action = e.actionMasked
            if (tracking && action == MotionEvent.ACTION_MOVE) {
                lastX = e.x
                lastY = e.y
            }
            onTouch(e, fromStrip = true)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && tracking && state == STATE_ARMED) {
                    maybeReplay()
                }
                tracking = false
            }
            return true
        }

        /** 手指操作透传：点按/滑动回放 */
        private fun maybeReplay() {
            val dt = System.currentTimeMillis() - downAt
            val dist = kotlin.math.hypot(
                (lastX - downX).toDouble(),
                (lastY - downY).toDouble()
            ).toFloat()
            val maxReplayDist = 40f * density
            when (ShellRunner.channel) {
                ShellRunner.Channel.ROOT, ShellRunner.Channel.SHIZUKU -> Thread {
                    if (dist < maxReplayDist && dt < 320) {
                        ShellRunner.forwardTap(downX.toInt(), downY.toInt())
                    } else {
                        ShellRunner.forwardSwipe(
                            downX.toInt(), downY.toInt(),
                            lastX.toInt(), lastY.toInt(),
                            dt.toInt().coerceIn(80, 1000)
                        )
                    }
                }.start()
                ShellRunner.Channel.NONE -> {
                    val svc = GuardBus.a11yService ?: return
                    if (dist < maxReplayDist && dt < 320) {
                        svc.forwardTap(downX, downY)
                    } else {
                        svc.forwardSwipe(downX, downY, lastX, lastY, dt.coerceIn(80, 1000))
                    }
                }
            }
        }
    }

    private inner class InterceptView(ctx: Context) : View(ctx) {
        override fun onTouchEvent(e: MotionEvent): Boolean {
            onTouch(e, fromStrip = false)
            return true
        }
    }

    // ---------------- 窗口参数 ----------------

    private fun overlayLp(w: Int, h: Int, touchable: Boolean): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                (if (!touchable) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        return lp
    }

    private fun prepareWindowContext() {
        try {
            val wc = createWindowContext(
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null
            )
            windowContext = wc
            wm = wc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        } catch (t: Throwable) {
            wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowContext = this
        }
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_MIN
        )
        notifManager.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_guard)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(
                getString(
                    R.string.notif_text,
                    GuardBus.modeName,
                    GuardBus.foregroundPkg ?: "—"
                )
            )
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        try {
            notifManager.notify(NOTIF_ID, buildNotification())
        } catch (t: Throwable) {
        }
    }

    private fun stopForegroundCompat() {
        detachWindows()
        fgManager?.stop()
        fgManager = null
        GuardBus.serviceRunning = false
        GuardBus.guardState = GuardBus.STATE_IDLE
        GuardBus.notifyUi()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopForegroundCompat()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    companion object {
        const val ACTION_START = "com.cameratouchguard.app.action.START"
        const val ACTION_STOP = "com.cameratouchguard.app.action.STOP"
        private const val CHANNEL_ID = "guard_channel"
        private const val NOTIF_ID = 1
        private const val LOCKOUT_MS = 350L

        const val STATE_IDLE = 0
        const val STATE_ARMED = 1
        const val STATE_ENGAGED = 2

        @Volatile
        var instance: GuardService? = null

        fun refreshDetection() {
            instance?.fgManager?.refresh()
        }
    }
}

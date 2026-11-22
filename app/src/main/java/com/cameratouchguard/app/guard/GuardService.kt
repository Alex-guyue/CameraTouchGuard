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
import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.MainActivity
import com.cameratouchguard.app.Prefs
import com.cameratouchguard.app.GuardBus
import com.cameratouchguard.app.R
import com.cameratouchguard.app.overlay.DynamicIslandView

/**
 * 核心守护服务：
 *  1. 前台应用检测（首选模式 -> 自动链 Root/Shizuku/无障碍/普通）
 *  2. 前台在白名单中 => "武装"：整个半屏拦截窗（可触摸，负责手掌判定+手势透传）+ 灵动岛提示
 *  3. 触发热区 = 整个半屏：手掌（多指/大面积/压强和/跨度评分达阈值）=> 展开灵动岛并拦截
 *  4. 普通手指操作通过手势回放透传给下层应用
 *  5. 前台短暂切换到多任务/通知栏等过渡界面时带迟滞，不立即退出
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

    private var interceptView: InterceptView? = null
    private var islandView: DynamicIslandView? = null
    private var lpIntercept: WindowManager.LayoutParams? = null
    private var lpIsland: WindowManager.LayoutParams? = null

    private var state = STATE_IDLE
    private var streamActive = false
    private var prevScore = 0f
    private var lockoutUntil = 0L
    private var sensorMonitor: PalmSensorMonitor? = null

    /** 传感器恢复（手掌移开）后的延迟退出检查 */
    private val sensorReleaseCheck = Runnable {
        if (state == STATE_ENGAGED) {
            ErrorLog.log("Guard", "传感器恢复且无持续覆盖 => 退出防误触")
            disengage()
        }
    }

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
        ErrorLog.log("Guard", "服务创建")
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
            // 后台预绑定 Shizuku UserService，加速模式切换
            Thread {
                ShellRunner.preBind()
            }.start()
            fgManager = ForegroundManager(
                this,
                onForeground = { pkg -> main.post { handleForeground(pkg) } },
                onModeChanged = { mode -> main.post { handleModeChanged(mode) } }
            ).also { it.start() }
        }
    }

    // ---------------- 状态机 ----------------

    /**
     * 迟滞复核：过渡界面（多任务/通知栏/桌面瞬间）消失后，重新查询"真实前台"再决定去留。
     * 修复悬浮窗"触发几次后消失"：此前仅凭最后一条事件盲目拆除，且检测器只在
     * 前台变化时回调，回不到名单就一直不重挂。
     */
    private val disarmCheck = Runnable {
        if (state == STATE_IDLE) return@Runnable
        ErrorLog.log("Guard", "迟滞复核：重新查询真实前台 …")
        fgManager?.queryForeground { fresh ->
            val inList = fresh != null && fresh in prefs.whitelist
            if (!inList && state != STATE_IDLE) {
                ErrorLog.log("Guard", "迟滞复核：前台=${fresh ?: "null"} 不在名单，退出防护")
                disarmAll()
            } else if (inList && state == STATE_IDLE) {
                // 复核发现其实还在相机里：重新武装（自愈）
                GuardBus.foregroundPkg = fresh
                ErrorLog.log("Guard", "迟滞复核：真实前台=$fresh 在名单，重新武装")
                arm()
            } else {
                GuardBus.foregroundPkg = fresh
                ErrorLog.log("Guard", "迟滞复核：真实前台=$fresh 在名单，保持防护")
                updateNotification()
            }
        }
    }

    private fun handleForeground(pkg: String?) {
        GuardBus.foregroundPkg = pkg
        val inList = pkg != null && pkg in prefs.whitelist
        main.removeCallbacks(disarmCheck)
        when {
            inList && state == STATE_IDLE -> {
                ErrorLog.log("Guard", "前台在名单($pkg) => 武装")
                arm()
            }
            inList && state != STATE_IDLE -> {
                // 已武装：保持常驻，不重复添加窗口（防闪烁）
            }
            !inList && state != STATE_IDLE -> {
                // 迟滞：多任务/通知栏/桌面等过渡界面不立即退出
                main.postDelayed(disarmCheck, HYST_MS)
            }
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
        ErrorLog.log("Guard", "检测模式 => $mode (shell通道=${ShellRunner.channel})")
        updateNotification()
        GuardBus.notifyUi()
    }

    private fun arm() {
        val manager = wm ?: return
        if (interceptView != null) return

        val screenH = try {
            manager.currentWindowMetrics.bounds.height()
        } catch (t: Throwable) {
            resources.displayMetrics.heightPixels
        }
        halfHeightPx = screenH / 2
        val topY = if (prefs.inverted) screenH - halfHeightPx else 0
        ErrorLog.log("Guard", "武装: half=$halfHeightPx topY=$topY inverted=${prefs.inverted}")

        // 整个半屏都是可触摸热区（手掌判定 + 手指透传都在这里发生）
        val lpI = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = true)
        lpI.y = topY
        val lpW = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = false)
        lpW.y = topY

        interceptView = InterceptView(this).also {
            lpIntercept = lpI
            try {
                manager.addView(it, lpI)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "添加拦截窗失败", t)
                interceptView = null
                return
            }
        }
        islandView = DynamicIslandView(this).also { iv ->
            iv.setOpacity(prefs.opacity)
            iv.setBottomAnchored(prefs.inverted)
            lpIsland = lpW
            try {
                manager.addView(iv, lpW)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "添加灵动岛失败", t)
            }
            iv.onShownAsPill()
        }
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        GuardBus.notifyUi()

        // 传感器辅助判定（距离/光线），即使触摸启发式不达标也能触发
        if (prefs.sensorAssist) {
            sensorMonitor?.stop()
            sensorMonitor = PalmSensorMonitor(this) { covered ->
                main.post { handleSensorCovered(covered) }
            }.also { it.start() }
        }
    }

    /** 传感器判定入口：覆盖=>触发；移开=>延迟退出（触摸启发式仍并行生效） */
    private fun handleSensorCovered(covered: Boolean) {
        when {
            covered && state == STATE_ARMED &&
                System.currentTimeMillis() >= lockoutUntil -> {
                ErrorLog.log("Guard", "传感器判定手掌覆盖 => 触发防误触")
                engage()
            }

            !covered && state == STATE_ENGAGED -> {
                main.removeCallbacks(sensorReleaseCheck)
                main.postDelayed(sensorReleaseCheck, 600)
            }

            covered && state == STATE_ENGAGED -> main.removeCallbacks(sensorReleaseCheck)
        }
    }

    /** 反转开关变化后立即重排窗口（仅实例内部使用） */
    private fun applyInvertNow() {
        main.post {
            val pkg = GuardBus.foregroundPkg
            if (state != STATE_IDLE && pkg != null && pkg in prefs.whitelist) {
                ErrorLog.log("Guard", "应用反转设置: 重排窗口")
                detachWindows()
                arm()
            }
        }
    }

    private fun disarmAll() {
        detachWindows()
        state = STATE_IDLE
        streamActive = false
        GuardBus.guardState = GuardBus.STATE_IDLE
        GuardBus.notifyUi()
    }

    private fun detachWindows() {
        sensorMonitor?.stop()
        sensorMonitor = null
        val manager = wm ?: return
        listOfNotNull(interceptView, islandView).forEach {
            try {
                manager.removeView(it)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "移除窗口失败", t)
            }
        }
        interceptView = null
        islandView = null
        lpIntercept = null
        lpIsland = null
    }

    /** 展开拦截 + 灵动岛动画 */
    private fun engage() {
        if (state != STATE_ARMED) return
        state = STATE_ENGAGED
        GuardBus.guardState = GuardBus.STATE_ENGAGED
        interceptView?.cancelReplay()
        islandView?.setOpacity(prefs.opacity)
        islandView?.expand()
        ErrorLog.log("Guard", "防误触生效（手掌覆盖，屏蔽半屏）")
        updateNotification()
        GuardBus.notifyUi()
    }

    /** 取消防误触 + 退出动画 */
    private fun disengage() {
        if (state != STATE_ENGAGED) return
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        islandView?.collapse()
        streamActive = false
        prevScore = 0f
        lockoutUntil = System.currentTimeMillis() + LOCKOUT_MS
        updateNotification()
        GuardBus.notifyUi()
    }

    // ---------------- 触摸事件入口 ----------------

    fun onTouch(e: MotionEvent) {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            streamActive = true
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            streamActive = false
        }

        val sc = detector.score(e, density, (interceptView?.width ?: 0).toFloat())
        val now = System.currentTimeMillis()

        when (state) {
            STATE_ARMED -> {
                if (action == MotionEvent.ACTION_DOWN) {
                    interceptView?.beginGesture(e)
                }
                if (sc >= prefs.sensitivity && now >= lockoutUntil) {
                    ErrorLog.log(
                        "Guard",
                        "手掌判定命中 sc=${String.format(java.util.Locale.US, "%.2f", sc)} " +
                            "pts=${e.pointerCount} 阈值=${prefs.sensitivity}"
                    )
                    engage()
                    return
                }
            }
            STATE_ENGAGED -> {
                // 面积瞬间变小或全部抬起 => 立即取消（带退出动画）
                val collapsed = detector.collapsed(prevScore, sc)
                if (collapsed || !streamActive) {
                    disengage()
                    return
                }
            }
            else -> Unit
        }
        prevScore = sc
    }

    // ---------------- 视图 ----------------

    private inner class InterceptView(ctx: Context) : View(ctx) {
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var downAt = 0L
        private var tracking = false

        fun beginGesture(e: MotionEvent) {
            downX = e.rawX
            downY = e.rawY
            lastX = downX
            lastY = downY
            downAt = System.currentTimeMillis()
            tracking = true
        }

        fun cancelReplay() {
            tracking = false
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val action = e.actionMasked
            if (tracking && action == MotionEvent.ACTION_MOVE) {
                lastX = e.rawX
                lastY = e.rawY
            }
            onTouch(e)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && tracking && state == STATE_ARMED) {
                    maybeReplay()
                }
                tracking = false
            }
            return true
        }

        /** 手指操作透传：点按/滑动回放（raw 坐标为屏幕绝对坐标，兼容上下反转） */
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
        private const val HYST_MS = 1800L

        const val STATE_IDLE = 0
        const val STATE_ARMED = 1
        const val STATE_ENGAGED = 2

        @Volatile
        var instance: GuardService? = null

        fun refreshDetection() {
            instance?.fgManager?.refresh()
        }

        fun applyInvert() {
            instance?.applyInvertNow()
        }
    }
}

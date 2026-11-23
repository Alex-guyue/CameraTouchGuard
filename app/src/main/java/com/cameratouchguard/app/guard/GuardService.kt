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
import com.cameratouchguard.app.service.IShellTouchCallback
import com.cameratouchguard.app.service.TouchContact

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

        // 待命态不可触摸：相机收到原生触摸（零延迟）；手掌判定由原始触摸流+传感器完成
        val lpI = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = false)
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

        // Shizuku/Root 通道：启动驱动级原始触摸流（多指/压强/跨度全屏判定）
        startRawStream()
    }

    /** 待命态不触摸（原生透传），生效态可触摸（拦截） */
    private fun setInterceptTouchable(touchable: Boolean) {
        val lp = lpIntercept ?: return
        val v = interceptView ?: return
        lp.flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            (if (!touchable) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0)
        try {
            wm?.updateViewLayout(v, lp)
        } catch (t: Throwable) {
            ErrorLog.err("Guard", "更新窗口触摸属性失败", t)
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
        stopRawStream()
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
        setInterceptTouchable(true) // 生效中：拦截半屏触摸
        islandView?.setOpacity(prefs.opacity)
        islandView?.expand()
        ErrorLog.log("Guard", "防误触生效（手掌覆盖，屏蔽半屏触摸）")
        updateNotification()
        GuardBus.notifyUi()
    }

    /** 取消防误触 + 退出动画 */
    private fun disengage() {
        if (state != STATE_ENGAGED) return
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        setInterceptTouchable(false) // 回到待命：触摸原生透传给相机
        islandView?.collapse()
        streamActive = false
        prevScore = 0f
        lockoutUntil = System.currentTimeMillis() + LOCKOUT_MS
        updateNotification()
        GuardBus.notifyUi()
    }

    // ---------------- 触摸事件入口（仅 ENGAGED 态可收到：拦截层只在生效中可触摸） ----------------

    fun onTouch(e: MotionEvent) {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            streamActive = true
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            streamActive = false
        }
        val sc = detector.score(e, density, (interceptView?.width ?: 0).toFloat())
        if (state == STATE_ENGAGED) {
            // 面积瞬间变小或全部抬起 => 立即取消（带退出动画）
            val collapsed = detector.collapsed(prevScore, sc)
            if (collapsed || !streamActive) {
                disengage()
                return
            }
        }
        prevScore = sc
    }

    // ---------------- 原始触摸流（Shizuku/Root：getevent 驱动级数据，全半屏手掌判定） ----------------

    private val rawJudge = PalmRawJudge()
    private var rawStreamOn = false

    private val touchCallback = object : IShellTouchCallback.Stub() {
        override fun onFrame(contacts: Array<out TouchContact>?) {
            val list = contacts?.filterNotNull() ?: emptyList()
            main.post { handleRawFrame(list) }
        }
    }

    private fun handleRawFrame(all: List<TouchContact>) {
        if (state == STATE_IDLE) return
        val halfH = halfHeightPx
        val list = if (prefs.inverted) all.filter { it.y >= halfH } else all.filter { it.y < halfH }
        val palm = rawJudge.feed(
            list,
            resources.displayMetrics.widthPixels.toFloat(),
            halfH.toFloat(),
            System.currentTimeMillis()
        )
        when {
            palm && state == STATE_ARMED &&
                System.currentTimeMillis() >= lockoutUntil -> {
                ErrorLog.log("Guard", "原始触摸流判定手掌覆盖 => 触发防误触")
                engage()
            }

            !palm && state == STATE_ENGAGED -> {
                // 原始流恢复（触点清空）=> 延迟退出（与传感器共用退出检查）
                main.removeCallbacks(sensorReleaseCheck)
                main.postDelayed(sensorReleaseCheck, 400)
            }
        }
    }

    private fun startRawStream() {
        if (rawStreamOn) return
        if (ShellRunner.channel != ShellRunner.Channel.ROOT &&
            ShellRunner.channel != ShellRunner.Channel.SHIZUKU
        ) return
        Thread {
            if (!ShellRunner.ensureRemoteNow()) {
                ErrorLog.log("Raw", "UserService 未就绪，原始触摸流未启动")
                return@Thread
            }
            val svc = ShellRunner.remoteService() ?: return@Thread
            try {
                svc.startTouchStream(
                    touchCallback,
                    resources.displayMetrics.widthPixels,
                    halfHeightPx,
                    prefs.inverted
                )
                rawStreamOn = true
                ErrorLog.log("Raw", "原始触摸流已启动 channel=${ShellRunner.channel}")
            } catch (t: Throwable) {
                ErrorLog.err("Raw", "启动触摸流失败", t)
            }
        }.start()
    }

    private fun stopRawStream() {
        if (!rawStreamOn) return
        rawStreamOn = false
        rawJudge.reset()
        Thread {
            try {
                ShellRunner.remoteService()?.stopTouchStream()
                ErrorLog.log("Raw", "原始触摸流已停止")
            } catch (_: Throwable) {
            }
        }.start()
    }

    // ---------------- 视图 ----------------

    /** 拦截层：仅 ENGAGED 态可触摸（拦截），ARMED 态不可触摸（触摸原生透传给相机） */
    private inner class InterceptView(ctx: Context) : View(ctx) {
        override fun onTouchEvent(e: MotionEvent): Boolean {
            onTouch(e)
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

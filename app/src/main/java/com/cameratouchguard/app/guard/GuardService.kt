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
    private var pillView: DynamicIslandView? = null
    private var lpPill: WindowManager.LayoutParams? = null
    private var screenHPx = 0

    private var state = STATE_IDLE
    private var streamActive = false
    private var prevScore = 0f
    private var lockoutUntil = 0L
    private var sensorMonitor: PalmSensorMonitor? = null

    /** 传感器恢复（手掌移开）后的延迟退出检查 */
    private val sensorReleaseCheck = Runnable {
        if (state == STATE_ENGAGED) {
            disengage("传感器/原始流恢复且无持续覆盖")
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
        // 修复通道竞态：模式就绪晚于武装时，此刻补启动原始触摸流（此前只会静默失败，永不重试）
        if (state == STATE_ARMED && !rawStreamOn &&
            (ShellRunner.channel == ShellRunner.Channel.ROOT ||
                ShellRunner.channel == ShellRunner.Channel.SHIZUKU)
        ) {
            ErrorLog.log("Raw", "通道就绪，补启动原始触摸流")
            startRawStream()
        }
        updateNotification()
        GuardBus.notifyUi()
    }

    private fun arm() {
        val manager = wm ?: return
        if (pillView != null) return

        val screenH = try {
            manager.currentWindowMetrics.bounds.height()
        } catch (t: Throwable) {
            resources.displayMetrics.heightPixels
        }
        screenHPx = screenH
        halfHeightPx = screenH / 2
        val topY = if (prefs.inverted) screenH - halfHeightPx else 0
        ErrorLog.log("Guard", "武装: half=$halfHeightPx topY=$topY inverted=${prefs.inverted}")

        // 待命态绝不添加覆盖半屏的窗口：只有一个小胶囊提示（不可触摸）。
        // 结构性保证透传：触摸原生直达相机，OEM 对 NOT_TOUCHABLE 的兼容差异不再可能影响透传。
        showPill()
        if (pillView == null) return // 胶囊添加失败则不武装

        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        GuardBus.notifyUi()

        // 传感器辅助判定（距离/光线），需持续覆盖才触发
        if (prefs.sensorAssist) {
            sensorMonitor?.stop()
            sensorMonitor = PalmSensorMonitor(this) { covered ->
                main.post { handleSensorCovered(covered) }
            }.also { it.start() }
        } else {
            sensorMonitor?.stop()
            sensorMonitor = null
        }

        // 灵敏度接线到原始流阈值 + 启动驱动级原始触摸流（带重试，防通道竞态）
        rawJudge.configure(prefs.sensitivity)
        rawFrames = 0
        rawContacts = 0
        rawLastFrameAt = 0
        startRawStream()
        main.removeCallbacks(rawHeartbeat)
        main.postDelayed(rawHeartbeat, 3000)
    }

    /** 小胶囊提示窗（230x56dp，不可触摸）：待命态唯一可见窗口 */
    private fun showPill() {
        val manager = wm ?: return
        if (pillView != null) return
        val pillW = (230 * density).toInt()
        val pillH = (56 * density).toInt()
        val lpP = overlayLp(pillW, pillH, touchable = false)
        lpP.x = ((resources.displayMetrics.widthPixels - pillW) / 2).coerceAtLeast(0)
        lpP.y = if (prefs.inverted) screenHPx - pillH else (10 * density).toInt()
        pillView = DynamicIslandView(this).also { iv ->
            iv.setOpacity(prefs.opacity)
            iv.setBottomAnchored(prefs.inverted)
            lpPill = lpP
            try {
                manager.addView(iv, lpP)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "添加胶囊失败", t)
                pillView = null
                lpPill = null
            }
            iv.onShownAsPill()
        }
    }

    private fun removePill() {
        pillView?.let { v ->
            try {
                wm?.removeView(v)
            } catch (_: Throwable) {
            }
        }
        pillView = null
        lpPill = null
    }

    /** 传感器判定入口：持续覆盖才触发（延迟随灵敏度 800~2400ms）；移开=>延迟退出 */
    private var sensorCoveredNow = false

    /** 传感器触发延迟随灵敏度缩放：灵敏度高 => 更快触发 */
    private fun sensorEngageDelayMs(): Long {
        val t = ((prefs.sensitivity - 0.10f) / 0.40f).coerceIn(0f, 1f)
        return (2400 - 1600 * t).toLong()
    }

    private val sensorEngageCheck = Runnable {
        if (state == STATE_ARMED && sensorCoveredNow && prefs.sensorAssist &&
            System.currentTimeMillis() >= lockoutUntil
        ) {
            engage("传感器持续覆盖 ${sensorEngageDelayMs()}ms")
        }
    }

    private fun handleSensorCovered(covered: Boolean) {
        sensorCoveredNow = covered
        ErrorLog.log("Sensor", "状态=${if (covered) "覆盖" else "移开"} state=$state")
        when {
            covered && state == STATE_ARMED -> {
                main.removeCallbacks(sensorEngageCheck)
                val delay = sensorEngageDelayMs()
                ErrorLog.log("Sensor", "覆盖持续 ${delay}ms 后判定触发")
                main.postDelayed(sensorEngageCheck, delay)
            }

            !covered && state == STATE_ARMED -> {
                main.removeCallbacks(sensorEngageCheck)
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
        main.removeCallbacks(sensorEngageCheck)
        main.removeCallbacks(sensorReleaseCheck)
        main.removeCallbacks(rawHeartbeat)
        val manager = wm ?: return
        listOfNotNull(interceptView, islandView, pillView).forEach {
            try {
                manager.removeView(it)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "移除窗口失败", t)
            }
        }
        interceptView = null
        islandView = null
        pillView = null
        lpIntercept = null
        lpIsland = null
        lpPill = null
    }

    /** 展开拦截：此时才添加覆盖半屏的拦截窗与灵动岛面板（reason 记入日志便于回溯） */
    private fun engage(reason: String) {
        if (state != STATE_ARMED || interceptView != null) return
        val manager = wm ?: return
        state = STATE_ENGAGED
        GuardBus.guardState = GuardBus.STATE_ENGAGED

        val topY = if (prefs.inverted) screenHPx - halfHeightPx else 0
        val lpI = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = true)
        lpI.y = topY
        interceptView = InterceptView(this).also {
            lpIntercept = lpI
            try {
                manager.addView(it, lpI)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "添加拦截窗失败", t)
                interceptView = null
                lpIntercept = null
            }
        }
        val lpW = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = false)
        lpW.y = topY
        islandView = DynamicIslandView(this).also { iv ->
            iv.setOpacity(prefs.opacity)
            iv.setBottomAnchored(prefs.inverted)
            lpIsland = lpW
            try {
                manager.addView(iv, lpW)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "添加灵动岛失败", t)
                islandView = null
                lpIsland = null
            }
            iv.expand()
        }
        removePill()
        ErrorLog.log("Guard", "防误触生效（$reason）")
        updateNotification()
        GuardBus.notifyUi()
    }

    /** 取消防误触：移除半屏窗口，恢复小胶囊，触摸回到原生透传 */
    private fun disengage(reason: String = "手掌移开") {
        if (state != STATE_ENGAGED) return
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        val manager = wm
        islandView?.let { v ->
            try {
                manager?.removeView(v)
            } catch (_: Throwable) {
            }
        }
        interceptView?.let { v ->
            try {
                manager?.removeView(v)
            } catch (_: Throwable) {
            }
        }
        islandView = null
        lpIsland = null
        interceptView = null
        lpIntercept = null
        showPill()
        streamActive = false
        prevScore = 0f
        lockoutUntil = System.currentTimeMillis() + LOCKOUT_MS
        ErrorLog.log("Guard", "防误触解除（$reason）")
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

    // 原始流活性统计（诊断"不会触发"：能看出数据是否进来、是否被过滤）
    private var rawFrames = 0L
    private var rawContacts = 0L
    private var rawLastLog = 0L
    private var lastPalmRaw = false
    private var rawLastFrameAt = 0L

    /**
     * 原始流心跳（3s 一条，用户日志可见）：
     * svc 统计 lines/emitted 与 app 侧末帧年龄对照，区分三种故障——
     *  lines=0        => getevent 无输出（权限/设备问题）
     *  lines>0 emitted=0 => 解析未产生帧
     *  emitted>0 但末帧极旧 => 应用侧回调断链
     */
    private val rawHeartbeat = object : Runnable {
        override fun run() {
            if (state != STATE_ARMED) return
            val since = if (rawLastFrameAt == 0L) -1L else System.currentTimeMillis() - rawLastFrameAt
            Thread {
                val stats = try {
                    ShellRunner.remoteService()?.streamStats() ?: "svc=null"
                } catch (t: Throwable) {
                    "查询失败:${t.message}"
                }
                main.post {
                    if (state == STATE_ARMED) {
                        ErrorLog.log("Raw", "心跳: streamOn=$rawStreamOn 末帧距今=${since}ms [$stats]")
                        main.postDelayed(this, 3000)
                    }
                }
            }.start()
        }
    }

    private fun handleRawFrame(all: List<TouchContact>) {
        if (state == STATE_IDLE) return
        rawFrames++
        rawContacts += all.size
        val now = System.currentTimeMillis()
        rawLastFrameAt = now
        val halfH = halfHeightPx
        val list = if (prefs.inverted) all.filter { it.y >= halfH } else all.filter { it.y < halfH }
        if (now - rawLastLog >= 3000) {
            rawLastLog = now
            ErrorLog.log(
                "Raw",
                "流活性: 帧=$rawFrames 触点=$rawContacts 本帧=${list.size} palm=$lastPalmRaw"
            )
        }
        val palm = rawJudge.feed(
            list,
            resources.displayMetrics.widthPixels.toFloat(),
            now
        )
        lastPalmRaw = palm
        when {
            palm && state == STATE_ARMED &&
                System.currentTimeMillis() >= lockoutUntil -> {
                engage("原始触摸流判定手掌覆盖")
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
        Thread {
            var attempts = 0
            while (!rawStreamOn && state == STATE_ARMED && attempts < 6) {
                attempts++
                if (ShellRunner.channel != ShellRunner.Channel.ROOT &&
                    ShellRunner.channel != ShellRunner.Channel.SHIZUKU
                ) {
                    if (attempts == 1) {
                        ErrorLog.log("Raw", "通道=${ShellRunner.channel}，原始流等待模式就绪…(重试 $attempts/6)")
                    }
                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    continue
                }
                if (!ShellRunner.ensureRemoteNow()) {
                    ErrorLog.log("Raw", "UserService 未就绪(重试 $attempts/6)")
                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    continue
                }
                val svc = ShellRunner.remoteService()
                if (svc == null) {
                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    continue
                }
                try {
                    svc.startTouchStream(
                        touchCallback,
                        resources.displayMetrics.widthPixels,
                        halfHeightPx,
                        prefs.inverted
                    )
                    rawStreamOn = true
                    rawLastLog = 0L
                    ErrorLog.log("Raw", "原始触摸流已启动（第${attempts}次尝试成功）")
                } catch (t: Throwable) {
                    ErrorLog.err("Raw", "启动触摸流失败(重试 $attempts/6)", t)
                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }
            if (!rawStreamOn && state == STATE_ARMED) {
                ErrorLog.log("Raw", "原始触摸流未能启动——自动触发将仅依赖传感器辅助(开关=${prefs.sensorAssist})")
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

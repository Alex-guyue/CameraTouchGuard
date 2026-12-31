package com.cameratouchguard.app.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.HandlerThread
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.MainActivity
import com.cameratouchguard.app.ProjectionBridgeActivity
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
import java.io.FileInputStream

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

    /** v0.2.8o 武装代际：captureBackdrop 是异步的（截图≈1s），回调挂载胶囊前校验代际，
     *  防止"解除/再武装发生在截图途中"时旧回调把胶囊挂回来（幽灵胶囊） */
    @Volatile private var armGen = 0

    /** v0.2.8o 面板玻璃底图缓存：武装采集成功即缓存，pull/engage 直接复用——
     *  此前 engage 重新"隐藏-截图-恢复"（≈半秒 INVISIBLE）= 用户实测的展开闪烁。
     *  生命周期：武装采集→缓存→跟手/接管续用→detachWindows 时回收 */
    private var panelBlurCache: Bitmap? = null
    private var panelRawCache: Bitmap? = null
    private var pillScreenCache: Bitmap? = null
    private var streamActive = false
    private var prevScore = 0f
    private var lockoutUntil = 0L
    private var sensorMonitor: PalmSensorMonitor? = null

    /** 完全退出中：拦截一切"重发通知"的路径，防止孤儿常驻通知 */
    @Volatile
    private var exiting = false

    /** 窗口注册表：所有成功 addView 的窗口都登记于此，detach 时无差别全部移除，
     *  从机制上杜绝任何状态机竞态造成的孤儿悬浮窗 */
    private val attachedWindows = LinkedHashSet<View>()

    // ---------- 实验室：实时模糊背景（MediaProjection 低分辨率采集） ----------
    private var projectionRequested = false
    private var projection: MediaProjection? = null
    private var blurReader: ImageReader? = null
    private var blurDisplay: android.hardware.display.VirtualDisplay? = null
    private val blurScale = 3  // 采集分辨率 1/3（1/6 有马赛克感，1/3 双线性放大后细腻）
    private var blurThread: HandlerThread? = null
    private var blurHandler: android.os.Handler? = null

    // ===== v0.2.8o 苏库实时录屏管线（shell screenrecord 裸流→MediaCodec→帧回调）=====
    // 不走用户态 MediaProjection：无授权弹窗、无跳转。仅 Shizuku/ROOT 通道可用；
    // 无通道时回退旧授权流（实验室开关走系统弹窗）。
    @Volatile private var shellLiveRunning = false
    private var shellLiveThread: Thread? = null
    private var shellLiveDecoder: android.media.MediaCodec? = null
    private var shellLiveReader: ImageReader? = null
    @Volatile private var shellLiveStop = false
    @Volatile private var shellLiveFrameCount = 0
    /** v0.2.8o 熔断计数：连续启动失败次数（成功后清零） */
    @Volatile private var openFailStreak = 0
    /** v0.2.8o 当前会话流结束标志（onData 空数组/停止时置位 → 关管道写端解锁解码读） */
    @Volatile private var streamEndFlag = false

    private fun startShellLiveCapture() {
        // v0.2.8o 诊断显性化：此前两个静默 early-return 造成"实时模糊失效且无日志"排查盲区
        if (shellLiveRunning) {
            ErrorLog.warn("Guard", "实时管线已在运行，忽略重复启动请求")
            return
        }
        if (ShellRunner.channel != ShellRunner.Channel.SHIZUKU && ShellRunner.channel != ShellRunner.Channel.ROOT) {
            ErrorLog.warn("Guard", "实时管线启动被拒：通道=${ShellRunner.channel}（仅苏库/ROOT）")
            return
        }
        shellLiveRunning = true
        shellLiveStop = false
        ErrorLog.log("Guard", "苏库实时录屏管线启动（shell screenrecord，零授权）")
        shellLiveThread = Thread {
            val dw = resources.displayMetrics.widthPixels
            val dh = screenHPx
            val liveW = (dw / blurScale).coerceAtLeast(32)
            val liveH = (dh / blurScale).coerceAtLeast(32)
            while (!shellLiveStop) {
                val svc = ShellRunner.remoteService()
                if (svc == null) {
                    try { Thread.sleep(1500) } catch (_: Throwable) {}
                    continue
                }
                // v0.2.8o binder 流回调版（用户要求弃用文件中转）：shell 侧读 screenrecord
                // stdout 分块经 onData 回传；app 侧接收线程写入管道 → 解码线程照常阻塞读
                val inPipe = java.io.PipedOutputStream()
                val inStream = java.io.PipedInputStream(inPipe, 1 shl 20)  // 1MB 缓冲
                val firstData = java.util.concurrent.atomic.AtomicBoolean(false)
                val cb = object : com.cameratouchguard.app.service.IShellStreamCallback {
                    override fun onData(chunk: ByteArray?) {
                        try {
                            inPipe.write(chunk ?: return)
                            if (chunk.isNotEmpty()) firstData.set(true)
                        } catch (_: Throwable) {}
                    }
                }
                var started = false
                try { started = svc.openScreenStreamV2(liveW, liveH, 3500, cb) } catch (t: Throwable) {
                    ErrorLog.err("Guard", "openScreenStreamV2 失败: " + (t.message ?: "?") +
                        "（若反复失败请重启 Shizuku 服务刷新 UserService）")
                }
                if (!started) {
                    // v0.2.8o 失败原因透传（ShellService 独立进程 Log 抓不到——回读落盘文件）
                    val why = try {
                        ShellRunner.exec("cat /data/local/tmp/ctg_open_err.txt 2>/dev/null").take(160)
                    } catch (_: Throwable) { "" }
                    ErrorLog.err("Guard", "openScreenStreamV2 返回 false (#" + openFailStreak + ")：" +
                        if (why.isBlank()) "无落盘原因（binder 层失败）" else why)
                    // v0.2.8o 熔断：连续 3 次启动失败 → 本会话停用管线（显性黑底），
                    // 杜绝 1.5s 无限重试叠加镜像会话拖垮系统合成
                    openFailStreak++
                    if (openFailStreak >= 3) {
                        shellLiveStop = true
                        shellLiveRunning = false
                        ErrorLog.err("Guard", "实时管线连续 3 次启动失败 → 本会话熔断停用（悬浮窗显性黑底；重进相机或重开实时模糊开关可恢复）")
                        break
                    }
                    try { inPipe.close() } catch (_: Throwable) {}
                    try { inStream.close() } catch (_: Throwable) {}
                    try { Thread.sleep(1500) } catch (_: Throwable) {}
                    continue
                }
                openFailStreak = 0
                // 接收结束哨兵：onData(空数组)=流结束 → 关闭管道写端（解码线程 read 立即 -1）
                streamEndFlag = false
                val endWatcher = Thread {
                    while (!streamEndFlag && !shellLiveStop) {
                        try { Thread.sleep(80) } catch (_: Throwable) { return@Thread }
                    }
                    try { inPipe.close() } catch (_: Throwable) {}
                }
                endWatcher.isDaemon = true
                endWatcher.start()
                try { decodeScreenStream(inStream, liveW, liveH, firstData) } catch (t: Throwable) {
                    ErrorLog.warn("Guard", "screenrecord 解码流异常: " + (t.message ?: "?"))
                }
                streamEndFlag = true
                try { svc.stopScreenStream() } catch (_: Throwable) {}
                if (!shellLiveStop) {
                    // v0.2.8o 流中断诊断：screenrecord 的报错走 stderr，落盘后回读
                    val diag = try {
                        ShellRunner.exec("cat /data/local/tmp/ctg_sr_err.txt 2>/dev/null").take(220)
                    } catch (_: Throwable) { "" }
                    ErrorLog.warn("Guard", "screenrecord 流中断（已解码 " + shellLiveFrameCount + " 帧）诊断：" +
                        (if (diag.isBlank()) "无stderr记录" else diag))
                    // 180s 到上限/流断开 → 自动重启续流
                    try { Thread.sleep(120) } catch (_: Throwable) {}
                }
            }
            ErrorLog.log("Guard", "苏库实时录屏管线退出")
        }.also { it.start() }
    }

    private fun stopShellLiveCapture() {
        if (!shellLiveRunning) return
        shellLiveStop = true
        shellLiveRunning = false
        try { shellLiveThread?.interrupt() } catch (_: Throwable) {}
        shellLiveThread = null
        // v0.2.8o 竞态修复（用户日志 Invalid to call during stop()）：不再并发 stop/release
        // codec——置 stop 标志后由 decodeScreenStream 的 finally 统一释放；流关闭由
        // endWatcher/ShellService 停止级联完成
        try { shellLiveReader?.close() } catch (_: Throwable) {}
        shellLiveReader = null
        // v0.2.8o 双保险终止：read 管道不可中断（线程会挂着直到进程死），remote null
        // （Shizuku 抖动/服务死亡）时 binder 调不到 → 孤儿 screenrecord 继续持镜像
        // display 拖垮全局合成（用户实测"关 Shizuku 服务也不行，关 USB 调试才恢复"）。
        try { ShellRunner.remoteService()?.stopScreenStream() } catch (_: Throwable) {}
        try {
            ShellRunner.exec("pkill -f 'screenrecord --output-format=h26[4]' 2>/dev/null; echo K")
            ErrorLog.log("Guard", "实时管线已停止（binder+特征pkill双保险）")
        } catch (_: Throwable) {
            ErrorLog.warn("Guard", "实时管线特征清理无通道可用（服务死亡时子进程由 180s time-limit 自愈）")
        }
    }

    private var shellLiveCbHandler: android.os.Handler? = null

    /** screenrecord H.264 裸流 → MediaCodec → ImageReader(RGBA) → 帧回调。
     *  解码输出直接走 ImageReader Surface（零 YUV 转换）；SPS/PPS 随流带内馈入。 */
    private fun decodeScreenStream(input: java.io.PipedInputStream, liveW: Int, liveH: Int, firstData: java.util.concurrent.atomic.AtomicBoolean) {
        val reader = ImageReader.newInstance(liveW, liveH, PixelFormat.RGBA_8888, 3)
        shellLiveReader = reader
        val cbHandler = shellLiveCbHandler ?: run {
            val th = HandlerThread("guard_shelllive").also { it.start() }
            val h = android.os.Handler(th.looper)
            shellLiveCbHandler = h
            h
        }
        val fmt = android.media.MediaFormat.createVideoFormat("video/avc", liveW, liveH).apply {
            setInteger(android.media.MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(android.media.MediaFormat.KEY_MAX_WIDTH, liveW)
            setInteger(android.media.MediaFormat.KEY_MAX_HEIGHT, liveH)
        }
        val codec = android.media.MediaCodec.createDecoderByType("video/avc")
        shellLiveDecoder = codec
        codec.configure(fmt, reader.surface, null, 0)
        codec.start()
        val buf = ByteArray(64 * 1024)
        var ptsUs = 0L
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            try {
                val bmp = imageToBitmap(img)
                if (bmp != null) {
                    shellLiveFrameCount++
                    if (!liveLogged) {
                        liveLogged = true
                        ErrorLog.log("Guard", "苏库录屏首帧 " + bmp.width + "x" + bmp.height)
                    }
                    applyLiveBackdrop(bmp)
                }
            } catch (_: Throwable) {
            } finally {
                try { img.close() } catch (_: Throwable) {}
            }
        }, cbHandler)
        val info = android.media.MediaCodec.BufferInfo()
        var eos = false
        // 会话级结束标志（区别于全局 shellLiveStop：180s 到限正常续流时全局标志必须保持 false）
        val sessionEnded = java.util.concurrent.atomic.AtomicBoolean(false)
        // v0.2.8o 独立看门狗线程：读管道是阻塞式调用（不可中断），此前看门狗放在
        // read 之后的循环里——read 卡死则永远走不到（本轮"模糊未生效"的排查盲区）。
        // 现由外部线程监控：零帧超时主动 kill screenrecord 进程解锁阻塞 read。
        val watchdog = Thread {
            val t0 = android.os.SystemClock.elapsedRealtime()
            var last = 0
            var zeroStreak = 0
            while (!sessionEnded.get()) {
                try { Thread.sleep(5000) } catch (_: Throwable) { return@Thread }
                if (sessionEnded.get() || shellLiveStop) break
                val frames = shellLiveFrameCount
                val el = android.os.SystemClock.elapsedRealtime() - t0
                if (frames == last) {
                    zeroStreak++
                    ErrorLog.warn("Guard", "苏库录屏 5s 无新帧（累计 " + frames + "，已运行 " +
                        (el / 1000) + "s）诊断：" + readSrDiag().ifBlank { "无stderr记录" })
                    if (frames == 0 && el >= 10000) {
                        ErrorLog.err("Guard", "苏库录屏 10s 零帧 → 主动终止 screenrecord 解锁阻塞读")
                        try { ShellRunner.remoteService()?.stopScreenStream() } catch (_: Throwable) {}
                        try {
                            ShellRunner.exec("pkill -f 'screenrecord --output-format=h26[4]' 2>/dev/null; echo K")
                        } catch (_: Throwable) {}
                    }
                    if (zeroStreak >= 3) {
                        // v0.2.8o 熔断：连续 15s 零帧 → 本会话停用管线（显性黑底），
                        // 防无限重启叠加镜像会话拖垮 SurfaceFlinger（偶现全局卡顿根源）
                        shellLiveStop = true
                        shellLiveRunning = false
                        openFailStreak = 0
                        ErrorLog.err("Guard", "实时管线连续 15s 零帧 → 本会话熔断停用（悬浮窗显性黑底；重进相机可恢复）")
                        try { ShellRunner.remoteService()?.stopScreenStream() } catch (_: Throwable) {}
                        try {
                            ShellRunner.exec("pkill -f 'screenrecord --output-format=h26[4]' 2>/dev/null; echo K")
                        } catch (_: Throwable) {}
                        sessionEnded.set(true)
                        break
                    }
                } else {
                    zeroStreak = 0
                }
                last = frames
            }
        }
        watchdog.start()
        try {
        while (!shellLiveStop && !eos) {
            // 馈入
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                val ib = codec.getInputBuffer(idx) ?: break
                val n = input.read(buf)
                if (n > 0) {
                    if (!firstData.getAndSet(true)) {
                        ErrorLog.log("Guard", "实时流首段数据已到达（" + n + " 字节，binder 流正常）")
                    }
                    ib.clear(); ib.put(buf, 0, n)
                    // v0.2.8o PTS 递增（30fps 假设）：此前恒 0 会让解码器/渲染端丢帧
                    ptsUs += 33_333
                    codec.queueInputBuffer(idx, 0, n, ptsUs, 0)
                } else {
                    // 管道模式：EOF=写端关闭（流结束/停止）→ 本段结束
                    codec.queueInputBuffer(idx, 0, 0, ptsUs, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eos = true
                }
            }
            // 取出（解码直写 reader.surface，无需取字节）
            while (true) {
                val o = codec.dequeueOutputBuffer(info, 0)
                if (o >= 0) codec.releaseOutputBuffer(o, true)
                else if (o == android.media.MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED ||
                    o == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                else break
            }
        }
        } finally {
            sessionEnded.set(true)  // 看门狗线程退出（不动全局 shellLiveStop）
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
            try { input.close() } catch (_: Throwable) {}
        }
    }

    private fun readSrDiag(): String = try {
        ShellRunner.exec("cat /data/local/tmp/ctg_sr_err.txt 2>/dev/null").take(220)
    } catch (_: Throwable) { "" }

    private fun bmpW(b: android.graphics.Bitmap): String = b.width.toString() + "x" + b.height

    /** v0.2.8o 采集源去自反馈：把自家玻璃覆盖区（展开面板=整宽半屏矩形）内的像素
     *  用另一半屏真实内容做垂直镜像填充——面板区不再包含自己的渲染结果，
     *  模糊/折射源纯净。仅改烘焙源位图，不动用户看到的画面。 */
    private fun maskOutOwnGlass(raw: Bitmap) {
        try {
            val w = raw.width
            val h = raw.height
            val scale = w.toFloat() / resources.displayMetrics.widthPixels
            // v0.2.8o 胶囊矩形去自反馈：ARMED 态自家玻璃=小胶囊（截屏兜底移除后胶囊
            // 底图来自实时帧，胶囊自身会出现在采集画面里 → 白化递归），镜像延展填充
            val lp = lpPill
            if (lp != null && pillView != null) {
                mirrorFill(
                    raw,
                    (lp.x * scale).toInt().coerceIn(0, w - 1),
                    (lp.y * scale).toInt().coerceIn(0, h - 1),
                    (lp.width * scale).toInt().coerceAtLeast(1),
                    (lp.height * scale).toInt().coerceAtLeast(1)
                )
            }
            val maskH = (halfHeightPx * scale).toInt().coerceIn(4, h / 2)
            val top = if (prefs.inverted) h - maskH else 0
            val px = IntArray(w * maskH)
            raw.getPixels(px, 0, w, 0, top, w, maskH)
            // 垂直镜像：以面板边界为轴，把另一侧半屏逐行翻转填入（顶部面板←下半屏，反之亦然）
            val mirrored = IntArray(w * maskH)
            for (y in 0 until maskH) {
                val srcY = if (!prefs.inverted) 2 * maskH - 1 - y else maskH - 1 - y
                val clamped = srcY.coerceIn(0, h - 1)
                System.arraycopy(px, clamped * w, mirrored, y * w, w)
            }
            raw.setPixels(mirrored, 0, w, 0, top, w, maskH)
        } catch (_: Throwable) {
        }
    }

    /** v0.2.8o 小矩形镜像填充：以矩形底边为轴，从矩形下方逐行取镜像源覆盖矩形内容 */
    private fun mirrorFill(raw: Bitmap, x0: Int, y0: Int, fw: Int, fh: Int) {
        try {
            val w = raw.width
            val h = raw.height
            val fw2 = fw.coerceAtMost(w - x0)
            val fh2 = fh.coerceAtMost(h - y0)
            if (fw2 <= 0 || fh2 <= 0) return
            val mirrored = IntArray(fw2 * fh2)
            val srcRow = IntArray(fw2)
            for (y in 0 until fh2) {
                val srcY = (y0 + fh2 + (fh2 - y)).coerceIn(0, h - 1)
                raw.getPixels(srcRow, 0, fw2, x0, srcY, fw2, 1)
                System.arraycopy(srcRow, 0, mirrored, y * fw2, fw2)
            }
            raw.setPixels(mirrored, 0, fw2, x0, y0, fw2, fh2)
        } catch (_: Throwable) {
        }
    }

    private fun startProjection(mp: MediaProjection) {
        releaseProjection()
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { releaseProjection() }
            }
        }, main)
        val vw = (resources.displayMetrics.widthPixels / blurScale).coerceAtLeast(16)
        val vh = (screenHPx / blurScale).coerceAtLeast(16)
        val reader = ImageReader.newInstance(vw, vh, PixelFormat.RGBA_8888, 2)
        blurReader = reader
        blurDisplay = mp.createVirtualDisplay(
            "guard_realtime_blur", vw, vh, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, main
        )
        // 60 帧模式：逐帧回调（随屏幕刷新率 ~60Hz 推送），后台线程解码+合成渐变模糊
        val th = HandlerThread("guard_blur").also { it.start() }
        blurThread = th
        blurHandler = android.os.Handler(th.looper)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (state != STATE_ENGAGED) {
                try { img.close() } catch (_: Throwable) {}
                return@setOnImageAvailableListener
            }
            try {
                imageToBitmap(img)?.let { bmp -> applyLiveBackdrop(bmp) }
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "实时模糊帧失败", t)
            }
        }, blurHandler)
    }

    private fun releaseProjection() {
        blurHandler = null
        try {
            blurThread?.quitSafely()
        } catch (_: Throwable) {
        }
        blurThread = null
        try {
            blurDisplay?.release()
        } catch (_: Throwable) {
        }
        blurDisplay = null
        try {
            blurReader?.close()
        } catch (_: Throwable) {
        }
        blurReader = null
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
        projection = null
        islandView?.setGlassBackdrop(null, null)
        pillView?.setScreenGlass(null, 0, 0, 1, 1)
    }

    /** Image(RGBA_8888) -> Bitmap（兼容行Stride填充），用完即 close */
    /** VD 帧通道对调决策：null=未校准（默认不对调）；由四色探针 screencap 实测决定，进程内缓存 */
    @Volatile private var vdSwapDecided: Boolean? = null
    // v28.15 解码缓冲池复用（v28.16 起无烘焙，仅解码与探针使用）
    private val vdBufPool = arrayOfNulls<Bitmap>(4)
    // v0.2.3.10：UI 专用双缓冲（与解码池解耦，主线程渲染与 capture 写入永不碰同一张图）
    private val vdUiBufs = arrayOfNulls<Bitmap>(2)
    private var vdUiIdx = 0
    @Volatile private var vdUiInFlight = false
    @Volatile private var vdHwPendingImg: Image? = null
    @Volatile private var vdHwInflight: Image? = null
    @Volatile private var vdHwClosing: Image? = null

    private fun saveProbeMedia(bmp: Bitmap, n: Long) {
        try {
            val cv = android.content.ContentValues()
            cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "vd_probe_" + n + ".png")
            cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/CTG")
            val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                android.util.Log.i("VD", "探针已存相册 Pictures/CTG: " + uri)
            } else android.util.Log.w("VD", "探针MediaStore插入失败")
        } catch (t: Throwable) { android.util.Log.w("VD", "探针MediaStore异常", t) }
    }
    private var vdLastFrameMs = 0L
    private var vdProbeTick = 0
    // v28.20：最新帧优先（任一时刻最多一个排队微图烘焙，延迟=单次烘焙耗时≈几 ms）
    @Volatile private var vdPendingBmp: Bitmap? = null
    @Volatile private var vdBakeQueued = false
    /** v0.2.8 磨砂烘焙目标周期：按烘焙实际耗时自适应补偿（release=max(4, 16-耗时)），
     *  磨砂层 ~60fps（CPU 物理上限；120 帧需 GPU 离屏管线，本机 RenderEffect 有设备级 bug）。
     *  26px 模糊下 60fps 与 120fps 视觉无差；原样层/镜像仍跟满设备刷新率 */
    private val VD_BAKE_TARGET_MS = 16L
    /** v0.2.7 GPU 路径：img 延迟 2 帧关闭环形槽（渲染与玻璃采样完成前缓冲必须存活），
     *  maxImages=4 → 生产者仍有 2 槽可用不阻塞 */
    private val vdImgRing = arrayOfNulls<android.media.Image>(2)
    private val vdHbRing = arrayOfNulls<android.hardware.HardwareBuffer>(2)
    private var vdImgRingIdx = 0
    /** GPU 路径熔断：wrap/读回任一环节失败即永久回退 CPU 路径（v28.8 教训：不做反复重试） */
    @Volatile private var vdGpuBroken = false
    private var bakeCount = 0
    private var vdBufIdx = 0
    @Volatile private var vdSwapKnown = false  // 持久化决策已加载
    private var vdCalibRunning = false
    @Volatile private var vdCalibFrame: Bitmap? = null  // 校准期间保留的原始帧（含探针画面）
    @Volatile private var vdCalibHold = false           // 校准期间 listener 暂存一帧原始位图
    private var vdStrideLogged = false
    private var i2bErrLast = 0L
    private var vdSwizzlePaint: android.graphics.Paint? = null

    /** R<->B 通道互换（GPU/Skia 一次 draw，开销 ~2ms） */
    private fun swizzleRB(src: Bitmap): Bitmap {
        val p = vdSwizzlePaint ?: android.graphics.Paint().also { paint ->
            val m = floatArrayOf(
                0f, 0f, 1f, 0f, 0f,   // R_out = B_in
                0f, 1f, 0f, 0f, 0f,   // G
                1f, 0f, 0f, 0f, 0f,   // B_out = R_in
                0f, 0f, 0f, 1f, 0f    // A
            )
            paint.colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(m))
            vdSwizzlePaint = paint
        }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(out).drawBitmap(src, 0f, 0f, p)
        return out
    }

    /** Lab 手动覆盖即时生效：开=强制对调；关=清决策回到自动自检 */
    fun isArmed(): Boolean = state == STATE_ARMED
    fun isPulling(): Boolean = pillPulling

    fun applyManualSwap(on: Boolean) {
        vdSwapDecided = if (on) true else null
    }

    /** 字节序本地自检（备用诊断）。主路径：用户实测写死 swap=true（红蓝互换） */
    @Volatile private var vdLaunching = false   // 按钮直启会话进行中（VD_LAUNCH 已受理、屏未就绪）
    @Volatile var vdAppPkg: String? = null      // 虚拟屏内目标应用（teardown 时 force-stop，避免回主屏全屏弹出）
    private var vdPendingImg: android.media.Image? = null  // 硬件缓冲帧延迟关闭（渲染完成前缓冲必须存活）
    private var vdHwCount = 0L

    private fun startColorCalibration() {
        val sp = getSharedPreferences("vd_color", MODE_PRIVATE)
        if (sp.getBoolean("vd_swap_manual", false)) {
            vdSwapDecided = true
            ErrorLog.log("VD", "色彩：手动覆盖生效（红蓝互换）")
            return
        }
        // v12 教训：慢路径改行级字节拷贝后与快路径语义一致（内存原样），旧写死 swap=true 会二次对调（开关无效果实锤）。
        // 恢复自检决定：自检直接测量"当前管线"（画红读回），判什么用什么。
        if (vdSwapDecided != null || vdCalibRunning) return
        vdCalibRunning = true
        Thread {
            try {
                val r = android.media.ImageReader.newInstance(64, 64, android.graphics.PixelFormat.RGBA_8888, 2)
                val surf = r.surface
                val c = try { surf.lockHardwareCanvas() } catch (_: Throwable) { null }
                if (c == null) { ErrorLog.warn("VD", "字节序自检失败：lockHardwareCanvas 为空"); return@Thread }
                c.drawColor(0xFFFF0000.toInt())
                try { surf.unlockCanvasAndPost(c) } catch (_: Throwable) {}
                var img: android.media.Image? = null
                var waited = 0L
                while (img == null && waited < 600) {
                    img = try { r.acquireLatestImage() } catch (_: Throwable) { null }
                    if (img == null) { Thread.sleep(15); waited += 15 }
                }
                if (img == null) { ErrorLog.warn("VD", "字节序自检失败：未取回测试帧"); return@Thread }
                val raw = imageToBitmap(img)
                try { img.close() } catch (_: Throwable) {}
                try { r.close() } catch (_: Throwable) {}
                if (raw == null) { ErrorLog.warn("VD", "字节序自检失败：测试帧转换失败"); return@Thread }
                val px = raw.getPixel(32, 32)
                val rr = (px shr 16) and 0xFF; val bb = px and 0xFF
                val decide = when {
                    rr >= 200 && bb <= 60 -> false
                    bb >= 200 && rr <= 60 -> true
                    else -> null
                }
                vdSwapDecided = decide
                if (decide != null) sp.edit().putBoolean("swap", decide).commit()
                ErrorLog.log("VD", "字节序自检完成：画红读回 R=$rr B=$bb → swap=$decide" + if (decide != null) "（已持久化）" else "（判定模糊，保持默认）")
            } catch (t: Throwable) {
                ErrorLog.err("VD", "字节序自检异常", t)
            } finally {
                vdCalibRunning = false
            }
        }.start()
    }

    private val vdBufLock = Any()
    private var vdRowCopyBuf: ByteArray? = null
    private var vdAssembleBuf: java.nio.ByteBuffer? = null
    private var vdFrameCount = 0L
    private var vdFpsLast = 0L

    private fun imageToBitmap(image: Image, reuse: Bitmap? = null): Bitmap? = try {
        val plane = image.planes[0]
        if (!vdStrideLogged) {
            vdStrideLogged = true
            android.util.Log.i("GlassPanel", "帧格式: format=" + image.format
                + " pixelStride=" + plane.pixelStride + " rowStride=" + plane.rowStride
                + " w*4=" + image.width * 4)
        }
        val buf = plane.buffer
        buf.rewind()
        val w = image.width
        val h = image.height
        val rowBytes = w * 4
        val out = if (reuse != null && !reuse.isRecycled && reuse.width == w && reuse.height == h) reuse
            else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setHasAlpha(false)  // v28.12：VD 采集帧 alpha 通道为 0，按不透明处理（否则绘制全透明="没模糊"真凶）
        if (plane.rowStride == rowBytes) {
            out.copyPixelsFromBuffer(buf)
        } else {
            // 行级 memcpy（快路径）：每行整块拷贝再拼装，替代逐 int 循环（30-60ms → ~6ms）
            synchronized(vdBufLock) {
                var row = vdRowCopyBuf
                if (row == null || row.size != rowBytes) { row = ByteArray(rowBytes); vdRowCopyBuf = row }
                var asm = vdAssembleBuf
                if (asm == null || asm.capacity() != rowBytes * h) { asm = java.nio.ByteBuffer.allocateDirect(rowBytes * h); vdAssembleBuf = asm }
                asm.clear()
                for (y in 0 until h) {
                    buf.position(y * plane.rowStride)
                    buf.get(row, 0, rowBytes)
                    asm.put(row)
                }
                asm.flip()
                out.copyPixelsFromBuffer(asm)
            }
        }
        // 镜像帧率诊断（5s 一次）
        vdFrameCount++
        val now = android.os.SystemClock.elapsedRealtime()
        if (vdFpsLast == 0L) vdFpsLast = now
        else if (now - vdFpsLast >= 5000) {
            ErrorLog.log("VD", "镜像帧率：" + (vdFrameCount * 1000 / (now - vdFpsLast)) + "fps（5s " + vdFrameCount + " 帧）")
            vdFrameCount = 0
            vdFpsLast = now
        }
        out
    } catch (t: Throwable) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - i2bErrLast > 5000) {
            i2bErrLast = now
            ErrorLog.err("VD", "帧转换失败（5s 内仅记一次）", t)
        }
        null
    } finally {
        try {
            image.close()
        } catch (_: Throwable) {
        }
    }

    /** 实时帧：裁全面板 -> 帽区条带渐变模糊（亚克力帽）+ 主体轻平滑底图（液态玻璃折射源） */
    private fun applyLiveBackdrop(raw: Bitmap) {
        if (vdActive) return  // VD 模式：GlassPanelView GPU 着色器模糊，实时帧直达，无需软件底图
        // v0.2.8o 用户定案：实时模糊开启时胶囊态（ARMED）也吃实时帧——此前只在 ENGAGED
        // 生效（"武装期用静态底图"旧策略），截屏兜底移除后胶囊将永远无底图（显性失败黑底）。
        // 实时帧同时喂胶囊（screenGlass）与面板（glassBackdrop）。
        if (state != STATE_ARMED && state != STATE_ENGAGED) return
        try {
            // v0.2.8o 消除"玻璃套玻璃"递归：采集帧包含自家展开面板（半屏矩形），
            // 该区域用边界外内容做镜像延展填充（用户可见内容不受影响，只改烘焙源）
            maskOutOwnGlass(raw)
            // 半屏高度换算到底图分辨率：只做一次缩放（旧实现先钳制再二次缩放，
            // 面板底图只有 2/3 高度 → 纵向拉伸成色块）
            val panelH = (halfHeightPx * raw.height / screenHPx).coerceIn(8, raw.height)
            val panel = if (prefs.inverted) {
                Bitmap.createBitmap(raw, 0, (raw.height - panelH).coerceAtLeast(0), raw.width, panelH)
            } else {
                Bitmap.createBitmap(raw, 0, 0, raw.width, panelH)
            }
            val (blurBmp, rawBmp) = buildGlassBackdrop(panel)
            val screenBmp = raw.copy(Bitmap.Config.ARGB_8888, false)
            if (!liveLogged) {
                liveLogged = true
                ErrorLog.log("Guard", "实时玻璃底图首帧：blur=" + blurBmp.width + "x" + blurBmp.height +
                    " raw=" + rawBmp.width + "x" + rawBmp.height + " screen=" + screenBmp.width + "x" + screenBmp.height)
            }
            main.post {
                islandView?.setGlassBackdrop(blurBmp, rawBmp)
                pillView?.setScreenGlass(
                    screenBmp, lpPill?.x ?: 0, lpPill?.y ?: 0,
                    resources.displayMetrics.widthPixels, screenHPx
                )
            }
            panel.recycle()
            raw.recycle()
        } catch (t: Throwable) {
            ErrorLog.err("Guard", "实时模糊帧处理失败", t)
        }
    }

    /**
     * 液态玻璃底图烘焙（滑块"模糊程度"0~1 驱动强度与染色浓度）：
     *   blur = 不透明底图：重模糊(0.13~0.45)顶部主导 -> 中 -> 轻 -> 原画面，垂直 DST_IN 软过渡，
     *          染色(亚克力浓度 0.16~0.40)烘焙顶部 45% 高度渐隐；
     *   raw  = 轻平滑原画面（边缘折射源）。
     * 垂直透明渐变不烘进位图——shader 里按 uEdgeSideY/uPanelH 连续计算，保证整块玻璃无接缝。
     */
    private fun lerpF(a: Float, b: Float, t: Float) = a + (b - a) * t
    private var vdGlassLastSoftMs = 0L
    private var vdFrameHb = 0

    /** v28.4：玻璃模糊底图烘焙（1/2 分辨率；GlassCore 渐变高斯，radiusAt 与模拟器同源） */
    // v28.16：CPU 烘焙已退役（GPU 链式效果接管）
    private var bakeDialogShown = false

    /** VD 玻璃喂帧专用后台线程（硬件位图→软件位图回读；v26 已验证方案） */
    private fun ensureVdGlassHandler(): android.os.Handler {
        val cur = vdGlassHandler
        if (cur != null) return cur
        synchronized(this) {
            val again = vdGlassHandler
            if (again != null) return again
            val th = android.os.HandlerThread("ctg_vd_glass").also { it.start() }
            val h = android.os.Handler(th.looper)
            vdGlassThread = th
            vdGlassHandler = h
            return h
        }
    }

    /**
     * v28 渐变高斯玻璃底图（悬浮窗 Shizuku+实时模糊分支专用；其余路径保持原样式）。
     * 复用 GlassCore 同款算法（与虚拟屏 GlassPanelView/本地模拟器同源）：
     * 逐行半径剖面 radiusAt(k)=R*(1-smoothstep(0.24,0.72,k))，工作分辨率半径=R_dp*density/blurScale。
     * 仅烘焙模糊剖面+染色（保持原半透明/渐变透明观感，透明剖面仍由 DynamicIslandView 着色器 presence 控制）。
     * 失败（如硬件位图）回退旧管线。
     */
    private fun buildGraduatedGlassV28(panel: Bitmap): Pair<Bitmap, Bitmap> {
        return try {
            val targetW = (resources.displayMetrics.widthPixels / blurScale).coerceAtLeast(32)
            val work = if (panel.width > targetW * 1.5f) {
                val nh = (panel.height * targetW.toFloat() / panel.width).toInt().coerceAtLeast(8)
                Bitmap.createScaledBitmap(panel, targetW, nh, true)
            } else {
                panel.copy(panel.config ?: Bitmap.Config.ARGB_8888, false)
            }
            val w = work.width
            val h = work.height
            val px = IntArray(w * h)
            work.getPixels(px, 0, w, 0, 0, w, h)
            val density = resources.displayMetrics.density
            val rMaxWork = GlassCore.R_MAX_REF * (targetW / 1080f)
            GlassCore.progressiveGaussian(px, w, h, rMaxWork, GlassCore.BLUR_HOLD, GlassCore.BLUR_END)
            // 染色烘焙（保持原样式）：顶部 → 45% 渐无
            val amount = prefs.blurAmount.coerceIn(0f, 1f)
            val tintMax = (255 * lerpF(0.16f, 0.34f, amount)).toInt()
            val tintEnd = (h * 0.45f).coerceAtLeast(1f)
            for (y in 0 until h) {
                val ta = (tintMax * (1f - (y.toFloat() / tintEnd).coerceIn(0f, 1f))).toInt()
                if (ta <= 0) continue
                val row = y * w
                for (x in 0 until w) {
                    val p = px[row + x]
                    val r = (((p shr 16) and 255) * (255 - ta) + 24 * ta) / 255
                    val gg = (((p shr 8) and 255) * (255 - ta) + 24 * ta) / 255
                    val b = ((p and 255) * (255 - ta) + 28 * ta) / 255
                    px[row + x] = -0x1000000 or (r shl 16) or (gg shl 8) or b
                }
            }
            work.setPixels(px, 0, w, 0, 0, w, h)
            // raw：轻平滑折射源（同旧管线）
            val rawBmp = if (panel.width > targetW * 1.5f) {
                val nh = (panel.height * targetW.toFloat() / panel.width).toInt().coerceAtLeast(8)
                Bitmap.createScaledBitmap(panel, targetW, nh, true)
            } else {
                panel.copy(panel.config ?: Bitmap.Config.ARGB_8888, false)
            }
            Pair(work, rawBmp)
        } catch (t: Throwable) {
            ErrorLog.err("Guard", "v28 渐变玻璃合成失败→回退旧管线", t)
            buildGlassBackdrop(panel)
        }
    }

    /** v0.2.8o 普通模式玻璃底图烘焙：算法与虚拟屏完全同源（GlassCore 渐进高斯，
     *  radiusAt 剖面一致——"效果也复用"定案）。blurRadiusDp=0 → 纯衍射：1:1 全分辨率
     *  拷贝、不降采样、不模糊（与虚拟屏 sharp 模式同语义）；色散折射由着色器承担。 */
    private fun buildGlassBackdrop(panel: Bitmap): Pair<Bitmap, Bitmap> {
        val rRef = prefs.blurRadiusDp.coerceIn(0f, 64f)
        val sharpMode = rRef <= 0.5f
        val targetW = (resources.displayMetrics.widthPixels / blurScale).coerceAtLeast(32)
        val work = if (!sharpMode && panel.width > targetW * 1.5f) {
            val nh = (panel.height * targetW.toFloat() / panel.width).toInt().coerceAtLeast(8)
            Bitmap.createScaledBitmap(panel, targetW, nh, true)
        } else {
            panel.copy(panel.config ?: Bitmap.Config.ARGB_8888, false)
        }
        val w = work.width
        val h = work.height
        if (!sharpMode) {
            val px = IntArray(w * h)
            work.getPixels(px, 0, w, 0, 0, w, h)
            // 与虚拟屏 bakeGlassBlur 同款映射：blurRadiusDp 即 1080 参考系最大半径
            val rMaxWork = rRef * (w / 1080f)
            GlassCore.progressiveGaussian(px, w, h, rMaxWork,
                GlassCore.BLUR_HOLD, GlassCore.BLUR_END)
            work.setPixels(px, 0, w, 0, 0, w, h)
        }
        // raw：折射源 = 原样拷贝（与虚拟屏 uRaw 语义一致，sharp 帧直供）
        val rawBmp = panel.copy(panel.config ?: Bitmap.Config.ARGB_8888, false)
        return Pair(work, rawBmp)
    }


    /** 传感器恢复（手掌移开）检查：上滑退出改造后不再自动解除，仅记录日志 */
    private val sensorReleaseCheck = Runnable {
        if (state == STATE_ENGAGED) {
            ErrorLog.log("Guard", "覆盖恢复：等待边缘横条上滑退出（不自动解除）")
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
        ErrorLog.attachCrashHook()
        prefs.serviceWasRunning = true   // v0.2.3.10：取证标志（优雅退出清除；被杀残留=异常死亡信号）
        ErrorLog.log("Guard", "服务创建（进程就绪，等待模式解析/前台回调）")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ErrorLog.log("Guard", "onStartCommand action=" + (intent?.action ?: "default"))
        // v0.2.4.2：startForegroundService 契约——每个 onStartCommand 必须立即 startForeground。
        // Android 12+：每次 startForegroundService() 后 10s 内未调 startForeground() 即抛
        // ForegroundServiceDidNotStartInTimeException 崩溃——VD 偶现闪退（"存在一定时间把相机
        // 还回来"≈整10秒）的最终根因：ACTION_VD_LAUNCH/REFRESH 分支从不调 startForeground。
        try {
            startForeground(
                NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } catch (t: Throwable) {
            ErrorLog.err("Guard", "startForeground 失败（服务即将被系统回收）", t)
        }
        when (intent?.action) {
            ACTION_STOP -> {
                // v0.2.8o 用户定案：停止守护=无条件全面清扫（无论状态是否正常）——
                // 兜底保险：孤儿编码器/残留镜像会话曾偶现全局卡顿且难复现，
                // 停止即清扫，保证 shell 侧不残留任何我们的进程资源
                try {
                    if (state != STATE_IDLE) disarmAll() else detachWindows()
                } catch (_: Throwable) {}
                forceCleanupShellSide()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PROJECTION -> {
                // 实验室"实时模糊背景"：投屏授权回调窗口内，先升级前台类型（Android 14+ 强制），
                // 再创建 MediaProjection + 低分辨率 VirtualDisplay（ImageReader RGBA）
                startForeground(
                    NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                val data = intent.getParcelableExtra<android.content.Intent>(EXTRA_RESULT_DATA)
                if (code != Int.MIN_VALUE && data != null) {
                    try {
                        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        val mp = mpm.getMediaProjection(code, data)
                        if (mp == null) {
                            ErrorLog.log("Guard", "实时模糊：getMediaProjection 返回 null（授权数据无效或重复授权）")
                        } else {
                            startProjection(mp)
                            ErrorLog.log("Guard", "实时模糊：投屏采集已建立")
                        }
                    } catch (t: Throwable) {
                        ErrorLog.err("Guard", "实时模糊：投屏建立失败", t)
                    }
                }
                if (state == STATE_ARMED || state == STATE_ENGAGED) ensureStarted()
            }
            ACTION_PROJECTION_STOP -> {
                // v0.2.8o 苏库走 shell 录屏管线，旧投影语义仅无通道模式保留
                stopShellLiveCapture()
                if (ShellRunner.channel == ShellRunner.Channel.SHIZUKU ||
                    ShellRunner.channel == ShellRunner.Channel.ROOT) {
                    ErrorLog.log("Guard", "苏库通道：投影停止请求即停止 shell 录屏管线")
                } else {
                    releaseProjection()
                }
            }
            ACTION_SHELL_LIVE -> {
                // v0.2.8o 苏库录屏管线开关（实验室实时模糊 toggle）
                val enable = intent?.getBooleanExtra("enable", true) ?: true
                if (enable) startShellLiveCapture() else stopShellLiveCapture()
            }
            ACTION_VD_LAUNCH -> {
                // v0.2.8h 防抖：黑屏期用户连点会堆叠多轮 teardown+setup+直启（"系统跳转三四道、
                // 相机与虚拟屏反复拉扯"）。2.5s 内的重复请求直接忽略。
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (nowMs - lastVdLaunchMs < 2500) {
                    ErrorLog.log("VD", "防抖：忽略 2.5s 内重复的虚拟屏启动请求")
                    return START_STICKY
                }
                lastVdLaunchMs = nowMs
                // v0.2.8c 会话代际：新会话建立即递增，作废旧会话的一切在途监测/回调
                vdSessionGen++
                vdStallHealCount = 0   // 手动启动重置自愈预算（重建式自愈不重置，防无限循环）
                if (state != STATE_IDLE) disarmAll()
                releaseProjection()
                vdLaunching = true
                Thread { startVdSessionInternal() }.start()
            }
            ACTION_VD_REFRESH -> {
                // v0.2.3.6：虚拟屏独立业务——武装不再自动建屏（移除旧语义）；开关关=关闭进行中的 VD 会话
                val on = vdEnabled()
                ErrorLog.log("Guard", "虚拟屏开关刷新：目标=" + (if (on) "开" else "关") + " 当前=" + vdActive)
                if (!on && vdActive) {
                    releaseProjection()
                    Thread { teardownVirtualDisplay() }.start()
                }
            }
            ACTION_EXIT -> {
                // 通知"停止"按钮：完全退出 APP
                // 先置退出标志（拦截在途回调重发通知），再安全关闭守护，
                // 最后显式 cancel 通知并结束进程（所有 Activity 一并关闭）。
                // 修复：停止瞬间其它线程的回调可能再次 notify()，进程退出后
                // 该通知成为孤儿常驻——exiting 标志 + 退出前 cancel 双保险。
                exiting = true
                releaseProjection()
                stopForegroundCompat()
                ErrorLog.log("Guard", "收到完全退出指令")
                main.postDelayed({
                    try {
                        notifManager.cancel(NOTIF_ID)
                    } catch (_: Throwable) {
                    }
                    try {
                        stopSelf()
                    } catch (_: Throwable) {
                    }
                    Runtime.getRuntime().exit(0)
                }, 350)
                return START_NOT_STICKY
            }
            else -> {
                startForeground(
                    NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
                // v0.2.3.10：START_STICKY 系统重启（intent=null）且主开关未启用时仅待命——
                // 此前会 ensureStarted → 相机任务回弹主屏（白名单）→ 自动 arm() → 守护"诡异复活"
                if (intent == null && !prefs.guardEnabled) {
                    // v0.2.8o 粘性重启闸门：无任何进行中业务（守护关+无VD）→ 彻底退出，
                    // 杜绝"VD 退出空闲 stopSelf → 粘性复活 → 再退出"的循环churn（用户报的误启动）
                    if (!vdActive && vdDisplayId <= 0 && !vdLaunching && state == STATE_IDLE) {
                        ErrorLog.log("Guard", "粘性重启但无任何业务 → 彻底退出（START_NOT_STICKY）")
                        stopForegroundCompat()
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    ErrorLog.log("Guard", "系统重启服务但守护主开关未启用——仅待命")
                } else {
                    ensureStarted()
                }
            }
        }
        return START_STICKY
    }

    private fun ensureStarted() {
        // 注意：本函数初始化 ForegroundManager（前台检测引擎）与 Shizuku 预绑定，
        // 与投屏开关无关——早退会导致前台检测全死（"无可用模式"回归，已修复）。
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
            // VD 模式：宿主 Activity（本应用）前台是预期状态，不退出
            val inList = fresh != null && (fresh in prefs.whitelist || (vdActive && fresh == packageName))
            if (!inList && state != STATE_IDLE) {
                ErrorLog.log("Guard", "迟滞复核：前台=${fresh ?: "null"} 不在名单，退出防护")
                disarmAll()
            } else if (inList && state == STATE_IDLE) {
                // 复核发现其实还在相机里：重新武装（自愈）
                // v0.2.8o 业务隔离：VD 会话中禁用此自愈（vdActive && fresh==packageName 在
                // VD 期间恒真 → 旧实现会在 VD 里把悬浮窗武装起来——"虚拟屏启动导致悬浮窗
                // 守护跟随启动"的真正入口，handleForeground 的门控只挡了正面）
                if (vdActive || vdLaunching) {
                    ErrorLog.log("Guard", "VD 会话中：自愈武装跳过（业务隔离）")
                } else {
                    GuardBus.foregroundPkg = fresh
                    ErrorLog.log("Guard", "迟滞复核：真实前台=$fresh 在名单，重新武装")
                    arm()
                }
            } else {
                GuardBus.foregroundPkg = fresh
                ErrorLog.log("Guard", "迟滞复核：真实前台=$fresh 在名单，保持防护")
                updateNotification()
            }
        }
    }

    private fun handleForeground(pkg: String?) {
        GuardBus.foregroundPkg = pkg
        val inList = pkg != null && (pkg in prefs.whitelist || (vdActive && pkg == packageName))
        main.removeCallbacks(disarmCheck)
        when {
            inList && state == STATE_IDLE -> {
                if (vdActive || vdLaunching) {
                    // VD 模式：前台检测禁用（VD 仅按钮直启触发；正常开 App 不建屏、不弹宿主）
                    ErrorLog.log("Guard", "VD 会话中：忽略前台 $pkg（实时检测禁用；非会话则悬浮窗直开相机正常武装）")
                } else {
                    ErrorLog.log("Guard", "前台在名单($pkg) => 武装")
                    arm()
                }
            }
            inList && state != STATE_IDLE -> {
                // v0.2.8o 窗口丢失自愈：state 停留在 ARMED/ENGAGED 但胶囊与面板窗口均已
                // 不存在（任何历史路径"拆窗未复位状态"都会走到这里）→ 旧实现"保持常驻"
                // 永不重挂 → 悬浮窗永远不出现。现在检测到窗口全无即重新武装。
                if (pillView == null && islandView == null && !vdActive && !vdLaunching) {
                    ErrorLog.err("Guard", "状态=$state 但悬浮窗窗口全无 → 窗口丢失自愈（重新武装）")
                    detachWindows()
                    state = STATE_IDLE
                    GuardBus.guardState = GuardBus.STATE_IDLE
                    arm()
                }
                // 已武装且窗口在：保持常驻，不重复添加窗口（防闪烁）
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
        val gen = ++armGen  // v0.2.8o 武装代际（截图完成回调校验用）

        val screenH = try {
            manager.currentWindowMetrics.bounds.height()
        } catch (t: Throwable) {
            resources.displayMetrics.heightPixels
        }
        screenHPx = screenH
        halfHeightPx = screenH / 2
        // v0.2.0 策略门控：实验室实时模糊关闭时释放残留投影，静态截图路径不被跳过
        if (!prefs.realtimeBlur && projection != null) {
            try { releaseProjection() } catch (_: Throwable) {}
        }
        val topY = if (prefs.inverted) screenH - halfHeightPx else 0
        ErrorLog.log("Guard", "武装: half=$halfHeightPx topY=$topY inverted=${prefs.inverted}")

        // v0.2.8o 用户定案（本轮）：默认动态模糊，武装期自动启动 shell 实时录屏管线，
        // 静态截图只作首帧/兜底。历史风险记录：screenrecord 镜像会话 + 开发者选项的
        // GPU 合成调试项曾致全局掉帧（用户当时已关闭调试项 + 我们暂缓管线双重缓解）；
        // 现按用户要求恢复自动启动，若再遇卡顿可关实验室"实时模糊背景"开关退回静态。
        ErrorLog.log("Guard", "实时模糊开关=" + prefs.realtimeBlur +
            " 通道=" + ShellRunner.channel + " 投影=" + (projection != null))
        if (prefs.realtimeBlur &&
            (ShellRunner.channel == ShellRunner.Channel.SHIZUKU ||
                ShellRunner.channel == ShellRunner.Channel.ROOT)) {
            startShellLiveCapture()
        } else if (prefs.realtimeBlur) {
            // v0.2.8o 用户定案：MediaProjection 授权流绝不出现在高权限通道。此时通道必为
            // NONE（枚举仅三种）——先 binder 级探测（不依赖服务/模式解析状态），Shizuku/Root
            // 命中则直接零授权管线；确认无任何高权限通道才允许授权流兜底（真正无通道场景）。
            Thread {
                val hasShizuku = try { ShellRunner.probeShizuku() } catch (_: Throwable) { false }
                val hasRoot = !hasShizuku && try { ShellRunner.probeRoot() } catch (_: Throwable) { false }
                main.post {
                    if (!prefs.realtimeBlur) return@post
                    if (hasShizuku || hasRoot) {
                        ShellRunner.channel = if (hasShizuku) ShellRunner.Channel.SHIZUKU
                        else ShellRunner.Channel.ROOT
                        ErrorLog.log("Guard", "通道探测命中（Shizuku=$hasShizuku Root=$hasRoot）→ 零授权管线（授权流跳过）")
                        if (state == STATE_ARMED || state == STATE_ENGAGED) startShellLiveCapture()
                    } else if (projection == null && !projectionRequested) {
                        ErrorLog.log("Guard", "无任何高权限通道 → 授权流兜底（真实无通道场景）")
                        projectionRequested = true
                        try {
                            startActivity(
                                Intent(this, ProjectionBridgeActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                            )
                        } catch (t: Throwable) {
                            ErrorLog.err("Guard", "拉起投影授权桥失败", t)
                        }
                    }
                }
            }.start()
        }

        // 待命态绝不添加覆盖半屏的窗口：只有一个小胶囊提示（不可触摸）。
        // 结构性保证透传：触摸原生直达相机，OEM 对 NOT_TOUCHABLE 的兼容差异不再可能影响透传。
        // v0.2.8o 决定性修复：胶囊挂载移入"截图完成回调"——挂载时底图已就绪且胶囊
        // 从未存在过（截图天然干净），此前"先挂后截→隐藏舞蹈→恢复成空操作"的
        // 闭包捕获陷阱（恢复读到被重置的空列表）导致胶囊永久 INVISIBLE（rootVis=4）。
        captureBackdrop {
            if (gen != armGen || exiting) {
                ErrorLog.log("Guard", "武装回调失效（代际变化/服务退出）——放弃挂载胶囊")
                return@captureBackdrop
            }
            showPill()
            if (pillView == null) {  // 胶囊添加失败则不武装
                ErrorLog.err("Guard", "胶囊挂载失败，武装中止", null)
                return@captureBackdrop
            }

            state = STATE_ARMED
            GuardBus.guardState = GuardBus.STATE_ARMED
            GuardBus.notifyUi()
            ErrorLog.log("Guard", "武装完成（悬浮窗模式）")

            // 传感器辅助判定（距离/光线），需持续覆盖才触发
            if (prefs.sensorAssist) {
                sensorMonitor?.stop()
                sensorMonitor = PalmSensorMonitor(this, prefs.sensorSensitivity) { covered ->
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
    }

    /**
     * 流体云胶囊窗（230x56dp，可触摸）：待命态唯一可见窗口。
     * 可触摸是为接收"从流体云下滑"手势（主动启动防误触）；胶囊 footprint 很小，
     * 且 FLAG_NOT_TOUCH_MODAL 保证胶囊区域外的触摸全部透传相机。
     */
    private fun showPill() {
        val manager = wm ?: return
        if (pillView != null) return
        val pillW = (230 * density).toInt()
        val pillH = (56 * density).toInt()
        val lpP = overlayLp(pillW, pillH, touchable = true)
        lpP.x = ((resources.displayMetrics.widthPixels - pillW) / 2).coerceAtLeast(0)
        lpP.y = if (prefs.inverted) screenHPx - pillH else (10 * density).toInt()
        val iv = DynamicIslandView(this)
        iv.setBlurAmount(prefs.blurAmount)
        iv.setBottomAnchored(prefs.inverted)
        iv.setBodyAlphaScale(0.55f)          // 胶囊半透明 => 磨砂玻璃质感
        iv.setRoundOutline((28 * density).toInt())
        lpPill = lpP
        if (!attachWindow(iv, lpP)) {
            ErrorLog.err("Guard", "悬浮胶囊挂载失败（overlay 权限/窗口管理器拒绝？）", null)
            lpPill = null
            return
        }
        iv.setOnTouchListener(pillTouchListener)
        iv.showFluid()
        iv.onShownAsPill()
        // v0.2.8o 防误触解除后重挂胶囊：喂缓存底图（实时帧会在百毫秒级接续刷新，
        // 缓存消除空窗期的黑胶囊——用户实测"第二次收回再展开胶囊是黑色的"）
        pillScreenCache?.let {
            iv.setScreenGlass(it, lpP.x, lpP.y,
                resources.displayMetrics.widthPixels, screenHPx)
        }
        pillView = iv
        // v0.2.8o 取证：窗口参数全量记录（定位"挂载成功但屏幕上没有"）
        ErrorLog.log("Guard", "悬浮胶囊已挂载（${pillW}x$pillH @x=${lpP.x},y=${lpP.y} " +
            "flags=${lpP.flags} type=${lpP.type} fmt=${lpP.format} alpha=${lpP.alpha}）")
    }

    // ---------------- 流体云下拉手势（主动启动防误触，动画跟手） ----------------

    private var pillPullStartY = 0f
    private var pillPulling = false
    private var pullProgress = 0f
    private var pullPanel: com.cameratouchguard.app.guard.PullTarget? = null
    private var pullLp: WindowManager.LayoutParams? = null
    private var animIsland: DynamicIslandView? = null

    /** 本次手势是否见过 DOWN（防止解除瞬间陈旧 MOVE 用旧 pillPullStartY 触发误下拉） */
    private var pillTouchDownSeen = false
    /** 解除后的触摸路由冷却（ms）：期间 ARMED 分支不路由胶囊手势 */
    private var pillRouteBlockUntil = 0L
    fun isPillRouteBlocked(): Boolean = android.os.SystemClock.elapsedRealtime() < pillRouteBlockUntil

    private val pillTouchListener = View.OnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pillTouchDownSeen = true
                pillPullStartY = e.rawY
                pillPulling = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pillTouchDownSeen) return@OnTouchListener true
                val drag = (e.rawY - pillPullStartY) * if (prefs.inverted) -1f else 1f
                if (!pillPulling && drag > 18f * density && state == STATE_ARMED) beginPull()
                if (pillPulling) updatePull(drag)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pillTouchDownSeen = false
                if (pillPulling) finishPull()
                true
            }
            else -> true
        }
    }

    /** 开始下拉：创建面板窗（进度0），胶囊缩小渐出 */
    private fun beginPull() {
        pillPulling = true
        pullProgress = 0f
        if (vdActive && VDGuardActivity.instance != null) {
            val act = VDGuardActivity.instance
            pullPanel = act?.vdGlass
            main.post {
                act?.showHostPullPanel(halfHeightPx, prefs.inverted)
                act?.hidePillDirect()
            }
            ErrorLog.log("Guard", "流体云下拉手势开始（VD 宿主面板）")
            return
        }
        val manager = wm ?: return
        val topY = if (prefs.inverted) screenHPx - halfHeightPx else 0
        // 局部变量承载 lp（类级可变字段不做智能转换，直接传参会是可空类型）
        val lp = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = false, opaque = true)
            .also { it.y = topY }
        pullLp = lp
        val iv = DynamicIslandView(this)
        iv.setBlurAmount(prefs.blurAmount)
        iv.setBottomAnchored(prefs.inverted)
        pullPanel = iv
        // v0.2.8o 决定性修复（用户截图对比定案）：面板窗口补上框架级背景兜底——
        // 胶囊黑底始终可见的真正保证是 setRoundOutline 的 GradientDrawable 背景
        // （系统渲染，不依赖任何自定义绘制分支）；面板窗口此前从未设置 → body 衬底
        // 一旦失效即全透明透出取景器（用户实测的半透明深色覆盖）。
        iv.setRoundOutline((34 * density).toInt(), withBackground = false)
        // v0.2.8o 跟手即玻璃：喂武装采集的缓存底图——下拉全程有玻璃效果，engage 接管无缝
        pillScreenCache?.let {
            iv.setScreenGlass(it, lpPill?.x ?: 0, lpPill?.y ?: 0,
                resources.displayMetrics.widthPixels, screenHPx)
        }
        panelBlurCache?.let { b -> panelRawCache?.let { r -> iv.setGlassBackdrop(b, r) } }
        if (!attachWindow(iv, lp)) {
            pullPanel = null
            pullLp = null
            pillPulling = false
            return
        }
        // v0.2.8o 窗口格式取证（用户多轮透明问题）：确认面板窗口 surface 格式与 opaque 参数
        ErrorLog.log("Guard", "面板窗口已挂载（" + resources.displayMetrics.widthPixels + "x" +
            halfHeightPx + " fmt=" + lp.format + " opaque=true " +
            (if (lp.format == android.graphics.PixelFormat.OPAQUE) "OPAQUE生效" else "非OPAQUE!") + "）")
        pillView?.hideFluid()
        ErrorLog.log("Guard", "流体云下拉手势开始")
    }

    /** 拖动跟手：面板进度直接映射拖动距离（无插值） */
    private fun updatePull(drag: Float) {
        pullProgress = ((drag - 18f * density) / (halfHeightPx * 0.6f)).coerceIn(0f, 0.9f)
        pullPanel?.setPullProgress(pullProgress)
    }

    /** 松手：拉出超过 35% => 正式进入防误触；否则收起动画并恢复胶囊 */
    private fun finishPull() {
        pillPulling = false
        val panel = pullPanel
        pullPanel = null
        if (panel == null) return
        if (pullProgress >= 0.35f) {
            engage("流体云下拉手势", panel)
        } else {
            panel.collapse {
                if (vdActive) {
                    main.post {
                        val act = VDGuardActivity.instance
                        if (state == STATE_ARMED) act?.collapseHostPanel((230 * density).toInt(), (56 * density).toInt())
                        else act?.hideHostUi()
                    }
                } else {
                    detachWindow(panel as? View)
                    if (state == STATE_ARMED) pillView?.showFluid()
                }
            }
        }
        pullLp = null
    }

    private fun removePill() {
        detachWindow(pillView)
        pillView = null
        lpPill = null
    }

    /** 传感器判定入口：持续覆盖才触发（延迟随灵敏度 800~2400ms）；移开=>延迟退出 */
    private var sensorCoveredNow = false

    /** 传感器触发延迟随"传感器灵敏度"缩放：灵敏度高 => 更快触发 */
    private fun sensorEngageDelayMs(): Long {
        val t = prefs.sensorSensitivity.coerceIn(0f, 1f)
        return (2200 - 1200 * t).toLong()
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

    /** 传感器灵敏度滑块实时应用（无需重排窗口） */
    fun reconfigureSensor() {
        main.post {
            if (prefs.sensorAssist && state == STATE_ARMED) {
                sensorMonitor?.stop()
                sensorMonitor = PalmSensorMonitor(this, prefs.sensorSensitivity) { covered ->
                    main.post { handleSensorCovered(covered) }
                }.also { it.start() }
                ErrorLog.log("Sensor", "传感器灵敏度已应用: ${prefs.sensorSensitivity}")
            }
        }
    }

    /** 反转开关变化后立即重排窗口（仅实例内部使用） */
    private fun applyInvertNow() {
        main.post {
            val pkg = GuardBus.foregroundPkg
            if (state != STATE_IDLE && pkg != null && (pkg in prefs.whitelist || pkg == packageName)) {
                ErrorLog.log("Guard", "应用反转设置: 重排窗口")
                detachWindows()
                arm()
            }
        }
    }

    /**
     * v0.2.3.7：VD 会话武装——虚拟屏是独立业务，但胶囊下拉展开/面板交互/手掌与按压检测
     * 依赖守护状态机（STATE_ARMED/ENGAGED）与 sensorMonitor、驱动级原始触摸流。
     * 与悬浮窗武装的区别：全部走宿主内实例（vdGlass/showHostPill），不挂浮动窗、
     * 不采集主屏底图、不投影（VD 帧直达 GlassPanelView）——VD 期间仍只有一条采集流。
     */
    private fun armVd() {
        // v0.2.3.9：屏幕尺寸必须在此解析——halfHeightPx 此前仅检测管线就绪时赋值，
        // VD 独立会话（不跑检测）拿到 0 → 宿主拉面板高度 0 → 胶囊只横向扩展不展成半屏面板
        try {
            screenHPx = wm?.currentWindowMetrics?.bounds?.height()
                ?: resources.displayMetrics.heightPixels
        } catch (t: Throwable) {
            screenHPx = resources.displayMetrics.heightPixels
        }
        halfHeightPx = screenHPx / 2
        ErrorLog.log("Guard", "VD 武装：screenH=$screenHPx half=$halfHeightPx inverted=${prefs.inverted}")

        val act0 = VDGuardActivity.instance
        if (act0 == null) {
            ErrorLog.warn("Guard", "VD 武装失败：宿主不在")
            return
        }
        act0.vdGlass.setOnTouchListener(pillTouchListener)
        act0.showHostPill((230 * density).toInt(), (56 * density).toInt())
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        GuardBus.notifyUi()
        updateNotification()
        ErrorLog.log("Guard", "武装完成（虚拟屏会话）")

        // 手掌/距离覆盖检测（与悬浮窗同款语义：覆盖持续→ENGAGED）
        if (prefs.sensorAssist) {
            sensorMonitor?.stop()
            sensorMonitor = PalmSensorMonitor(this, prefs.sensorSensitivity) { covered ->
                main.post { handleSensorCovered(covered) }
            }.also { it.start() }
        } else {
            sensorMonitor?.stop()
            sensorMonitor = null
        }

        // 手指按压检测：驱动级原始触摸流（灵敏度阈值 + 心跳，与悬浮窗同款）
        rawJudge.configure(prefs.sensitivity)
        rawFrames = 0
        rawContacts = 0
        rawLastFrameAt = 0
        startRawStream()
        main.removeCallbacks(rawHeartbeat)
        main.postDelayed(rawHeartbeat, 3000)
    }

    private fun disarmAll() {
        // v0.2.8o 失效在途武装回调（截图途中解除 → 旧回调不得挂载胶囊）
        armGen++
        if (vdActive || vdDisplayId > 0) {
            Thread { teardownVirtualDisplay() }.start()
        } else if (VDGuardActivity.instance != null) {
            main.post { closeVdGuard() }
        }
        // v0.2.8o 苏库录屏管线随武装解除停止（VD 模式有独立管线，互不占用）
        stopShellLiveCapture()
        detachWindows()
        state = STATE_IDLE
        streamActive = false
        GuardBus.guardState = GuardBus.STATE_IDLE
        GuardBus.notifyUi()
    }

    /** v0.2.8o 用户定案：停止守护时的无条件 shell 侧清扫——无论状态是否正常执行。
     *  背景：孤儿 screenrecord 编码器/残留镜像会话曾偶现全局卡顿（难复现），停止即清扫。
     *  清理对象：
     *  - 实时管线/触摸流/投影/虚拟屏（各自有幂等停止函数）
     *  - 孤儿 screenrecord：pkill 特征=我们独有的参数序 "screenrecord --output-format=h264"，
     *    系统录屏不经 CLI screenrecord，不会误伤
     *  - 孤儿 getevent：pkill 特征=带 /dev/input/event 路径的 getevent（ShellService 正常
     *    停止流程已先行执行，此处只兜底异常残留） */
    private fun forceCleanupShellSide() {
        try { stopShellLiveCapture() } catch (_: Throwable) {}
        try { ShellRunner.remoteService()?.stopScreenStream() } catch (_: Throwable) {}
        try { stopRawStream() } catch (_: Throwable) {}
        try { releaseProjection() } catch (_: Throwable) {}
        try {
            if (vdActive || vdLaunching || vdDisplayId > 0) {
                Thread { teardownVirtualDisplay() }.start()
            }
        } catch (_: Throwable) {}
        Thread {
            try {
                val out = ShellRunner.exec(
                    "pkill -f 'screenrecord --output-format=h26[4]' 2>/dev/null; " +
                        "pkill -f 'getevent.*dev/input/event' 2>/dev/null; " +
                        "rm -f /data/local/tmp/guard_cap.png 2>/dev/null; echo CLEANED"
                )
                ErrorLog.log("Guard", "孤儿清扫已执行（screenrecord/getevent 特征清理+临时文件）" +
                    if (out.contains("CLEANED")) "" else "（无通道，shell 清理跳过）")
            } catch (t: Throwable) {
                ErrorLog.warn("Guard", "孤儿清扫异常（无通道环境属预期）: " + t.message)
            }
        }.start()
    }

    private fun detachWindows() {
        sensorMonitor?.stop()
        sensorMonitor = null
        stopRawStream()
        main.removeCallbacks(sensorEngageCheck)
        main.removeCallbacks(sensorReleaseCheck)
        main.removeCallbacks(rawHeartbeat)
        // 注册表全量清除：无论状态机走到哪一步，所有登记过的窗口一律移除
        val manager = wm
        if (manager != null) {
            for (v in attachedWindows.toList()) {
                try {
                    manager.removeView(v)
                } catch (t: Throwable) {
                    ErrorLog.err("Guard", "移除窗口失败", t)
                }
            }
        }
        attachedWindows.clear()
        interceptView = null
        islandView = null
        pillView = null
        animIsland = null
        pullPanel = null
        pullLp = null
        pillPulling = false
        pullProgress = 0f
        lpIntercept = null
        lpIsland = null
        lpPill = null
        // v0.2.8o 窗口全拆后底图缓存无人引用 → 回收（再武装会重新采集重建）
        panelBlurCache?.recycle(); panelBlurCache = null
        panelRawCache?.recycle(); panelRawCache = null
        pillScreenCache?.recycle(); pillScreenCache = null
    }

    /**
     * 展开拦截：添加覆盖半屏的拦截窗与流体云面板。
     * pulledPanel 非空时为"流体云下拉手势"路径——面板窗口已随拖动创建并跟手，直接接管。
     */
    private fun engage(reason: String, pulledPanel: com.cameratouchguard.app.guard.PullTarget? = null) {
        if (System.currentTimeMillis() < lockoutUntil) {
            ErrorLog.log("Guard", "防误触冷却中，忽略触发（$reason）")
            return
        }
        if (state != STATE_ARMED || interceptView != null) return
        state = STATE_ENGAGED
        GuardBus.guardState = GuardBus.STATE_ENGAGED
        if (vdActive && VDGuardActivity.instance != null) {
            // VD 模式：面板 = 宿主内独立实例（实时帧模糊底图由 applyLiveBackdrop 直达）
            removePill()  // 清残留悬浮胶囊（防两套流体云干架）
            main.post {
                val act = VDGuardActivity.instance
                if (act != null) {
                    act.showHostPanel(halfHeightPx, prefs.inverted)
                    act.addHostIntercept(InterceptView(this), halfHeightPx, prefs.inverted)
                    main.postDelayed({
                        ErrorLog.log("VD", "宿主UI状态：" + (VDGuardActivity.instance?.uiState() ?: "宿主已销毁"))
                    }, 2500)
                }
            }
            ErrorLog.log("Guard", "防误触生效（$reason）（VD 宿主面板）")
            updateNotification()
            GuardBus.notifyUi()
            return
        }
        val manager = wm ?: return

        val topY = if (prefs.inverted) screenHPx - halfHeightPx else 0
        val lpI = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = true)
        lpI.y = topY
        val ivI = InterceptView(this)
        lpIntercept = lpI
        if (attachWindow(ivI, lpI)) {
            interceptView = ivI
        } else {
            lpIntercept = null
        }

        if (pulledPanel != null) {
            // 下拉手势路径：进度已跟手，接管后展开到全屏（仅悬浮窗模式有窗口实体）
            islandView = pulledPanel as? DynamicIslandView
            lpIsland = pullLp
            pullLp = null
            pulledPanel.expand()
        } else {
            // 面板窗口本体不带模糊标志：模糊只属于帽区窗口
            val lpW = overlayLp(WindowManager.LayoutParams.MATCH_PARENT, halfHeightPx, touchable = false, opaque = true)
            lpW.y = topY
            lpIsland = lpW
            try {
                val iv = DynamicIslandView(this)
                iv.setBlurAmount(prefs.blurAmount)
                iv.setBottomAnchored(prefs.inverted)
                // v0.2.8o 同 pullPanel：面板窗口框架级背景兜底（防 body 衬底失效全透明）
                iv.setRoundOutline((34 * density).toInt(), withBackground = false)
                if (attachWindow(iv, lpW)) {
                    islandView = iv
                    iv.showFluid()
                    iv.expand()
                } else {
                    lpIsland = null
                }
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "添加流体云失败", t)
                islandView = null
                lpIsland = null
            }
        }
        removePill()
        if (!vdActive) {
            // v0.2.8o 闪烁修复（用户实测"展开瞬间消失约半秒"）：engage 不再重新采集——
            // 此前此处 captureBackdrop() 会把刚接管的跟手面板 INVISIBLE 半秒再恢复。
            // 缓存底图在武装采集时已建、跟手期间已喂给面板 → 直接复用，无缝续展；
            // 实时管线开着时 applyLiveBackdrop 会持续刷新底图（时效性由实时帧保证）。
            if (panelBlurCache != null && panelRawCache != null && islandView != null) {
                islandView?.setGlassBackdrop(panelBlurCache, panelRawCache)
                ErrorLog.log("Guard", "面板玻璃底图复用缓存（无闪烁接管）")
            } else if (prefs.realtimeBlur) {
                // v0.2.8o 用户定案：实时模糊开启时不截图兜底（无论通道）——显性失败样式，等实时帧
                islandView?.setGlassBackdrop(null, null)
                ErrorLog.err("Guard", "面板玻璃底图缺失（实时帧未到）→ 显性失败样式")
            } else {
                captureBackdrop()  // 实时模糊关闭时才走截图
            }
        }
        liveLogged = false
        // v0.2.8o 组件属性+动画取证快照（用户点名排查方向：展开后的属性值）
        main.postDelayed({
            if (state == STATE_ENGAGED) {
                islandView?.let {
                    ErrorLog.log("Guard", "面板属性快照: ${it.diagnosticSnapshot()}")
                }
            }
        }, 400)
        // 延迟等待实时底图首帧（约 0.3s 到达）；确无底图（非 Shizuku/采集失败）才走 Shizuku 组合器反射
        main.postDelayed({
            if (state == STATE_ENGAGED && islandView?.hasGlassBackdrop() != true) {
                // v0.2.8o 组合器模糊停用：其绘制侧染色分支已随"回退路径全删除"移除
                // （效果失败=黑底显性降级），且反射传参有误（ViewRootImpl≠SurfaceControl）。
                // 未来重写为独立效果路径时再启用。compositorActive = tryCompositorBlurViaShizuku()
                compositorActive = false
                islandView?.setCompositorMode(false)
            }
        }, 700)
        ErrorLog.log("Guard", "防误触生效（$reason）")
        updateNotification()
        GuardBus.notifyUi()
    }

    private var liveLogged = false
    private var vdLogged = false

    // ================= 虚拟屏管线（Shizuku shell 建屏，只读目标 APP 内容） =================
    @Volatile private var vdActive = false
    @Volatile private var vdDisplayId = -1
    @Volatile private var vdTaskId = -1
    private var vdReader: android.media.ImageReader? = null
    @Volatile private var vdOwned: android.hardware.display.VirtualDisplay? = null
    private var vdThread: android.os.HandlerThread? = null
    private var vdGlassThread: android.os.HandlerThread? = null
    private var vdGlassHandler: android.os.Handler? = null
    private var vdGlassFrames = 0
    private var vdHandler: android.os.Handler? = null
    private var vdLastDecode = 0L
    private var vdLoggedFrames = false


    // 实时投屏管线已停用（MediaProjection 自反馈：采集帧包含自身悬浮窗，玻璃底图反复
    // 叠加导致越来越白）。用户指令：不再使用标准录屏 API；虚拟显示器方案（Shizuku shell
    // 建虚拟屏、只读目标 APP 内容）落地后以新管线替代实时能力。静态快照管线维持。


    private var compositorActive = false

    /**
     * Shizuku 高权限变通：区域化合成器模糊。
     * 公开 API 无解（blurBehindRadius=整屏背后模糊；Window.setBackgroundBlurRadius 需要
     * Window 对象而 addView 悬浮窗没有），但 @SystemApi
     * SurfaceControl.Transaction.setBackgroundBlurRadius(sc, r) 可以反射调用——
     * 唯一障碍是隐藏 API 限制，Shizuku shell 用 settings put global hidden_api_policy 解除。
     * 区域 = 面板窗口 bounds（半屏），SurfaceFlinger 逐帧实时 GPU 模糊，天生排除自身窗口。
     * 仅当采集底图不可用时启用（采集玻璃仍是首选：不透明平台+烘焙模糊）。
     */
    private fun tryCompositorBlurViaShizuku(): Boolean {
        if (ShellRunner.channel != ShellRunner.Channel.SHIZUKU) return false
        val iv = islandView ?: return false
        return try {
            // ROM 能力检查
            val supports = ShellRunner.exec("getprop ro.surface_flinger.supports_background_blur").trim()
            if (supports != "1") {
                ErrorLog.log("Guard", "组合器模糊不可用：surface_flinger background blur=" + supports.ifEmpty { "null" })
                return false
            }
            // 解除隐藏 API 限制（shell 权限；1=仅警告即允许反射）
            ShellRunner.exec("settings put global hidden_api_policy 1")
            val sc = iv.rootSurfaceControl
            if (sc == null) {
                ErrorLog.log("Guard", "组合器模糊不可用：无 RootSurfaceControl")
                return false
            }
            val m = android.view.SurfaceControl.Transaction::class.java.getMethod(
                "setBackgroundBlurRadius",
                android.view.SurfaceControl::class.java,
                Int::class.javaPrimitiveType
            )
            val radius = (prefs.blurRadiusDp * density).toInt().coerceIn(1, 240)
            val t = android.view.SurfaceControl.Transaction()
            m.invoke(t, sc, radius)
            t.apply()
            ErrorLog.log("Guard", "组合器区域化模糊已启用（反射 SystemApi，半径=" + radius + "px，区域=面板窗口）")
            true
        } catch (t: Throwable) {
            ErrorLog.err("Guard", "组合器模糊反射调用失败（ROM 可能裁剪了该 API）", t)
            false
        }
    }

    private fun compositorBlurOff() {
        if (!compositorActive) return
        try {
            val sc = islandView?.rootSurfaceControl
            if (sc != null) {
                val m = android.view.SurfaceControl.Transaction::class.java.getMethod(
                    "setBackgroundBlurRadius",
                    android.view.SurfaceControl::class.java,
                    Int::class.javaPrimitiveType
                )
                val t = android.view.SurfaceControl.Transaction()
                m.invoke(t, sc, 0)
                t.apply()
            }
        } catch (_: Throwable) {
        }
        compositorActive = false
        islandView?.setCompositorMode(false)
    }

    /**
     * Shizuku 模式专属：screencap 抓取当前底层画面 => 帽区真模糊。
     * 拦截层生效后底层内容静止（触摸被拦截），单帧快照即为最终效果；
     * App 对"自己的位图"做降采样模糊（双线性两级缩放，CPU 一次、运行时零成本），
     * 不依赖 ROM 的跨窗口模糊能力，也绝不影响流体云以外的任何区域。
     * 非 Shizuku 模式（Root/无障碍/普通）自动跳过，帽区回退为磨砂拟态。
     */
    /** 虚拟屏模式开关（未显式设置过：仅 Shizuku 默认开启） */
    private fun vdEnabled(): Boolean =
        ShellRunner.channel == ShellRunner.Channel.SHIZUKU &&
            if (prefs.virtualDisplayTouched) prefs.virtualDisplayMode else true

    private fun findTaskId(pkg: String): Int {
        val out = ShellRunner.exec("dumpsys activity activities | grep -i \"$pkg\" | head -20")
        val regexes = listOf(
            Regex("#(\\d+)\\s+A="),
            Regex("Task id #(\\d+)"),
            Regex("taskId=(\\d+)")
        )
        for (r in regexes) {
            val m = r.find(out)
            if (m != null) return m.groupValues[1].toIntOrNull() ?: -1
        }
        return -1
    }

    /**
     * 建虚拟屏 + 挂镜像窗 + 把目标应用搬进虚拟屏。
     * 全程 shell（UserService 反射静态 SurfaceControl API），失败逐级回退静态管线。
     */
    private fun setupVirtualDisplay(moveCurrent: Boolean = true) {
        if (vdActive) return
        if (ShellRunner.channel != ShellRunner.Channel.SHIZUKU) return
        val w = try {
            wm?.currentWindowMetrics?.bounds?.width() ?: resources.displayMetrics.widthPixels
        } catch (_: Throwable) {
            resources.displayMetrics.widthPixels
        }
        // 按钮直启路径 arm() 尚未运行，screenHPx 可能为 0 → 回退物理屏高（此前 h=8 bug 根因）
        val h = if (screenHPx >= 100) screenHPx else resources.displayMetrics.heightPixels
        val dpi = resources.displayMetrics.densityDpi
        ErrorLog.log("VD", "建屏开始 w=$w h=$h dpi=$dpi")
        try {
            val th = android.os.HandlerThread("ctg_vd").also { it.start() }
            vdThread = th
            vdHandler = android.os.Handler(th.looper)
            // v0.2.4.1 路线一：GPU 直采——GPU_COLOR_OUTPUT|GPU_SAMPLED_IMAGE，硬件缓冲零拷贝
            val reader = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 4,
                android.hardware.HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or
                    android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            vdReader = reader
            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
                vdFrameHb++
                vdLastFrameAdvanceMs = android.os.SystemClock.elapsedRealtime()
                scheduleFrameWatchdog()
                if (vdFrameHb <= 5 || vdFrameHb % 300 == 0) android.util.Log.i("GlassPanel", "VD监听心跳#" + vdFrameHb)
                // v0.2.8k 烘焙链停滞看门狗：每300帧(≈5s)核对一次模糊底图交付计数——
                // 帧流动但模糊停更（queued卡死/节流失放行）时输出完整管线状态，不再依赖探针沉默间接推断
                if (vdFrameHb % 300 == 0) {
                    val cp = vdBlurCheckpoint
                    if (cp >= 0 && vdBlurArrived == cp) {
                        android.util.Log.w("GlassPanel",
                            "烘焙链停滞诊断: frames=$vdFrameHb blurArrives=$vdBlurArrived " +
                            "queued=$vdBakeQueued gpuBroken=$vdGpuBroken calibHold=$vdCalibHold " +
                            "swap=${vdSwapDecided != null} inFlight=$vdUiInFlight")
                    }
                    vdBlurCheckpoint = vdBlurArrived
                }
                // ===== v0.2.4.1 GPU 直采分支（路线一）：HARDWARE 零拷贝，永不读 planes（双访问互斥）=====
                val hb = try { img.hardwareBuffer } catch (_: Throwable) { null }
                val hwBmp = if (hb != null) try { Bitmap.wrapHardwareBuffer(hb, null) } catch (_: Throwable) { null } else null
                // v0.2.4.18:GPU wrap 喂镜像(75fps);每3帧抽1帧落 planes 软解→烘焙→喂玻璃(图一认可的平滑磨砂=此链输出,玻璃不再碰 wrap 缓冲=鬼影根除)
                if (hwBmp != null && !prefs.vdSoftDecode && vdFrameHb % 3 != 0) {
                    if (vdFrameHb <= 5 || vdFrameHb % 300 == 0) ErrorLog.log("VD", "GPU直采帧#" + vdFrameHb + " " + hwBmp.width + "x" + hwBmp.height + " cfg=" + hwBmp.config)
                    // v0.2.4.9 采集断流取证：帧间隔>100ms=管线饥饿（合成器复用脏缓冲=鬼影元凶嫌疑）
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        val gap = nowMs - vdLastFrameMs
                        vdLastFrameMs = nowMs
                        if (gap > 100 && vdLastFrameMs > 0) {
                            android.util.Log.w("VD", "采集断流 " + gap + "ms（缓冲饥饿/合成器停摆？）")
                        }
                        // v0.2.4.14:探针自建计数(此前挂错计数器永不触发)+开关状态可见
                        if (prefs.probeDump) {
                            vdProbeTick++
                            if (vdProbeTick % 60 == 0) android.util.Log.i("VD", "探针tick=" + vdProbeTick + " 开关=" + prefs.probeDump)
                            if (vdProbeTick == 60 || vdProbeTick == 300) {
                                android.util.Log.i("VD", "探针触发 帧#" + vdProbeTick)
                                try {
                                    val outB = Bitmap.createBitmap(img.width, img.height, Bitmap.Config.ARGB_8888)
                                    android.view.PixelCopy.request(vdReader!!.surface, outB, { r ->
                                        if (r == android.view.PixelCopy.SUCCESS) saveProbeMedia(outB, vdProbeTick.toLong())
                                        else android.util.Log.w("VD", "PixelCopy探针失败 " + r)
                                    }, android.os.Handler(android.os.Looper.getMainLooper()))
                                } catch (t: Throwable) { android.util.Log.w("VD", "探针PixelCopy异常", t) }
                            }
                        }
                        // v0.2.4.15:两帧延迟还缓冲——旧版绘制投递后立即 close,RenderThread 异步采样可能尚未完成,
                        // 缓冲被合成器复用改写→采样跨帧内容=鬼影拖尾/采样半写态=帧停卡死(探针实锤采集帧干净,病在此)
                        val twoAgo = vdHwClosing
                        vdHwClosing = vdHwInflight
                        vdHwInflight = vdHwPendingImg
                        vdHwPendingImg = img
                        try { twoAgo?.close() } catch (_: Throwable) {}
                        main.post {
                            try { VDGuardActivity.instance?.render(hwBmp) } catch (_: Throwable) {}
                        }
                    return@setOnImageAvailableListener
                }
                var hwPath = false
                try {
                    val now = android.os.SystemClock.elapsedRealtime()
                    // v0.2.8：8→4ms——120Hz vsync 周期 8.33ms，8ms 阈值会偶发丢 vsync；acquireLatestImage 天然去重
                    if (now - vdLastDecode < 4) return@setOnImageAvailableListener
                    vdLastDecode = now
                    // ===== 硬件缓冲路径（首选）：GPU 按缓冲区自带格式解读 → 零拷贝/零字节序假设（修概率性偏色）=====
                    // ===== GPU 路径（v0.2.7，用户定案：采集渲染全 GPU 化提帧率）=====
                    // v28.8 教训：同一 Image 先 wrap 后 planes 互斥（全零/缓冲失效）。本路径对 Image
                    // 只 wrap 不碰 planes；planes 仅存在于校准期（CPU 路径）与烘焙小裁剪的 Canvas 读回
                    // （目标是独立软件位图，不读 Image）。校色决策完成（vdSwapDecided!=null）后启用。
                    val swapDecided = vdSwapDecided
                    if (swapDecided != null && !vdGpuBroken) {
                        try {
                            val hb = img.hardwareBuffer
                            val hwBmp = if (hb != null) {
                                try { android.graphics.Bitmap.wrapHardwareBuffer(hb, null) } catch (_: Throwable) { null }
                            } else null
                            if (hb != null && hwBmp != null) {
                                hwPath = true
                                // img+hb 都延迟 2 帧关闭（当前帧渲染+玻璃采样完成前缓冲必须存活；
                                // 无论 wrap 是否自持引用，双份关闭均安全——refcount 兜底）
                                val oldImg = vdImgRing[vdImgRingIdx]
                                val oldHb = vdHbRing[vdImgRingIdx]
                                vdImgRing[vdImgRingIdx] = img
                                vdHbRing[vdImgRingIdx] = hb
                                vdImgRingIdx = (vdImgRingIdx + 1) % vdImgRing.size
                                try { oldImg?.close() } catch (_: Throwable) {}
                                try { oldHb?.close() } catch (_: Throwable) {}
                                // 通道校色透传（镜像滤镜 + 玻璃着色器 uSwap）
                                main.post {
                                    try { VDGuardActivity.instance?.setMirrorSwizzle(swapDecided) } catch (_: Throwable) {}
                                    try { VDGuardActivity.instance?.vdGlass?.setSwap(swapDecided) } catch (_: Throwable) {}
                                }
                                // 烘焙到期：立即读回一个 1/4 裁剪（GPU→CPU 仅此一步，~2.6MB@8Hz），
                                // 延迟读回会撞上生产者覆写缓冲，必须在本帧缓冲存活期内完成
                                if (!vdBakeQueued) {
                                    val halfHp = if (halfHeightPx > 0) halfHeightPx else hb.height / 2
                                    // v0.2.8o 模糊=0（纯衍射）：拷贝铺满整个面板（bakeH=面板全高，span=1）
                                    val sharpMode = prefs.blurRadiusDp <= 0.5f
                                    val bakeH = if (sharpMode) halfHp else (halfHp * GlassCore.BLUR_CROP).toInt().coerceIn(8, halfHp.coerceAtLeast(8))
                                    val y0 = if (prefs.inverted) (hb.height - bakeH).coerceAtLeast(0) else 0
                                    val sw = Bitmap.createBitmap(hwBmp.width, bakeH, Bitmap.Config.ARGB_8888)
                                    try {
                                        val p = if (swapDecided) {
                                            vdSwizzlePaint ?: android.graphics.Paint().also {
                                                it.colorFilter = android.graphics.ColorMatrixColorFilter(
                                                    android.graphics.ColorMatrix(floatArrayOf(
                                                        0f, 0f, 1f, 0f, 0f,
                                                        1f, 0f, 0f, 0f, 0f,
                                                        0f, 1f, 0f, 0f, 0f,
                                                        0f, 0f, 0f, 1f, 0f)))
                                                vdSwizzlePaint = it
                                            }
                                        } else bakeBilinear
                                        android.graphics.Canvas(sw).drawBitmap(hwBmp,
                                            android.graphics.Rect(0, y0, hwBmp.width, (y0 + bakeH).coerceAtMost(hb.height)),
                                            android.graphics.RectF(0f, 0f, sw.width.toFloat(), bakeH.toFloat()), p)
                                        vdBakeQueued = true
                                        ensureVdGlassHandler().post {
                                            val bt0 = android.os.SystemClock.elapsedRealtime()
                                            try {
                                                val blur = bakeGlassBlur(sw, bakeH, 0, if (sharpMode) 1f else GlassCore.BLUR_CROP)
                                                val baseH = if (sharpMode) halfHp else bakeH
                                                if (blur != null) main.post {
                                                    vdBlurArrived++
                                                    try { VDGuardActivity.instance?.vdGlass?.setBlurFrame(blur, baseH) } catch (_: Throwable) {}
                                                }
                                            } catch (t: Throwable) {
                                                android.util.Log.w("GlassPanel", "GPU烘焙失败: " + t.message)
                                            } finally {
                                                // 自适应节流：烘焙耗时计入周期（目标 16ms≈60fps 磨砂层）
                                                val dur = android.os.SystemClock.elapsedRealtime() - bt0
                                                ensureVdGlassHandler().postDelayed({ vdBakeQueued = false },
                                                    Math.max(4L, VD_BAKE_TARGET_MS - dur))
                                                try { sw.recycle() } catch (_: Throwable) {}
                                            }
                                        }
                                    } catch (t: Throwable) {
                                        // HW→SW 读回不受支持 → 熔断回退 CPU 路径
                                        vdGpuBroken = true
                                        try { sw.recycle() } catch (_: Throwable) {}
                                        ErrorLog.warn("VD", "GPU读回失败，熔断回退CPU路径: " + t.message)
                                    }
                                    if (!vdLoggedFrames) {
                                        vdLoggedFrames = true
                                        ErrorLog.log("VD", "镜像首帧（GPU路径）" + hwBmp.width + "x" + hb.height)
                                        startColorCalibration()
                                    }
                                    main.post {
                                        try { VDGuardActivity.instance?.render(hwBmp) } catch (_: Throwable) {}
                                        try { VDGuardActivity.instance?.vdGlass?.setRawFrame(hwBmp) } catch (_: Throwable) {}
                                    }
                                    // 镜像帧率诊断
                                    vdHwCount++
                                    val t0 = android.os.SystemClock.elapsedRealtime()
                                    if (vdFpsLast == 0L) vdFpsLast = t0
                                    else if (t0 - vdFpsLast >= 5000) {
                                        ErrorLog.log("VD", "镜像帧率：" + (vdHwCount * 1000 / (t0 - vdFpsLast)) + "fps（5s " + vdHwCount + " 帧，GPU路径）")
                                        vdHwCount = 0; vdFpsLast = t0
                                    }
                                    return@setOnImageAvailableListener
                                }
                            } else {
                                // wrap 失败=GPU 路径不可用（同一帧不能再读 planes，会缓冲失效）→ 熔断跳帧
                                try { hb?.close() } catch (_: Throwable) {}
                                vdGpuBroken = true
                                ErrorLog.warn("VD", "硬件位图 wrap 失败，GPU 路径熔断回退 CPU（本帧丢弃）")
                                try { img.close() } catch (_: Throwable) {}
                                return@setOnImageAvailableListener
                            }
                        } catch (t: Throwable) {
                            vdGpuBroken = true
                            ErrorLog.warn("VD", "GPU 路径异常，熔断回退 CPU: " + t.message)
                            try { img.close() } catch (_: Throwable) {}
                            return@setOnImageAvailableListener
                        }
                    }
                    // ===== CPU 回退路径（校准期 or GPU 熔断；自检决定 swap）=====
                    val poolBuf = vdBufPool[vdBufIdx]
                    val rawBmp = imageToBitmap(img, poolBuf) ?: return@setOnImageAvailableListener
                    vdBufPool[vdBufIdx] = rawBmp
                    vdBufIdx = (vdBufIdx + 1) % vdBufPool.size
                    if (vdCalibHold) {
                        // 校准期：保留一帧探针画面供对比，其余丢弃
                        if (vdCalibFrame == null) vdCalibFrame = rawBmp else try { rawBmp.recycle() } catch (_: Throwable) {}
                        return@setOnImageAvailableListener
                    }
                    val swap = vdSwapDecided ?: false
                    // v0.2.3.10：UI 交接重构（修偶现进程静默死亡）——
                    // 旧实现 swap=false 时把池位图直接 post 给主线程渲染，capture 线程 8ms 后
                    // 复写同槽 → 主线程正在绘制的位图被并发改写 → Skia/HWUI native 崩溃
                    // （无 Java 日志、进程死亡、VD 消失任务回弹——与用户现象完全吻合）。
                    // 新实现：专用双缓冲 + inFlight 背压（主线程画 A 时 capture 只写 B，
                    // 上一帧未消费完则丢帧，acquireLatestImage 天然去重）。池位图不再直绘。
                    if (vdUiInFlight) {
                        try { rawBmp.recycle() } catch (_: Throwable) {}
                        return@setOnImageAvailableListener
                    }
                    var uiBuf = vdUiBufs[vdUiIdx]
                    if (uiBuf == null || uiBuf.width != rawBmp.width || uiBuf.height != rawBmp.height) {
                        uiBuf = Bitmap.createBitmap(rawBmp.width, rawBmp.height, Bitmap.Config.ARGB_8888)
                        vdUiBufs[vdUiIdx] = uiBuf
                    }
                    try {
                        if (swap) {
                            val p = vdSwizzlePaint ?: run {
                                val m = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f)
                                android.graphics.Paint().also {
                                    it.colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(m))
                                    vdSwizzlePaint = it
                                }
                            }
                            android.graphics.Canvas(uiBuf).drawBitmap(rawBmp, 0f, 0f, p)
                        } else {
                            android.graphics.Canvas(uiBuf).drawBitmap(rawBmp, 0f, 0f, null)
                        }
                    } catch (t: Throwable) {
                        ErrorLog.err("VD", "UI 缓冲绘制失败", t)
                        try { rawBmp.recycle() } catch (_: Throwable) {}
                        return@setOnImageAvailableListener
                    }
                    try { rawBmp.recycle() } catch (_: Throwable) {}
                    if (!vdLoggedFrames) {
                        vdLoggedFrames = true
                        ErrorLog.log("VD", "镜像首帧 " + uiBuf.width + "x" + uiBuf.height)
                        startColorCalibration()
                    }
                    vdUiIdx = (vdUiIdx + 1) % 2
                    vdUiInFlight = true
                    val frame = uiBuf!!
                    main.post {
                        try { VDGuardActivity.instance?.render(frame) } catch (_: Throwable) {}
                        try { VDGuardActivity.instance?.vdGlass?.setRawFrame(frame) } catch (_: Throwable) {}
                        vdUiInFlight = false
                    }
                    vdPendingBmp = frame
                    if (!vdBakeQueued) {
                        vdBakeQueued = true
                        ensureVdGlassHandler().post {
                            val bmp = vdPendingBmp
                            vdPendingBmp = null
                            if (bmp == null) {
                                ensureVdGlassHandler().postDelayed({ vdBakeQueued = false }, VD_BAKE_TARGET_MS)
                                return@post
                            }
                            val bt0 = android.os.SystemClock.elapsedRealtime()
                        try {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - vdGlassLastSoftMs < 16) {
                                // v0.2.8h 关键修复：节流早退必须放行 vdBakeQueued！
                                // 旧代码 return@post 跳过了 finally 的复位——烘焙链从此永久卡死：
                                // 磨砂不再更新（糊住启动时的黑帧）、探针停摆（探针只在烘焙路径打印）、
                                // 胶囊模糊要靠触摸的偶发复位才"活过来"。放行后下一帧重新排队。
                                ensureVdGlassHandler().postDelayed({ vdBakeQueued = false }, 8)
                                return@post
                            }
                            vdGlassLastSoftMs = now
                            vdGlassFrames++
                            if (vdGlassFrames <= 5 || (vdGlassFrames <= 120 && vdGlassFrames % 10 == 0) || vdGlassFrames % 300 == 0) {
                                val cx = bmp.width / 2
                                val cy = bmp.height / 2
                                val pts = arrayOf(intArrayOf(4, 4), intArrayOf(cx, cy), intArrayOf(bmp.width - 4, bmp.height - 4))
                                var sb = StringBuilder("采集流探针#").append(vdGlassFrames)
                                    .append(' ').append(bmp.width).append('x').append(bmp.height)
                                for (pt in pts) {
                                    sb.append(" [#").append(Integer.toHexString(bmp.getPixel(pt[0], pt[1]) and 0xFFFFFF)).append(']')
                                }
                                android.util.Log.i("GlassPanel", sb.toString())
                                // v28.9：5x5 网格 25 点采样——任何一点非黑即证明内容存在
                                var grid = StringBuilder("网格探针#").append(vdGlassFrames).append(" 5x5:")
                                for (gy in 0..4) {
                                    grid.append(" |")
                                    for (gx in 0..4) {
                                        val x = (bmp.width - 1) * gx / 4
                                        val y = (bmp.height - 1) * gy / 4
                                        grid.append(' ').append("%08x".format(bmp.getPixel(x, y)))
                                    }
                                }
                                android.util.Log.i("GlassPanel", grid.toString())
                                // 第3帧存 PNG（相机此时必已启动）——直接看采集内容是什么
                                if (prefs.probeDump && (vdGlassFrames == 60 || vdGlassFrames == 300)) {  // v0.2.4.3：默认关
                                    val targets = ArrayList<java.io.File>()
                                    try {
                                        targets.add(java.io.File(
                                            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                                            "vd_probe.png"))
                                    } catch (_: Throwable) {}
                                    getExternalFilesDir(null)?.let { targets.add(java.io.File(it, "vd_probe_" + vdGlassFrames + ".png")) }
                                    var savedPath: String? = null
                                    for (pf in targets) {
                                        try {
                                            pf.parentFile?.mkdirs()
                                            pf.outputStream().use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
                                            savedPath = pf.absolutePath
                                            break
                                        } catch (_: Throwable) {}
                                    }
                                    if (savedPath != null) android.util.Log.i("GlassPanel", "探针帧已存: " + savedPath)
                                    else android.util.Log.w("GlassPanel", "探针帧保存失败（两处均不可写）")
                                }
                            }
                            val halfH = if (halfHeightPx > 0) halfHeightPx else resources.displayMetrics.heightPixels / 2
                            // v0.2.8o 模糊=0（纯衍射）：1:1 全分辨率拷贝铺满整个面板
                            val sharpMode = prefs.blurRadiusDp <= 0.5f
                            val bakeH = if (sharpMode) halfH else (halfH * GlassCore.BLUR_CROP).toInt().coerceIn(8, halfH.coerceAtLeast(8))
                            val y0 = if (prefs.inverted) (bmp.height - bakeH).coerceAtLeast(0) else 0
                            val blur = bakeGlassBlur(bmp, bakeH, y0, if (sharpMode) 1f else GlassCore.BLUR_CROP)
                            val baseH = if (sharpMode) halfH else bakeH
                            if (blur != null) main.post {
                                vdBlurArrived++
                                try { VDGuardActivity.instance?.vdGlass?.setBlurFrame(blur, baseH) } catch (_: Throwable) {}
                            }
                        } catch (t: Throwable) {
                            android.util.Log.w("GlassPanel", "采集探针失败: " + t.message)
                        } finally {
                            // v0.2.8 自适应节流：烘焙耗时计入周期（无论成败/提前返回都放行）
                            val dur = android.os.SystemClock.elapsedRealtime() - bt0
                            ensureVdGlassHandler().postDelayed({ vdBakeQueued = false },
                                Math.max(4L, VD_BAKE_TARGET_MS - dur))
                        }
                        }
                    }
                } finally {
                    if (!hwPath) try { img.close() } catch (_: Throwable) {}   // 硬件路径由下一帧延迟关闭
                }
            }, vdHandler)

            val svc = ShellRunner.remoteService()
            if (svc == null) {
                ErrorLog.warn("VD", "UserService 未绑定，虚拟屏放弃（回退静态管线）")
                teardownVirtualDisplay()
                return
            }
            val surface = try { reader.surface } catch (t: Throwable) {
                ErrorLog.err("VD", "ImageReader.surface 获取失败", t)
                null
            }
            if (surface == null) {
                teardownVirtualDisplay()
                if (state == STATE_ARMED && pillView == null) main.post { showPill() }
                return
            }

            // ===== 建屏 主力：shell uid 公开 API（TRUSTED 可用、不受 Flyme 应用 uid 注入影响）=====
            // PUBLIC 无 OWN_CONTENT_ONLY = 共享型需 ADD_MIRROR_DISPLAY；TRUSTED 需 CREATE_VIRTUAL_DISPLAY
            var displayId = -1
            {
                val before = try {
                    (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager).displays.map { it.displayId }.toSet()
                } catch (_: Throwable) { emptySet<Int>() }
                val res = try {
                    svc.createVirtualDisplay("ctg_vd", w, h, dpi, surface) ?: "err:AIDL返回null"
                } catch (t: Throwable) {
                    "err:调用异常:" + t.javaClass.simpleName + ":" + (t.message ?: "?")
                }
                when {
                    res.startsWith("id:") -> displayId = res.substring(3).trim().toIntOrNull() ?: -1
                    else -> ErrorLog.warn("VD", "shell建屏未获displayId（$res），尝试差集发现")
                }
                if (displayId <= 0) {
                    try { Thread.sleep(400) } catch (_: Throwable) {}
                    val after = (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager).displays.map { it.displayId }.toSet()
                    displayId = (after - before).firstOrNull() ?: -1
                }
            }
            // ===== 建屏 回退：应用 uid 公开 API（shell 建屏失败时）=====
            // 应用 uid 会裁掉 TRUSTED 位，PUBLIC|SUPPORTS_TOUCH 足够承载应用；shell 反射降为后备
            try {
                val dm = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
                // scrcpy 同款位值：SUPPORTS_TOUCH=1<<6=64，TRUSTED=1<<10=1024（此前 32/512 是错的位）
                // 应用 uid：无 ADD_MIRROR_DISPLAY → PUBLIC 必带 OWN_CONTENT_ONLY(8)；TRUSTED 被裁
                val flagSets = listOf(
                    "PUBLIC|TOUCH|OWN" to ((1 or 64) or 8)
                )
                for ((name, flags) in flagSets) {
                    try {
                        val v = dm.createVirtualDisplay("ctg_vd", w, h, dpi, surface, flags)
                        if (v != null) {
                            displayId = v.display.displayId
                            vdOwned = v
                            ErrorLog.log("VD", "公开API建屏成功（flags=$name）displayId=$displayId")
                            break
                        }
                    } catch (t: Throwable) {
                        ErrorLog.warn("VD", "公开API建屏（flags=$name）异常：" + t.javaClass.simpleName + ":" + (t.message ?: "?"))
                    }
                }
            } catch (t: Throwable) {
                ErrorLog.err("VD", "公开API建屏层异常", t)
            }

            if (displayId <= 0) {
                val dbg = "虚拟屏建屏失败\n\n尺寸: ${w}x${h} dpi=$dpi\nTier1(公开API)与Tier2(shell反射)均未获 displayId\n\n---- 应用日志 ----\n" + ErrorLog.dump()
                ErrorLog.err("VD", "虚拟屏创建失败（两层均失败）", null)
                ErrorDebugActivity.show(dbg)
                teardownVirtualDisplay()
                if (state == STATE_ARMED && pillView == null) main.post { showPill() }  // 回退（必须主线程：ViewRootImpl 需要 Looper）
                return
            }
            vdDisplayId = displayId
            try {
                val d = (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager).getDisplay(displayId)
                android.util.Log.i("GlassPanel", "VD建屏: displayId=" + displayId
                    + " flags=0x" + Integer.toHexString(d?.flags ?: 0)
                    + " state=" + (d?.state ?: -1) + " isValid=" + (d?.isValid ?: false))
            } catch (_: Throwable) {}
            // 虚拟屏模式：全屏透传 Activity 宿主（无悬浮窗）
            main.post { launchVdGuard() }
            Thread.sleep(500)
            // 目标应用搬进虚拟屏（按钮直启模式跳过：应用直接生在虚拟屏，无移交）
            val pkg = GuardBus.foregroundPkg
            if (moveCurrent && pkg != null && pkg != "com.meizu.flyme.launcher") {
                val tid = findTaskId(pkg)
                if (tid > 0) {
                    val moved = ShellRunner.exec("am move-task $tid $displayId").isNotBlank()
                    vdTaskId = if (moved) tid else -1
                    if (moved) vdAppPkg = pkg
                    ErrorLog.log("VD", "move-task $tid -> $displayId " + (if (moved) "OK" else "命令失败"))
                } else {
                    // 回退：解析组件后直接 am start --display（与按钮直启同路径，杜绝"空屏重建循环"）
                    val comp = ShellRunner.exec("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $pkg")
                        .trim().lines().lastOrNull { it.contains("/") } ?: ""
                    if (comp.isNotBlank()) {
                        val r = ShellRunner.exec("am start -n $comp --display $displayId")
                        vdAppPkg = comp.substringBefore("/")
                        ErrorLog.log("VD", "直启回退：am start -n $comp --display $displayId → " + r.take(80).replace("\n", " | "))
                    } else {
                        ErrorLog.warn("VD", "taskId 解析失败且 resolve-activity 无结果，本次不搬迁")
                    }
                }
            }
            vdActive = true
            vdLaunching = false
            try {
                val dump = ShellRunner.exec("dumpsys activity activities") ?: ""
                val pkgNow = vdAppPkg
                val marks = dump.lineSequence()
                    .filter { it.contains("Display #") || (!pkgNow.isNullOrEmpty() && it.contains(pkgNow)) }
                    .take(30).joinToString("\n")
                android.util.Log.i("GlassPanel", "VD任务归属: vdAppPkg=" + vdAppPkg
                    + " vdTaskId=" + vdTaskId + "\n" + marks)
            } catch (t: Throwable) {
                android.util.Log.w("GlassPanel", "任务归属查询失败: " + t.message)
            }
            main.post { startBarPoll(); startVdAppWatch() }
            ErrorLog.log("VD", "虚拟屏就绪 displayId=$displayId")
        } catch (t: Throwable) {
            ErrorLog.err("VD", "虚拟屏建立异常", t)
            ErrorLog.captureSystemLog("VD 建立异常现场", { ShellRunner.exec(it) })
            val dbg = "虚拟屏建立异常\n\n" + t.javaClass.name + ": " + (t.message ?: "?") +
                "\n" + t.stackTrace.take(10).joinToString("\n") { "    at " + it } +
                (t.cause?.let { c -> "\n\nCaused by: " + c.javaClass.name + ": " + (c.message ?: "?") } ?: "") +
                "\n\n---- 应用日志 ----\n" + ErrorLog.dump()
            ErrorDebugActivity.show(dbg)
            teardownVirtualDisplay()
            // 关键回退：异常路径也要恢复悬浮胶囊（此前只挂了正常失败路径，胶囊未现根因）
            if (state == STATE_ARMED && pillView == null) main.post { showPill() }
        }
    }

    /** v0.2.8f 生命周期串行锁：teardown 与 setup 必须互斥——并行时旧 teardown 的
     *  releaseVirtualDisplay/vdOwned.release() 可能落在新 setup 的 createVirtualDisplay
     *  之后，把新屏杀掉（"渲染几秒后卡死/黑屏，相机还活着"的竞争根因） */
    private val vdLifecycleLock = Any()

    /** v0.2.8l/n 启动会话主体（ACTION_VD_LAUNCH 与冻结自愈共用）：拆旧→建屏→杀相机→直启→武装。
     *  调用前须已置 vdLaunching=true；全程持生命周期锁拆建互斥。
     *  fromRebuild=true（自愈重建）：拆屏时相机已被 force-stop，跳过二次杀进程与静置，缩短恢复时间。 */
    private fun startVdSessionInternal(fromRebuild: Boolean = false) {
        // v0.2.8o VD 有独立采集管线，苏库录屏让位（互不占用带宽/编码器）
        stopShellLiveCapture()
        // v0.2.8f 持生命周期锁：先完全拆旧（含 force-stop 旧应用、releaseVirtualDisplay）
        // 再建新屏/直启——拆建互斥，杜绝"旧释放落在新创建之后"的竞争
        synchronized(vdLifecycleLock) {
            if (vdActive || vdDisplayId > 0) teardownVirtualDisplayLocked(fromRebuild)
            setupVirtualDisplay(moveCurrent = false)
        }
        if (!vdActive) {
            vdLaunching = false
            ErrorLog.warn("VD", "虚拟屏启动失败：建屏未就绪（见上方建屏诊断）")
            main.post { updateNotification(); GuardBus.notifyUi() }
            return
        }
        val pkg = prefs.whitelist.firstOrNull()
        if (pkg == null) {
            vdLaunching = false
            Thread { teardownVirtualDisplay() }.start()
            ErrorLog.warn("VD", "虚拟屏启动失败：白名单为空")
            return
        }
        // v0.2.8k 启动矩阵定案（09:12 三连测实证）：带 force-stop+500ms 静置的启动
        // 全部成功；不杀（相机从未运行，i 版第 1 次）→ Flyme 相机冻结零帧黑屏；
        // 150ms 静置（g 版）→ 黑屏。故无条件杀 + 600ms 静置再冷启动上 VD。
        // v0.2.8n：重建路径拆屏时已杀过相机，跳过二次杀+静置（省 0.7s 恢复时间）。
        if (!fromRebuild) {
            try {
                ShellRunner.exec("am force-stop $pkg")
                ErrorLog.log("VD", "已force-stop $pkg 并静置600ms→冷启动上VD")
            } catch (_: Throwable) {}
            try { Thread.sleep(600) } catch (_: Throwable) {}
        } else {
            ErrorLog.log("VD", "重建路径：相机已随拆屏杀掉，跳过二次清进程")
        }
        val out = ShellRunner.exec("cmd package resolve-activity --brief $pkg")
        val comp = out.trim().lines().lastOrNull { it.isNotBlank() }?.trim() ?: ""
        if (!comp.contains("/")) {
            vdLaunching = false
            Thread { teardownVirtualDisplay() }.start()
            ErrorLog.warn("VD", "虚拟屏启动失败：无法解析 $pkg 的入口 Activity（输出：" + out.take(120) + "）")
            return
        }
        // v0.2.8n 直启路由（用户实证修正）：
        //  - 应用侧前台归因 startActivity 在 Flyme 上受"自启动管理"静默拦截（无弹窗、
        //    ActivityNotFoundException/安全异常），仅保留为首次手动启动的一次性尝试；
        //  - 重建路径(fromRebuild)一律走 shell（实证 0.1s 出画）。
        var started = false
        val host = VDGuardActivity.instance
        if (!fromRebuild && host != null && !host.isFinishing) {
            try {
                val cn = android.content.ComponentName.unflattenFromString(comp)
                val opts = android.app.ActivityOptions.makeBasic()
                opts.launchDisplayId = vdDisplayId
                host.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_MAIN)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        .setComponent(cn), opts.toBundle())
                started = true
                ErrorLog.log("VD", "前台归因直启(应用侧) $comp → displayId=$vdDisplayId OK（若1.5s内无帧将由看门狗重建）")
            } catch (t: Throwable) {
                ErrorLog.warn("VD", "应用侧直启被拒(" + t.javaClass.simpleName + ": " + t.message + ")退回shell——Flyme自启动管理静默拦截属预期")
            }
        }
        if (!started) {
            val out2 = ShellRunner.exec("am start --display $vdDisplayId -n $comp")
            started = out2.isNotBlank() && !out2.contains("Error")
            ErrorLog.log("VD", "shell直启 $comp → displayId=$vdDisplayId " + (if (started) "OK" else "失败：" + out2.take(160)))
        }
        vdAppPkg = comp.substringBefore("/")
        if (started) {
            // v0.2.8n 反冻结辅助：直启后立即把相机置为 ACTIVE 桶（规避分级待机限制；失败忽略）
            try { ShellRunner.exec("am set-standby-bucket $pkg active") } catch (_: Throwable) {}
            // v0.2.8l 自愈基线：从直启时刻起算无帧超时
            vdDirectStartMs = android.os.SystemClock.elapsedRealtime()
            vdLastFrameAdvanceMs = vdDirectStartMs
        }
        main.post { armVd() }
    }

    /** v0.2.8o 无感重建：keepHost=true 时保留宿主 Activity（镜像冻结 ~1.8s 后续流），
     *  不走 finish+重拉 → 无 Activity 转场动画。仅重建式自愈使用；真实退出仍关闭宿主。 */
    private fun teardownVirtualDisplay(keepHost: Boolean = false) = synchronized(vdLifecycleLock) {
        teardownVirtualDisplayLocked(keepHost)
    }

    private fun teardownVirtualDisplayLocked(keepHost: Boolean = false) {
        android.util.Log.i("GlassPanel", "拆解虚拟屏开始 state=" + state + " vdTaskId=" + vdTaskId + " vdAppPkg=" + vdAppPkg)
        stopVdAppWatch()
        main.removeCallbacks(vdFrameWatchdogRun)
        try {
            if (vdTaskId > 0 && vdDisplayId > 0) {
                val back = ShellRunner.exec("am move-task ${vdTaskId} 0")
                ErrorLog.log("VD", "任务搬回主屏 " + (if (back.isNotBlank()) "OK" else "命令失败"))
            }
        } catch (_: Throwable) {}
        // 退出虚拟屏 = 应用随之关闭（用户预期：上滑退出回桌面，而不是相机全屏弹回主屏）
        try {
            val vpkg = vdAppPkg
            if (vpkg != null && vpkg != packageName) {
                ShellRunner.exec("am force-stop $vpkg")
                ErrorLog.log("VD", "已停止虚拟屏内应用 $vpkg")
            }
        } catch (_: Throwable) {}
        vdAppPkg = null
        vdLaunching = false
        try { vdPendingImg?.close() } catch (_: Throwable) {}
        vdPendingImg = null
        for (i in vdImgRing.indices) {
            try { vdImgRing[i]?.close() } catch (_: Throwable) {}
            vdImgRing[i] = null
            try { vdHbRing[i]?.close() } catch (_: Throwable) {}
            vdHbRing[i] = null
        }
        vdTaskId = -1
        vdActive = false
        // v0.2.8o 无感重建：keepHost=true 时不关宿主（finishVd/hideHostUi 都跳过），
        // 重建后 launchVdGuard 依 liveVdHost() 判活自动跳过拉起 → 无转场动画
        if (!keepHost) main.post { closeVdGuard() }
        try { vdHwPendingImg?.close() } catch (_: Throwable) {}
        vdHwPendingImg = null
        try { vdReader?.close() } catch (_: Throwable) {}
        vdReader = null
        try { vdOwned?.release() } catch (_: Throwable) {}
        vdOwned = null
        try {
            ShellRunner.remoteService()?.releaseVirtualDisplay()
        } catch (_: Throwable) {}
        vdDisplayId = -1
        try { vdThread?.quitSafely() } catch (_: Throwable) {}
        vdThread = null
        vdHandler = null
        try { vdGlassHandler?.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
        try { vdGlassThread?.quitSafely() } catch (_: Throwable) {}
        vdGlassThread = null
        vdGlassHandler = null
        vdGlassFrames = 0
        vdProbeTick = 0
        vdDirectStartMs = 0L
        vdLastFrameAdvanceMs = 0L
        vdStallHealCount = 0
        vdFpsLast = 0L
        vdHwCount = 0
        vdLastFrameMs = android.os.SystemClock.elapsedRealtime()
        vdLoggedFrames = false
        vdStrideLogged = false
        // v28.22 修复"第二次进入虚拟屏模糊丢失"：排队的烘焙 post 被 removeCallbacks 丢弃后
        // vdBakeQueued 永远卡 true，下一场 if(!vdBakeQueued) 永不发包。必须一并复位。
        vdBakeQueued = false
        vdPendingBmp = null
        stopBarPoll()
        // v0.2.8o 无感重建：keepHost=true 时宿主保持原样（镜像短暂冻结后续流）
        if (!keepHost) main.post {
            try { VDGuardActivity.instance?.hideHostUi() } catch (_: Throwable) {}
            try { VDGuardActivity.instance?.finish() } catch (_: Throwable) {}
        }
        ErrorLog.log("VD", if (keepHost) "虚拟屏已释放（宿主保留，无感重建）" else "虚拟屏已释放")
        // v0.2.8o 业务互斥收尾：VD 会话结束 → 若守护开关开启则立即重新评估前台，
        // 相机仍在前台则恢复悬浮窗武装（此前 VD 退出后无人触发评估，守护滞留解除态）
        main.post {
            if (state == STATE_IDLE && prefs.guardEnabled && vdActive == false && vdLaunching == false) {
                ErrorLog.log("Guard", "VD 会话结束：重新评估前台 → 恢复悬浮窗守护（互斥解除）")
                handleForeground(GuardBus.foregroundPkg)
            }
        }
        // v0.2.3.6：守护未启用且 VD 已结束 => 服务无进行中业务，空闲退出（主开关与 VD 是两个业务）
        main.postDelayed({
            if (state == STATE_IDLE && !prefs.guardEnabled && !vdActive && !vdLaunching && vdDisplayId <= 0) {
                ErrorLog.log("Guard", "虚拟屏会话结束且守护未启用——服务空闲退出")
                stopForegroundCompat()
                stopSelf()
            }
        }, 1200)
    }

    /** v0.2.8f 存活宿主判定：finishing/destroyed 的 instance 不算数——退出后立刻重开时
     *  旧实例尚未 onDestroy，若据此跳过拉起，新会话将没有镜像宿主（重开必黑屏根因） */
    private fun liveVdHost(): VDGuardActivity? =
        VDGuardActivity.instance?.takeIf { !it.isFinishing && !it.isDestroyed }

    /** 启动全屏透传宿主：镜像 SurfaceView + 流体云控件（Activity 内） */
    private fun launchVdGuard() {
        try {
            if (liveVdHost() != null) {
                ErrorLog.log("VD", "宿主 Activity 已在前台路径启动，跳过服务侧拉起")
            } else {
                // 服务侧后台拉起：shell am start（Flyme 可能静默拦截，严格校验输出）
                val comp = "com.cameratouchguard.app/com.cameratouchguard.app.guard.VDGuardActivity"
                val out = ShellRunner.exec("am start -n $comp")
                // AMS 成功输出必以 Starting: Intent 开头；异常/拦截会出现 Exception/Denial/其他
                val shellOk = out.trimStart().startsWith("Starting")
                ErrorLog.log("VD", "shell am start 输出：" + out.take(160).replace("\n", " | "))
                if (!shellOk) {
                    ErrorLog.warn("VD", "shell am start 校验失败，回退 startActivity")
                    startActivity(
                        android.content.Intent(this, VDGuardActivity::class.java)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    )
                }
            }
            // 等 Activity 就绪（最多 3s；1.5s 未就绪补发一次 shell am start），接管流体云控件
            Thread {
                var n = 0
                var retried = false
                while (liveVdHost() == null && n < 30) {
                    Thread.sleep(100); n++
                    if (n == 15 && !retried && ShellRunner.channel == ShellRunner.Channel.SHIZUKU) {
                        retried = true
                        val comp = "com.cameratouchguard.app/com.cameratouchguard.app.guard.VDGuardActivity"
                        val out2 = ShellRunner.exec("am start -n $comp")
                        ErrorLog.log("VD", "宿主补拉：am start 输出：" + out2.take(140).replace("\n", " | "))
                    }
                }
                val act = liveVdHost()
                if (act == null) {
                    ErrorLog.warn("VD", "宿主 Activity 未就绪（镜像可能不显示，触摸转发仍工作）")
                }
                if (act == null) return@Thread
                main.post {
                    act.setVdImmersive(true)  // 默认沉浸（相机类应用）；随后轮询按目标 APP 状态自适应
                    ErrorLog.log("VD", "宿主就绪（纯镜像+触摸转发，UI 走悬浮窗）")
                }
            }.start()
        } catch (t: Throwable) {
            ErrorLog.err("VD", "宿主 Activity 启动失败", t)
            if (state == STATE_ARMED && pillView == null) showPill()  // 回退：悬浮胶囊
        }
    }

    // ===== 宿主全屏样式自适应：跟随目标 APP 请求的状态栏形式 =====
    private val vdBarHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var vdBarImmersive = true
    private fun startBarPoll() {
        val r = object : Runnable {
            override fun run() {
                if (!vdActive) return
                // v0.2.3.10：busy 标志——远程 exec 挂起时不再每 3s 堆积一个阻塞线程
                if (!barPollBusy) {
                    barPollBusy = true
                    Thread {
                        try {
                            val dump = try { ShellRunner.exec("dumpsys window") } catch (_: Throwable) { "" }
                            val hide = parseImmersive(dump)
                            if (hide != null && hide != vdBarImmersive) {
                                vdBarImmersive = hide
                                main.post { VDGuardActivity.instance?.setVdImmersive(hide) }
                            }
                        } finally {
                            barPollBusy = false
                        }
                    }.start()
                }
                vdBarHandler.postDelayed(this, 3000)
            }
        }
        vdBarHandler.postDelayed(r, 1500)
    }
    @Volatile private var barPollBusy = false
    private fun stopBarPoll() { vdBarHandler.removeCallbacksAndMessages(null) }

    // ===== v28.14：虚拟屏内应用退出监测（固定时间弹回主屏问题取证+弹窗） =====
    private val vdWatchHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var vdAppEverOnVd = false
    private var vdExitReported = false
    private var vdRelaunchCount = 0
    // v0.2.8c 会话代际守卫（修"点开即闪退/首次黑屏/胶囊无模糊"三合一根因）：
    // 监测线程是裸 Thread，removeCallbacks 终止不了已起飞的线程——旧会话的监测线程
    // 跑到新会话头上，拿着旧 vdAppEverOnVd=true 误判"应用已退出"→ 自动重拉/拆解
    // 与新会话竞态。一切监测动作必须先校验代际+displayId。
    @Volatile private var vdWatchGen = 0
    @Volatile private var vdSessionGen = 0
    @Volatile private var vdCamMovedOut = false
    @Volatile private var lastVdLaunchMs = 0L
    // v0.2.8k 自愈 v2：直启后距最后一次收到 VD 帧超过 8s → force-stop 重拉。
    // 实证（12-24 10:17 日志）：首启相机画完 splash（5帧）后渲染器冻住，帧流死绝；
    // 旧逻辑"连续两轮询无前进才开始计时"实际要 9~15s 才触发，用户等不到就退出。
    // 帧到达时打点（vdLastFrameAdvanceMs），触发精确 = 末帧 + 8s，不再依赖任务在位。
    @Volatile private var vdLastFrameAdvanceMs = 0L
    @Volatile private var vdStallHealCount = 0
    @Volatile private var vdDirectStartMs = 0L
    // v0.2.8n 帧侧看门狗：每帧重武装 1.5s 定时器——距末帧 1.5s 即精确重建（替代 3s 轮询+慢 dumpsys
    // 的不确定延迟）。仅武装于直启后 20s 窗口期（启动期冻结），后续停滞由轮询 8s 兜底。
    private val vdFrameWatchdogRun = Runnable {
        try {
            if (!vdActive || vdDirectStartMs <= 0 || vdStallHealCount >= 3 || vdLaunching) return@Runnable
            val now = android.os.SystemClock.elapsedRealtime()
            val since = now - vdLastFrameAdvanceMs
            if (since < 1400) { scheduleFrameWatchdog(); return@Runnable }
            if (now - vdDirectStartMs > 20000) return@Runnable
            vdStallHealCount++
            ErrorLog.warn("VD", "画面冻结自愈#$vdStallHealCount: 末帧距今${since}ms → 重建虚拟屏会话")
            vdLaunching = true
            Thread { startVdSessionInternal(fromRebuild = true) }.start()
        } catch (_: Throwable) {}
    }

    private fun scheduleFrameWatchdog() {
        main.removeCallbacks(vdFrameWatchdogRun)
        main.postDelayed(vdFrameWatchdogRun, 1500)
    }
    // v0.2.8k 烘焙链停滞看门狗：帧在流动但模糊底图停止更新（此前此类卡死只能靠探针沉默间接推断）
    @Volatile private var vdBlurArrived = 0L
    @Volatile private var vdBlurCheckpoint = -1L

    private fun startVdAppWatch() {
        vdWatchGen++
        val gen = vdWatchGen
        val disp = vdDisplayId
        val launchMs = android.os.SystemClock.elapsedRealtime()
        vdAppEverOnVd = false
        vdExitReported = false
        vdRelaunchCount = 0
        vdCamMovedOut = false
        vdLastFrameAdvanceMs = 0L
        vdDirectStartMs = 0L
        vdBlurCheckpoint = -1L
        val r = object : Runnable {
            override fun run() {
                if (gen != vdWatchGen || !vdActive || vdDisplayId <= 0 || vdDisplayId != disp) return
                Thread {
                    try {
                        val dump = ShellRunner.exec("dumpsys activity activities") ?: ""
                        // dumpsys 回来时可能已换会话——先校验再行动
                        if (gen != vdWatchGen || !vdActive || vdDisplayId != disp) return@Thread
                        val sec = Regex("Display #" + vdDisplayId + " .*?(?=\\nDisplay #|\\z)", RegexOption.DOT_MATCHES_ALL)
                            .find(dump)?.value ?: ""
                        // v0.2.8g 相机"长时间不操作→点击唤醒相机"窗口会跳回主屏覆盖用户界面：
                        // 检测到相机任务出现在主屏(display 0)顶部 → force-stop，随后由退出检测自动重拉回 VD
                        val sec0 = Regex("Display #0 .*?(?=\\nDisplay #|\\z)", RegexOption.DOT_MATCHES_ALL)
                            .find(dump)?.value ?: ""
                        val pkg0 = Regex("ActivityRecord\\{[^}]*\\}").find(sec0)?.value
                            ?.let { Regex("([\\w.]+)/(?:[\\w.$]+)").find(it)?.groupValues?.get(1) }
                        if (vdAppEverOnVd && pkg0 != null && pkg0 == vdAppPkg && vdAppPkg != packageName) {
                            ShellRunner.exec("am force-stop " + vdAppPkg)
                            ErrorLog.log("VD", "相机任务跳回主屏顶部→force-stop（防覆盖主屏，稍后自动重拉回VD）")
                            return@Thread
                        }
                        val hasTask = sec.contains("TaskRecord") || sec.contains("ActivityRecord")
                        // v0.2.8n 轮询自愈降级为长时兜底：启动期冻结由帧侧看门狗（1.5s 精确）负责，
                        // 这里只管会话中途长时间停滞（>10s），重建进行中(vdLaunching)不重入。
                        if (vdDirectStartMs > 0 && !vdLaunching && vdStallHealCount < 3) {
                            val sinceFrame = android.os.SystemClock.elapsedRealtime() - vdLastFrameAdvanceMs
                            if (sinceFrame > 10000) {
                                vdStallHealCount++
                                ErrorLog.warn("VD", "画面停滞自愈#$vdStallHealCount: 末帧距今${sinceFrame}ms → 重建虚拟屏会话")
                                vdLaunching = true
                                Thread { startVdSessionInternal(fromRebuild = true) }.start()
                                return@Thread
                            }
                        }
                        if (hasTask) {
                            // v0.2.8c 相机内启动其他应用：镜像本就跟随 VD 内容显示其他应用；
                            // 把相机任务移出虚拟屏（move-task 到主屏后台，不杀进程），腾清 VD 栈
                            val topRec = Regex("ActivityRecord\\{[^}]*\\}").find(sec)?.value
                            val topPkg = topRec?.let {
                                Regex("([\\w.]+)/(?:[\\w.$]+)").find(it)?.groupValues?.get(1)
                            }
                            if (!vdCamMovedOut && vdAppEverOnVd && topPkg != null && vdAppPkg != null &&
                                topPkg != vdAppPkg && topPkg != packageName && vdTaskId > 0) {
                                vdCamMovedOut = true
                                val back = ShellRunner.exec("am move-task $vdTaskId 0")
                                ErrorLog.log("VD", "相机启动了其他应用($topPkg)→相机任务移出虚拟屏 " +
                                    (if (back.isNotBlank()) "OK" else "命令失败"))
                                return@Thread
                            }
                            if (!vdAppEverOnVd) android.util.Log.i("GlassPanel", "VD应用在位: " + vdAppPkg)
                            vdAppEverOnVd = true
                            vdExitReported = false
                        } else if (vdAppEverOnVd && !vdExitReported) {
                            // v0.2.8c 启动宽限窗：会话建立后 6s 内的"退出"大概率是建屏/直启未完成，
                            // 直接忽略（旧逻辑此时误判→重拉→与真实启动竞态→黑屏/闪退）
                            if (android.os.SystemClock.elapsedRealtime() - launchMs < 6000) return@Thread
                            vdExitReported = true
                            android.util.Log.i("GlassPanel", "VD应用已退出虚拟屏 state=" + state)
                            val dbg = "虚拟屏内应用已退出\n\n" +
                                "虚拟屏 displayId=" + vdDisplayId + " app=" + vdAppPkg + " taskId=" + vdTaskId + "\n" +
                                "guard state=" + state + "\n" +
                                                                "全文 dumpsys 仍存在该屏: " + dump.contains("Display #" + vdDisplayId) + "\n" +
                                "（若此刻并无『拆解虚拟屏开始』日志，说明不是 guard 主动搬回，而是应用自行离开）\n\n" +
                                "---- 该屏 dumpsys 节选 ----\n" + sec.take(1200) +
                                "\n\n---- 应用日志 ----\n" + ErrorLog.dump()
                            // v0.2.4.12：Flyme 相机在虚拟屏失焦时自我退出→自动重拉兜底（≤2 次，5s 观察窗）
                            if (vdRelaunchCount < 2) {
                                vdRelaunchCount++
                                val pkg = vdAppPkg
                                android.util.Log.i("GlassPanel", "VD应用退出→自动重拉(第" + vdRelaunchCount + "次)")
                                Thread {
                                    try {
                                        // 代际校验：重拉执行时若已换会话/拆除，放弃（防止杀/拉竞态）
                                        if (gen != vdWatchGen || !vdActive || vdDisplayId != disp) return@Thread
                                        val out = ShellRunner.exec("cmd package resolve-activity --brief " + pkg) ?: ""
                                        val comp = out.trim().lines().lastOrNull { it.isNotBlank() }?.trim() ?: ""
                                        if (comp.contains("/")) {
                                            val out2 = ShellRunner.exec("am start --display " + vdDisplayId + " -n " + comp)
                                            android.util.Log.i("GlassPanel", "自动重拉 " + (if (out2.contains("Error")) "失败：" + out2.take(120) else "OK"))
                                        }
                                    } catch (_: Throwable) {}
                                }.start()
                                vdWatchHandler.postDelayed({
                                    Thread {
                                        try {
                                            if (gen != vdWatchGen || !vdActive || vdDisplayId != disp) return@Thread
                                            val dump2 = ShellRunner.exec("dumpsys activity activities") ?: ""
                                            val sec2 = Regex("Display #" + vdDisplayId + " .*?(?=\\nDisplay #|\\z)", RegexOption.DOT_MATCHES_ALL).find(dump2)?.value ?: ""
                                            if (sec2.contains("TaskRecord") || sec2.contains("ActivityRecord")) {
                                                vdExitReported = false; vdAppEverOnVd = true
                                            } else main.post { ErrorDebugActivity.show(dbg) }
                                        } catch (_: Throwable) {}
                                    }.start()
                                }, 5000)
                            } else main.post { ErrorDebugActivity.show(dbg) }
                        }
                    } catch (_: Throwable) {}
                }.start()
                vdWatchHandler.postDelayed(this, 3000)
            }
        }
        vdRelaunchCount = 0
        vdWatchHandler.postDelayed(r, 3000)
        android.util.Log.i("GlassPanel", "VD应用监测启动 displayId=" + vdDisplayId)
    }

    private fun stopVdAppWatch() { vdWatchGen++; vdWatchHandler.removeCallbacksAndMessages(null) }

    // v28.21：级联烘焙——270px 工作图高斯（≈79K 像素，10-25ms，latest-wins 锁延迟）→ 540px 双线性上采样；放大到视图尺寸由 GPU 完成。
    // v28.13-19 实证：本机 RenderEffect 三种层形态均输出 alpha=0（红块探针），GPU 层管线弃用。
    // v28.20 的 68px 被用户判质量不合格，升档至 1/4 屏宽。
    private val bakeBilinear = Paint(Paint.FILTER_BITMAP_FLAG)
    /**
     * v0.2.7 双层磨砂底图烘焙（虚拟屏玻璃专用，用户定案）：
     *  - 磨砂层：1/4 采样，只裁磨砂跨度（panel k 0..BLUR_CROP=0.52，含过渡区；
     *    剖面 hold=0.35/span end=0.50/span——模糊区只占面板上半，清晰区占下半）；
     *  - 原样拷贝层不在此烘焙——GPU 路径直接引用每帧硬件位图（setRawFrame），零拷贝；
     *  - 融合：着色器在磨砂半径 6.9px→0px 段（面板 k 0.46→0.499）把两层混合，
     *    色散偏移采样融合后内容 → 色散全高连续；
     *  - 节流：自适应烘焙周期（VD_BAKE_TARGET_MS=16ms≈60fps 磨砂区），latest-wins，不阻塞采集；
     *  - GPU 路径：烘焙源=采集线程当帧读回的小裁剪（延迟读回会撞生产者覆写）。
     */
    private fun bakeGlassBlur(soft: Bitmap, cropH: Int, y0: Int, span: Float = 1f): Bitmap? {
        val t0 = android.os.SystemClock.elapsedRealtime()
        return try {
            val dw = resources.displayMetrics.widthPixels
            // v0.2.8o 模糊强度=0（用户定案）：纯衍射色散模式——1:1 全分辨率拷贝源、
            // 不降采样、不做模糊，清晰区域铺满整个面板（调用方以面板全高为 baseH 交付）
            val sharpMode = prefs.blurRadiusDp <= 0.5f
            val w = if (sharpMode) dw else (dw / 4).coerceAtLeast(64)
            val h = (cropH * w / dw).coerceAtLeast(8)
            val work = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(work).drawBitmap(soft, android.graphics.Rect(0, y0, dw, (y0 + cropH).coerceAtMost(soft.height)),
                android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat()), bakeBilinear)
            if (!sharpMode) {
                val px = IntArray(w * h)
                work.getPixels(px, 0, w, 0, 0, w, h)
                // 模糊强度接上设置页滑块（原 R_MAX_REF=26 写死未接）：blurRadiusDp 即 1080 参考系
                // 下的最大模糊半径 px（默认 26≈原值，0=纯衍射）
                val rRef = prefs.blurRadiusDp.coerceIn(0f, 64f)
                val rMaxWork = rRef * (w / 1080f)
                GlassCore.progressiveGaussian(px, w, h, rMaxWork,
                    GlassCore.BLUR_HOLD / span, GlassCore.BLUR_END / span)
                work.setPixels(px, 0, w, 0, 0, w, h)
            }
            bakeCount++
            if (bakeCount <= 3 || bakeCount % 150 == 0)
                android.util.Log.i("GlassPanel", "磨砂烘焙" + (if (sharpMode) "(全清晰1:1)" else "") + " " +
                    (android.os.SystemClock.elapsedRealtime() - t0) + "ms " + w + "x" + h)
            work
        } catch (t: Throwable) {
            android.util.Log.w("GlassPanel", "磨砂烘焙异常: " + t.message)
            null
        }
    }

    /** 解析焦点窗口的状态栏请求：返回 null=信号不可用保持现状。现代信号 "Requested visible types"，老信号 mSystemUiVisibility */
    private fun parseImmersive(dump: String): Boolean? {
        if (dump.isBlank()) return null
        // 优先：InsetsController 现代信号（取最后一次出现≈最顶层窗口）
        val req = Regex("Requested visible types: ([^\n]*)").findAll(dump).lastOrNull()?.groupValues?.get(1)
        if (req != null) {
            val barsVisible = req.contains("statusBars()") || req.contains("navigationBars()")
            return !barsVisible
        }
        // 老信号：mSystemUiVisibility（全屏/隐藏导航/沉浸位）
        val v = Regex("mSystemUiVisibility=0x([0-9a-fA-F]+)").findAll(dump).lastOrNull()
            ?.groupValues?.get(1)?.toLongOrNull(16) ?: return null
        val fullscreen = (v and 0x4L) != 0L
        val hideNav = (v and 0x2L) != 0L
        val immersiveSticky = (v and 0x400L) != 0L
        return fullscreen || hideNav || immersiveSticky
    }

    private fun closeVdGuard() {
        try { VDGuardActivity.instance?.finishVd() } catch (_: Throwable) {}
        islandView = null
    }

    // ===== 供 VDGuardActivity 调用的桥 =====
    fun currentBlurAmount(): Float = prefs.blurAmount

    /** v0.2.8o 设置页滑块实时生效：重设手掌判定阈值（原仅武装时 configure 一次） */
    fun reconfigurePalm() {
        try { rawJudge.configure(prefs.sensitivity) } catch (_: Throwable) {}
    }

    fun isInverted(): Boolean = prefs.inverted
    fun screenH(): Int = screenHPx
    fun isEngaged(): Boolean = state == STATE_ENGAGED
    fun injectToVd(ev: android.view.MotionEvent): Boolean {
        if (!vdActive || vdDisplayId <= 0) return false
        return try {
            ShellRunner.remoteService()?.injectMotion(ev, vdDisplayId) ?: false
        } catch (t: Throwable) {
            ErrorLog.warn("VD", "触摸注入失败：" + (t.message ?: "?"))
            false
        }
    }
    fun onVdGuardClosed() {
        // v0.2.3.6：HOME 退出宿主 => 结束 VD 会话（独立业务，与守护状态无关）；守护若在武装则一并全量解除
        main.post {
            if (state != STATE_IDLE) {
                disarmAll()   // 守护在武装：全量解除（内含 VD 拆解）
            } else if (vdActive || vdLaunching || vdDisplayId > 0) {
                // 独立 VD 会话（守护未武装）：直接拆解
                Thread { teardownVirtualDisplay() }.start()
            }
            releaseProjection()
            GuardBus.notifyUi()
        }
    }

    /** v0.2.8c 用户主动退出宿主（返回手势/返回键；多任务/Home 走 onStop 不算）：
     *  1) 立即经 Shizuku 杀掉虚拟屏内应用进程（teardown 内 force-stop）——否则相机滞留
     *     虚拟屏后台，稍后自动释放时闪回前台（用户实测"退出很久之后闪入相机"）；
     *  2) 拆解虚拟屏会话；
     *  3) 宿主 Activity 不滞留后台，转换成 APP 主界面。 */
    fun onUserExitVd() {
        val pkg = vdAppPkg
        ErrorLog.log("VD", "用户主动退出宿主→杀掉 $pkg + 拆解会话 + 转APP主界面")
        if (vdActive || vdLaunching || vdDisplayId > 0) {
            Thread { teardownVirtualDisplay() }.start()
        }
        main.post {
            try {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            } catch (t: Throwable) {
                ErrorLog.err("VD", "退出宿主后转主界面失败", t)
            }
            // v0.2.8f：立即刷新主界面 FAB 工作状态（teardown 的空闲 stopSelf 有 1.2s 延迟）
            GuardBus.notifyUi()
        }
    }

    private fun captureBackdrop(onDone: (() -> Unit)? = null) {
        // v0.2.8o 关键修复：采集能力与虚拟屏开关解耦（用户定案：两套业务完全独立）。
        // 此前 vdOn 以"虚拟屏模式开关"为判据——开过一次 VD（virtualDisplayTouched=true）
        // 且开关关闭时，悬浮窗玻璃采集被整体误杀（日志"采集能力不可用"）。
        // 正确判据=shell 通道能力：screenrecord/screencap 均走 shell，与 VD 开关无关。
        //
        // v0.2.8o 永久INVISIBLE修复：恢复可见性的 lambda 执行时读到的捕获变量 hidden
        // 已被采集线程重置为 emptyList()（Kotlin 闭包按 Ref 捕获 var，执行期取值）→
        // 恢复成空操作 → 胶囊永久 INVISIBLE（rootVis=4 快照铁证）。
        // 修复=隐藏列表装进"盒子"在主线程当场赋值，恢复读盒子快照；另加 latch 保证
        // 隐藏确实生效后再截屏。onDone 回调让武装路径"截图完成后再挂胶囊"（挂载时
        // 底图已就绪，胶囊从未被隐藏过）。
        if (ShellRunner.channel != ShellRunner.Channel.SHIZUKU &&
            ShellRunner.channel != ShellRunner.Channel.ROOT) {
            main.post {
                islandView?.setGlassBackdrop(null, null)
                onDone?.invoke()
            }
            return
        }
        if (projection != null && prefs.realtimeBlur) {
            onDone?.invoke()  // v0.2.0 策略A：实时帧管线在跑，静态快照让位，直接进入回调
            return
        }
        // v0.2.8o 用户定案（本轮）：实时模糊开启时**禁用截屏兜底**（无论通道）——渲染失败=
        // 显性黑底样式（无静默退路/无拟态/无其他效果），"宁愿显示失败"。截屏仅在实时模糊
        // 关闭时使用（关闭态的样式用户后续给新需求）。胶囊先挂载（黑底），实时帧
        // 到达后由 applyLiveBackdrop 喂上玻璃。通道=NONE 时管线起不来 → 持续显性黑底。
        if (prefs.realtimeBlur) {
            ErrorLog.log("Guard", "实时模糊开启：跳过截屏兜底（渲染失败=显性黑底，等待实时帧）")
            main.post { onDone?.invoke() }
            return
        }
        Thread {
            val hiddenBox = arrayOf<List<View>>(emptyList())
            try {
                val path = "/data/local/tmp/guard_cap.png"
                // 隐藏自身悬浮窗（防止把流体云自己拍进底图）→ latch 确认生效 → 截图 → 恢复
                // 盒子快照：列表在主线程当场写入，恢复 lambda 只读盒子（不再依赖被重置的捕获变量）
                val hidLatch = java.util.concurrent.CountDownLatch(1)
                main.post {
                    val list = listOfNotNull(islandView, pillView)
                        .filter { it.visibility == android.view.View.VISIBLE }
                    list.forEach { it.visibility = android.view.View.INVISIBLE }
                    hiddenBox[0] = list
                    hidLatch.countDown()
                }
                hidLatch.await(600, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(120)  // 留一帧合成时间：确保隐藏后的画面确实上屏
                // shell 身份写入 /data/local/tmp（shell 可写），chmod 644 后应用可读
                ShellRunner.exec("screencap -p $path && chmod 644 $path")
                // 恢复可见性（读盒子快照，非捕获变量）
                main.post { hiddenBox[0].forEach { it.visibility = android.view.View.VISIBLE } }
                val raw = FileInputStream(path).use { BitmapFactory.decodeStream(it) }
                    ?: run {
                        ErrorLog.log("Guard", "背景抓取：解码失败")
                        main.post {
                            islandView?.setGlassBackdrop(null, null)
                            onDone?.invoke()
                        }
                        return@Thread
                    }
                val panelH = halfHeightPx.coerceIn(8, raw.height)
                val src = if (prefs.inverted) {
                    Bitmap.createBitmap(raw, 0, (raw.height - panelH).coerceAtLeast(0), raw.width, panelH)
                } else {
                    Bitmap.createBitmap(raw, 0, 0, raw.width, panelH)
                }
                val (blurBmp, rawBmp) = buildGlassBackdrop(src)
                // 胶囊液态玻璃：全屏归一化底图（窗口原点采样，已排除自身悬浮窗）
                val targetW = (resources.displayMetrics.widthPixels / blurScale).coerceAtLeast(32)
                val screenBmp = if (raw.width > targetW * 1.5f) {
                    val nh = (raw.height * targetW.toFloat() / raw.width).toInt().coerceAtLeast(8)
                    Bitmap.createScaledBitmap(raw, targetW, nh, true)
                } else {
                    raw.copy(raw.config ?: Bitmap.Config.ARGB_8888, false)
                }
                main.post {
                    // v0.2.8o：先 onDone（挂载胶囊）再应用底图——胶囊挂载即有玻璃，无需隐藏舞蹈
                    onDone?.invoke()
                    islandView?.setGlassBackdrop(blurBmp, rawBmp)
                    pillView?.setScreenGlass(
                        screenBmp, lpPill?.x ?: 0, lpPill?.y ?: 0,
                        resources.displayMetrics.widthPixels, screenHPx
                    )
                    // v0.2.8o 缓存面板底图：pull/engage 直接复用，跳过重新截图（防闪烁）
                    panelBlurCache?.recycle()
                    panelRawCache?.recycle()
                    pillScreenCache?.recycle()
                    panelBlurCache = blurBmp
                    panelRawCache = rawBmp
                    pillScreenCache = screenBmp
                }
                src.recycle()
                raw.recycle()
                ErrorLog.log("Guard", "背景抓取成功：面板+胶囊液态玻璃底图已应用（已排除自身悬浮窗）")
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "背景抓取失败", t)
                main.post {
                    hiddenBox[0].forEach { it.visibility = android.view.View.VISIBLE }
                    onDone?.invoke()
                }
            }
        }.start()
    }

    /**
     * 取消防误触：拦截层立即移除（触摸回归原生透传）；
     * 面板播放"收起动画"（胶囊形变 + 贝塞尔缓动）结束后再移除窗口、恢复流体云胶囊。
     */
    private fun disengage(reason: String = "手掌移开") {
        if (vdActive && VDGuardActivity.instance != null) {
            main.post {
                val act = VDGuardActivity.instance
                act?.removeHostIntercept()
                act?.collapseHostPanel((230 * density).toInt(), (56 * density).toInt())
            }
        }
        compositorBlurOff()
        if (state != STATE_ENGAGED) return
        state = STATE_ARMED
        GuardBus.guardState = GuardBus.STATE_ARMED
        val manager = wm
        detachWindow(interceptView)
        interceptView = null
        lpIntercept = null
        val iv = islandView
        islandView = null
        lpIsland = null
        if (iv != null) {
            animIsland = iv
            iv.collapse {
                if (!vdActive) detachWindow(iv)
                if (animIsland === iv) animIsland = null
                // 关键守卫：只有仍处于"武装待命"才恢复胶囊。
                // 若动画期间已离开相机（state=IDLE），绝不创建孤儿胶囊
                if (state == STATE_ARMED && !vdActive) showPill()
                // VD 模式回胶囊由函数头部 VD 分支处理（showHostPill），这里绝不创建悬浮窗
            }
        } else if (state == STATE_ARMED && !vdActive) {
            // VD 模式 islandView 恒为 null：此前无门控走到这里 → 每次解除都弹悬浮窗胶囊（与宿主控件干架）
            showPill()
        }
        streamActive = false
        prevScore = 0f
        pillPulling = false
        pillTouchDownSeen = false
        pillRouteBlockUntil = android.os.SystemClock.elapsedRealtime() + 600L
        lockoutUntil = System.currentTimeMillis() + LOCKOUT_MS
        ErrorLog.log("Guard", "防误触解除（$reason）")
        updateNotification()
        GuardBus.notifyUi()
    }

    // ---------------- 触摸事件入口（仅 ENGAGED 态可收到：拦截层只在生效中可触摸） ----------------

    private var recoverLogged = false

    fun onTouch(e: MotionEvent) {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            streamActive = true
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            streamActive = false
        }
        val sc = detector.score(e, density, (interceptView?.width ?: 0).toFloat())
        if (state == STATE_ENGAGED) {
            // 上滑退出改造：面积变小/全部抬起不再自动解除（唯一解除=边缘横条严格上滑）
            val collapsed = detector.collapsed(prevScore, sc)
            if (collapsed || !streamActive) {
                if (!recoverLogged) {
                    recoverLogged = true
                    ErrorLog.log("Guard", "覆盖恢复：等待边缘横条上滑退出（不自动解除）")
                }
            } else {
                recoverLogged = false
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

    /**
     * 拦截层：仅 ENGAGED 态可触摸（拦截）。
     * 边缘拉出退出（唯一解除方式）：起手必须落在小横条附近的判定区
     * （视觉条由 DynamicIslandView.drawExitBar 绘制在流体云底端边缘），
     * 方向=往面板锚定的屏幕边框方向拉：顶部模式严格上滑（推回顶缘）、
     * 反转模式（面板在底部）严格下滑（按出底缘）。
     * 纵向位移 > 55dp、横向 < 40dp、全程 < 700ms，震动反馈后解除防误触。
     * 取消动画无需跟手。
     */
    private inner class InterceptView(ctx: Context) : View(ctx) {
        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L
        private var gestureArmed = false
        private var fired = false

        /** 小横条屏幕坐标：流体云底端边缘（两种模式统一：面板窗口底缘 -7dp） */
        private fun barScreenY(): Float {
            val topY = if (prefs.inverted) screenHPx - halfHeightPx else 0
            return topY + halfHeightPx - 7f * density
        }

        private fun inBarZone(x: Float, y: Float): Boolean {
            val cx = resources.displayMetrics.widthPixels / 2f
            val halfW = 80f * density
            val barY = barScreenY()
            // 起手带：条上方 70dp ~ 条下方 45dp（反转下滑时手指从条上方起手向下划）
            return x >= cx - halfW && x <= cx + halfW &&
                y >= barY - 70f * density && y <= barY + 45f * density
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            onTouch(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    downAt = android.os.SystemClock.elapsedRealtime()
                    fired = false
                    gestureArmed = state == STATE_ENGAGED && inBarZone(e.rawX, e.rawY)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gestureArmed && !fired) {
                        // 方向=往锚定边框方向拉出：顶部模式上滑、反转模式下滑
                        val dy = (downY - e.rawY) * if (prefs.inverted) -1f else 1f
                        val dx = kotlin.math.abs(e.rawX - downX)
                        val dt = android.os.SystemClock.elapsedRealtime() - downAt
                        if (dy > 55f * density && dx < 40f * density && dt < 700) {
                            fired = true
                            try {
                                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                            } catch (_: Throwable) {
                            }
                            disengage("边缘横条严格上滑退出")
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> gestureArmed = false
            }
            return true
        }
    }

    // ---------------- 窗口参数 ----------------

    /** 添加窗口并登记；失败返回 false（不残留半初始化状态） */
    private fun attachWindow(v: View, lp: WindowManager.LayoutParams): Boolean {
        val manager = wm ?: return false
        return try {
            manager.addView(v, lp)
            attachedWindows.add(v)
            true
        } catch (t: Throwable) {
            ErrorLog.err("Guard", "添加窗口失败", t)
            false
        }
    }

    /** 移除窗口并注销（幂等） */
    private fun detachWindow(v: View?) {
        if (v == null) return
        try {
            wm?.removeView(v)
        } catch (_: Throwable) {
        }
        attachedWindows.remove(v)
    }

    private fun overlayLp(
        w: Int,
        h: Int,
        touchable: Boolean,
        blurBehind: Boolean = false,
        blurRadiusDp: Int = 56,
        opaque: Boolean = false
    ): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                (if (!touchable) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
            // v0.2.8o 面板终极不透明保证（用户多轮实测：任何 View 层兜底都会以某种方式
            // 失效透出取景器）：PixelFormat.OPAQUE——系统合成器强制该 surface 不透明，
            // 渲染内容缺失时显示 surface 初始色（黑），物理上不可能与底下内容混合。
            // 顶/底贴边面板的 34dp 圆角黑角落在状态栏/导航栏区域，视觉无感知。
            if (opaque) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT
        )
        if (blurBehind) {
            // 磨砂玻璃：模糊窗口"后面"的相机画面（Android 12+ 官方跨窗口模糊 API）。
            // 面板顶部 1/3 自绘为渐变透明，模糊背景透出 => "胶囊上半 1/3 渐变模糊"；
            // 设备若关闭模糊能力则静默降级为纯渐变，不影响布局。
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            lp.blurBehindRadius = (blurRadiusDp * density).toInt()
        }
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
        // exiting 中不再构建通知；若被 startForeground 强行走到这里，给一条空壳也无妨，
        // 因为 ACTION_EXIT 的收尾会 cancel(NOTIF_ID)

        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        // 原生通知操作按钮"停止"：完全退出 APP
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, GuardService::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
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
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    getString(R.string.notif_stop),
                    stopPi
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        if (exiting) return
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
        exiting = true
        try {
            notifManager.cancel(NOTIF_ID)
        } catch (_: Throwable) {
        }
        stopForegroundCompat()
        prefs.serviceWasRunning = false   // v0.2.3.10：优雅退出清除（被杀时不会执行 → 残留即取证信号）
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    companion object {
        const val ACTION_START = "com.cameratouchguard.app.action.START"
        const val ACTION_STOP = "com.cameratouchguard.app.action.STOP"
        const val ACTION_EXIT = "com.cameratouchguard.app.action.EXIT"
        const val ACTION_VD_LAUNCH = "com.cameratouchguard.app.action.VD_LAUNCH"
        const val ACTION_VD_REFRESH = "com.cameratouchguard.app.action.VD_REFRESH"
        const val ACTION_PROJECTION = "com.cameratouchguard.app.action.PROJECTION"
        const val ACTION_PROJECTION_STOP = "com.cameratouchguard.app.action.PROJECTION_STOP"
        /** v0.2.8o 苏库 shell 录屏管线开关（enable: Boolean extra） */
        const val ACTION_SHELL_LIVE = "com.cameratouchguard.app.action.SHELL_LIVE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "guard_channel"
        private const val NOTIF_ID = 1
        private const val LOCKOUT_MS = 900L  // 收回后冷却：防止松手瞬间触摸分数仍高导致立即重触发
        private const val HYST_MS = 1800L

        const val STATE_IDLE = 0
        const val STATE_ARMED = 1
        /** 实时投屏开关（停用：见 liveLogged 注释） */

        const val STATE_ENGAGED = 2

        @Volatile
        var instance: GuardService? = null

        fun refreshDetection() {
            instance?.fgManager?.refresh()
        }

        fun applyInvert() {
            instance?.applyInvertNow()
        }

        fun applySensorSensitivity() {
            instance?.reconfigureSensor()
        }
    }
}

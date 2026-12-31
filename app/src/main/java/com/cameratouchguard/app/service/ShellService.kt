package com.cameratouchguard.app.service

import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import com.cameratouchguard.app.service.IShellService
import com.cameratouchguard.app.service.IShellTouchCallback
import com.cameratouchguard.app.service.TouchContact
import java.io.File
import java.util.Locale

/**
 * Shizuku 服务进程内执行器（adb shell/root 身份），本地经 Binder 调用。
 *
 * 触摸数据流：getevent -l 读取 /dev/input/event*，协议 B 槽位解析，
 * 按 SYN_REPORT 帧回调活动触点（多指/压强/接触面积），供应用侧做手掌判定。
 * 事件行形如：/dev/input/event3: EV_ABS  ABS_MT_POSITION_X  0000012f（值为十六进制）
 */
class ShellService : IShellService.Stub() {

    @Volatile private var touchRun = false

    // ===== 虚拟显示器状态 =====
    @Volatile private var vdToken: IBinder? = null
    @Volatile private var vdFallback: android.hardware.display.VirtualDisplay? = null
    private val vdLock = Any()

    @Volatile private var touchCb: IShellTouchCallback? = null
    private var touchThread: Thread? = null
    @Volatile private var touchProc: Process? = null
    private var lastEmitAt = 0L
    @Volatile private var streamLines = 0L
    private var emittedFrames = 0L
    @Volatile private var badLines = 0L
    @Volatile private var firstLineSample = ""
    @Volatile private var secondLineSample = ""
    @Volatile private var inputDiag = ""

    // ===== 虚拟显示器：shell uid 调公开 API（scrcpy 3.x NewDisplayCapture 同款）=====
    // Android 15 移除了 SurfaceControl.createDisplay / DisplayManager 9 参隐藏重载；
    // shell uid 无悬浮窗 → 不受 Flyme "SHOW_WHEN_LOCKED_INSECURE" 注入影响，且可携带 TRUSTED。
    override fun createVirtualDisplay(name: String, w: Int, h: Int, dpi: Int, surface: Surface): String =
        synchronized(vdLock) {
            try {
                releaseVirtualDisplayInternal()
                val app = try {
                    Class.forName("android.app.ActivityThread")
                        .getDeclaredMethod("currentApplication").invoke(null) as? android.content.Context
                } catch (_: Throwable) { null }
                if (app == null) return@synchronized "err:UserService进程无Application（currentApplication为null）"
                val dm = app.getSystemService(android.content.Context.DISPLAY_SERVICE)
                        as android.hardware.display.DisplayManager
                // scrcpy NewDisplayCapture 标志位（注意：SUPPORTS_TOUCH=1<<6=64，TRUSTED=1<<10=1024）
                val fullFlags = 1 or 2 or 8 or 64 or 128 or // PUBLIC|PRESENTATION|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT
                    1024 or 2048 or 4096 or 8192 or 16384   // TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED|TOUCH_FEEDBACK_DISABLED|OWN_FOCUS
                // PUBLIC 无 OWN_CONTENT_ONLY = 屏幕共享型 → 需 ADD_MIRROR_DISPLAY（我们没有）。
                // 我们是独立内容屏（应用渲染在 VD 上），必须带 OWN_CONTENT_ONLY(1<<3=8)。
                // TRUSTED 需 CREATE_VIRTUAL_DISPLAY：shell 无则异常，放低档尝试。
                val OWN = 8
                val attempts = listOf(
                    "全量+OWN" to (fullFlags or OWN),
                    "PUBLIC|TOUCH|OWN" to ((1 or 64) or OWN),
                    "PUBLIC|TOUCH|OWN|TRUSTED" to ((1 or 64 or 1024) or OWN)
                )
                val diag = StringBuilder()
                for ((desc, flags) in attempts) {
                    try {
                        val vd = dm.createVirtualDisplay(name, w, h, dpi, surface, flags)
                        if (vd != null) {
                            vdFallback = vd
                            Log.i(TAG, "虚拟屏已创建(shell公开API, $desc) id=" + vd.display.displayId)
                            return@synchronized "id:" + vd.display.displayId
                        }
                    } catch (t: Throwable) {
                        diag.append(desc).append("=").append(t.javaClass.simpleName).append(":").append(t.message ?: "?").append(" | ")
                        Log.e(TAG, "建屏($desc)失败", t)
                    }
                }
                // 老系统最后回退：SurfaceControl.createDisplay（Android 15 前存在）
                try {
                    val cls = Class.forName("android.view.SurfaceControl")
                    val create = cls.getDeclaredMethod("createDisplay", String::class.java, Boolean::class.javaPrimitiveType)
                    create.isAccessible = true
                    val token = create.invoke(null, name, false) as IBinder
                    val setSurf = cls.getDeclaredMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
                    setSurf.isAccessible = true
                    setSurf.invoke(null, token, surface)
                    val setProj = cls.getDeclaredMethod(
                        "setDisplayProjection",
                        IBinder::class.java, Int::class.javaPrimitiveType, android.graphics.Rect::class.java, android.graphics.Rect::class.java
                    )
                    setProj.isAccessible = true
                    setProj.invoke(null, token, -1, android.graphics.Rect(0, 0, w, h), android.graphics.Rect(0, 0, w, h))
                    vdToken = token
                    Log.i(TAG, "虚拟屏已创建(SurfaceControl旧路径)")
                    return@synchronized "displayunknown:true"
                } catch (t: Throwable) {
                    Log.e(TAG, "SurfaceControl 回退也失败", t)
                }
                "err:shell全部尝试失败: " + diag.toString()
            } catch (t: Throwable) {
                Log.e(TAG, "createVirtualDisplay 异常", t)
                "err:" + t.javaClass.simpleName + ":" + (t.message ?: "?")
            }
        }

    override fun releaseVirtualDisplay(): Boolean = synchronized(vdLock) { releaseVirtualDisplayInternal() }

    private fun releaseVirtualDisplayInternal(): Boolean {
        val hadFallback = vdFallback != null
        val hadToken = vdToken != null
        try { vdFallback?.release() } catch (_: Throwable) {}
        vdFallback = null
        val token = vdToken ?: run {
            Log.i(TAG, "虚拟屏释放: 无持屏(兜底=$hadFallback token=$hadToken)")
            return false
        }
        return try {
            val cls = Class.forName("android.view.SurfaceControl")
            val destroy = cls.getDeclaredMethod("destroyDisplay", IBinder::class.java)
            destroy.isAccessible = true
            destroy.invoke(null, token)
            vdToken = null
            Log.i(TAG, "虚拟屏已释放(SurfaceControl旧路径)")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "releaseVirtualDisplay 失败", t)
            vdToken = null
            false
        }
    }

    // ===== 触摸注入：InputManager.injectInputEvent（隐藏，shell uid 持 INJECT_EVENTS）=====
    override fun injectMotion(ev: MotionEvent, displayId: Int): Boolean = try {
        val gi = InputManager::class.java.getDeclaredMethod("getInstance").invoke(null)
        val inject = gi.javaClass.getDeclaredMethod(
            "injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType
        )
        inject.isAccessible = true
        try {
            ev.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).also { it.isAccessible = true }
                .invoke(ev, displayId)
        } catch (_: Throwable) {
            // setDisplayId 不可用：事件仍注入到默认屏（镜像模式降级）
        }
        (inject.invoke(gi, ev, 0) as? Boolean) ?: false
    } catch (t: Throwable) {
        Log.e(TAG, "injectMotion 失败", t)
        false
    }

    override fun exec(cmd: String): String {
        return try {
            val p = RUNTIME.exec(arrayOf("sh", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            try { p.destroy() } catch (_: Throwable) {}
            out
        } catch (t: Throwable) {
            ""
        }
    }

    // ===== v0.2.8o shell 实时录屏：screenrecord 裸流经管道直供应用进程 =====
    private val screenLock = Any()
    private var screenStreamProc: Process? = null

    override fun openScreenStream(sizeW: Int, sizeH: Int, bitRateKbps: Int): ParcelFileDescriptor? =
        synchronized(screenLock) {
            // v0.2.8o 启动前清场（用户实测"重启 Shizuku 也不行"的根因）：上一会话的孤儿
            // screenrecord（引用丢失/进程死亡时被 init 收养）继续持镜像 display →
            // 新旧叠加 → SurfaceFlinger 多路合成 → 全局掉帧加重。特征=我们独有参数序。
            try {
                val pk = RUNTIME.exec(arrayOf("sh", "-c",
                    "pkill -f 'screenrecord --output-format=h26[4]' 2>/dev/null; echo K"))
                pk.waitFor(800, java.util.concurrent.TimeUnit.MILLISECONDS)
                try { pk.destroy() } catch (_: Throwable) {}
            } catch (_: Throwable) {}
            stopScreenStreamInternal()
            try {
                // v0.2.8o 关键修复：直启 screenrecord（不经 sh -c）——此前 p.destroy() 只杀 sh
                // 外壳，screenrecord 作为孤儿进程继续编码（180s），反复武装积累多个孤儿编码器
                // → 系统全局掉帧（开发者选项的 GPU 合成调试项会放大损害），杀 Shizuku 才恢复。
                // 直启后 destroy() 直接命中 screenrecord 本体；stderr 独立落盘供诊断。
                // v0.2.8o 决定性修复（用户日志：ClassCastException ProcessPipeOutputStream→
                // FileOutputStream）：ART 上 Process 管道流不能 cast，且 p.outputStream 是
                // 父进程写给子进程 stdin 的写端——方向从始至终就是错的（screenrecord 的
                // H.264 数据在其 stdout=p.inputStream）。改用文件中转：stdout→文件，
                // ShellService 打开只读 FD 经 binder 传给 app 侧尾随读取。
                val srOut = java.io.File("/data/local/tmp/ctg_sr.h264")
                try { srOut.delete() } catch (_: Throwable) {}
                val pb = ProcessBuilder(listOf(
                    "screenrecord", "--output-format=h264",
                    "--size", "${sizeW}x${sizeH}",
                    "--bit-rate", "${bitRateKbps}000",
                    "--time-limit", "180", "-"))
                pb.redirectOutput(srOut)
                pb.redirectError(java.io.File("/data/local/tmp/ctg_sr_err.txt"))
                val p = pb.start()
                screenStreamProc = p
                // 启动验证：1.2s 内文件出现且 >2KB（确认编码器真正起播），否则判失败
                var ok = false
                val t0 = android.os.SystemClock.elapsedRealtime()
                while (android.os.SystemClock.elapsedRealtime() - t0 < 1200) {
                    if (!p.isAlive) break
                    if (srOut.exists() && srOut.length() > 2048) { ok = true; break }
                    try { Thread.sleep(50) } catch (_: Throwable) {}
                }
                if (!ok) {
                    val alive = try { p.isAlive } catch (_: Throwable) { false }
                    Log.e(TAG, "screenrecord 1.2s 无编码输出 isAlive=$alive")
                    writeOpenErr("1.2s 无编码输出 isAlive=$alive (stderr见ctg_sr_err.txt)")
                    try { p.destroy() } catch (_: Throwable) {}
                    try { p.destroyForcibly() } catch (_: Throwable) {}
                    screenStreamProc = null
                    return null
                }
                Log.i(TAG, "screenrecord 流已启动 ${sizeW}x${sizeH}@${bitRateKbps}kbps（文件中转）")
                ParcelFileDescriptor.open(srOut, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (t: Throwable) {
                Log.e(TAG, "openScreenStream 失败", t)
                writeOpenErr("openScreenStream 异常: ${t.javaClass.simpleName}: ${t.message}")
                try { (screenStreamProc ?: return null).destroy() } catch (_: Throwable) {}
                screenStreamProc = null
                null
            }
        }

    override fun openScreenStreamV2(sizeW: Int, sizeH: Int, bitRateKbps: Int, cb: com.cameratouchguard.app.service.IShellStreamCallback?): Boolean =
        synchronized(screenLock) {
            // v0.2.8o binder 流回调版（用户要求弃用文件中转防存储增长）：直启 screenrecord，
            // 本服务线程读 p.inputStream（子进程 stdout，方向正确、无 cast），64KB 分块经
            // binder 回调回传 app 侧；读取线程阻塞式（stdout 管道自然限速=反压安全）。
            try {
                val pk = RUNTIME.exec(arrayOf("sh", "-c",
                    "pkill -f 'screenrecord --output-format=h26[4]' 2>/dev/null; echo K"))
                pk.waitFor(800, java.util.concurrent.TimeUnit.MILLISECONDS)
                try { pk.destroy() } catch (_: Throwable) {}
            } catch (_: Throwable) {}
            stopScreenStreamInternal()
            if (cb == null) return@synchronized false
            try {
                val pb = ProcessBuilder(listOf(
                    "screenrecord", "--output-format=h264",
                    "--size", "${sizeW}x${sizeH}",
                    "--bit-rate", "${bitRateKbps}000",
                    "--time-limit", "180", "-"))
                pb.redirectError(java.io.File("/data/local/tmp/ctg_sr_err.txt"))
                val p = pb.start()
                screenStreamProc = p
                val src = p.inputStream  // 子进程 stdout（H.264 裸流）——读取方向正确
                // 启动验证：1.2s 内 stdout 有首段字节（确认编码器起播），失败即判负
                var started = false
                val t0 = android.os.SystemClock.elapsedRealtime()
                val head = java.io.ByteArrayOutputStream()
                while (android.os.SystemClock.elapsedRealtime() - t0 < 1200) {
                    if (!p.isAlive) break
                    if (src.available() > 2048) { started = true; break }
                    try { Thread.sleep(50) } catch (_: Throwable) {}
                }
                if (!started) {
                    val alive = try { p.isAlive } catch (_: Throwable) { false }
                    writeOpenErr("1.2s stdout 无编码输出 isAlive=$alive (stderr见ctg_sr_err.txt)")
                    try { p.destroy() } catch (_: Throwable) {}
                    try { p.destroyForcibly() } catch (_: Throwable) {}
                    screenStreamProc = null
                    return@synchronized false
                }
                val pump = Thread {
                    val buf = ByteArray(64 * 1024)
                    try {
                        while (true) {
                            val n = src.read(buf)
                            if (n <= 0) break
                            cb.onData(java.util.Arrays.copyOfRange(buf, 0, n))
                        }
                        cb.onData(ByteArray(0))  // 流结束标记
                    } catch (_: Throwable) {
                        try { cb.onData(ByteArray(0)) } catch (_: Throwable) {}
                    }
                }
                pump.isDaemon = true
                pump.start()
                Log.i(TAG, "screenrecord 流已启动 ${sizeW}x${sizeH}@${bitRateKbps}kbps（binder流回调）")
                true
            } catch (t: Throwable) {
                Log.e(TAG, "openScreenStreamV2 失败", t)
                writeOpenErr("openScreenStreamV2 异常: ${t.javaClass.simpleName}: ${t.message}")
                try { (screenStreamProc ?: return@synchronized false).destroy() } catch (_: Throwable) {}
                screenStreamProc = null
                false
            }
        }

    override fun stopScreenStream() = synchronized(screenLock) { stopScreenStreamInternal() }

    /** v0.2.8o 启动失败原因落盘（ShellService 是独立进程，Log 用户抓不到——
     *  写 /data/local/tmp 供 app 侧 openScreenStream 返回 null 时回读打印） */
    private fun writeOpenErr(msg: String) {
        try {
            val p = RUNTIME.exec(arrayOf("sh", "-c",
                "echo '$msg' > /data/local/tmp/ctg_open_err.txt"))
            p.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS)
            try { p.destroy() } catch (_: Throwable) {}
        } catch (_: Throwable) {}
    }

    private fun stopScreenStreamInternal() {
        // v0.2.8o 强制终止链：destroy(SIGTERM) 可能被忙于编码的 screenrecord 忽略 →
        // 引用已置 null 后无从再杀 → 孤儿持镜像 display 直到 180s time-limit。
        // destroy → waitFor 验证 → destroyForcibly(SIGKILL) → 特征 pkill 兜底（杀引用丢失的孤儿）
        val p = screenStreamProc
        screenStreamProc = null
        if (p != null) {
            try { p.destroy() } catch (_: Throwable) {}
            try {
                if (!p.waitFor(400, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                    p.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            } catch (_: Throwable) {}
        }
        try {
            // h26[4] 技巧：正则匹配 h264 但不匹配命令行里的字面串 h26[4]，防 pkill 自杀式匹配 sh 宿主
            val pk = RUNTIME.exec(arrayOf("sh", "-c",
                "pkill -f 'screenrecord --output-format=h26[4]' 2>/dev/null; " +
                    "rm -f /data/local/tmp/ctg_sr.h264 2>/dev/null; echo K"))
            pk.waitFor(800, java.util.concurrent.TimeUnit.MILLISECONDS)
            try { pk.destroy() } catch (_: Throwable) {}
        } catch (_: Throwable) {}
    }

    override fun startTouchStream(cb: IShellTouchCallback?, screenW: Int, halfH: Int, inverted: Boolean) {
        touchCb = cb
        if (touchRun) return
        touchRun = true
        // 一次性诊断：/dev/input 下的触摸设备节点是否可见可读（结果经 streamStats 可见）
        Thread {
            try {
                val p = RUNTIME.exec(arrayOf("sh", "-c", "ls -l /dev/input/event* 2>&1 | head -4"))
                inputDiag = p.inputStream.bufferedReader().readText()
                    .take(160).replace('\n', ' ').replace('\r', ' ')
                try { p.destroy() } catch (_: Throwable) {}
            } catch (t: Throwable) {
                inputDiag = "diag异常:" + (t.message ?: "?")
            }
        }.start()

        val streamWorker = Thread {
            // 调用变体逐个尝试；裸调用（无任何参数）最优先——不依赖参数支持，永不触发 Usage。
            // 注意不要加 -t：时间戳前缀会破坏解析器的事件行匹配；-l 若再触发 Usage 会自动降级。
            val variants = listOf(
                "getevent /dev/input/event*",
                "getevent -l /dev/input/event*",
                "getevent"
            )
            while (touchRun) {
                var progressed = false
                for (variant in variants) {
                    if (!touchRun) break
                    val before = streamLines
                    val emittedBefore = emittedFrames
                    var p: Process? = null
                    try {
                        val pb = ProcessBuilder("sh", "-c", variant + " 2>&1")
                            .redirectErrorStream(true)
                        p = pb.start()
                        touchProc = p
                        val reader = p!!.inputStream.bufferedReader()
                        // 3.5s 内零输出 => 换下一个变体
                        val closer = Thread {
                            try {
                                Thread.sleep(3500)
                                if (emittedFrames <= emittedBefore) {
                                    Log.i(TAG, "变体无帧输出，换下一个: $variant")
                                    p?.destroy()
                                }
                            } catch (_: InterruptedException) {
                            }
                        }
                        closer.isDaemon = true
                        closer.start()
                        val slots = HashMap<Int, IntArray>(5)
                        reader.forEachLine { line ->
                            if (!touchRun) return@forEachLine
                            if (streamLines == 0L) {
                                firstLineSample = line.take(220)
                                Log.i(TAG, "getevent 首行样本: $line")
                            } else if (streamLines == 1L) {
                                secondLineSample = line.take(220)
                            }
                            streamLines++
                            val body = line.substringAfterLast(": ").trim()
                            val parts = body.split(" ").filter { it.isNotEmpty() }
                            if (parts.size < 3) return@forEachLine
                            val v = runCatching { parts[2].toInt(16) }.getOrElse {
                                if (badLines == 0L) Log.w(TAG, "无法解析的事件行: $line")
                                badLines++
                                return@forEachLine
                            }
                            // 兼容两种输出形式：
                            //   标注(-l): EV_ABS  ABS_MT_SLOT  00000000
                            //   原始(裸): 0003  0039  00000000（type/code/value 全十六进制）
                            val p0 = parts[0]
                            val p1 = parts[1]
                            fun slotArr(): IntArray = slots.getOrPut(touchCurSlot) { IntArray(5) }
                            if (p0 == "0003") {
                                // EV_ABS 原始形式（code 为十六进制数字）
                                when (runCatching { p1.toInt(16) }.getOrDefault(-1)) {
                                    0x39 -> touchCurSlot = v                    // ABS_MT_SLOT
                                    0x3a -> if (v < 0) slots.remove(touchCurSlot) else slotArr()[0] = v  // TRACKING_ID
                                    0x35 -> slotArr()[1] = v                    // POSITION_X
                                    0x36 -> slotArr()[2] = v                    // POSITION_Y
                                    0x3b -> slotArr()[3] = v                    // PRESSURE
                                    0x30 -> slotArr()[4] = v                    // TOUCH_MAJOR
                                }
                            } else if (p0 == "0000" && p1 == "0000") {
                                emitFrame(slots)                                // SYN_REPORT 原始形式
                            } else {
                                // EV_SYN/EV_KEY 等标注形式与标注 EV_ABS：按标签匹配
                                when (p1) {
                                    "ABS_MT_SLOT" -> touchCurSlot = v
                                    "ABS_MT_TRACKING_ID" -> if (v < 0) slots.remove(touchCurSlot) else slotArr()[0] = v
                                    "ABS_MT_POSITION_X" -> slotArr()[1] = v
                                    "ABS_MT_POSITION_Y" -> slotArr()[2] = v
                                    "ABS_MT_PRESSURE" -> slotArr()[3] = v
                                    "ABS_MT_TOUCH_MAJOR" -> slotArr()[4] = v
                                    "SYN_REPORT" -> emitFrame(slots)
                                }
                            }
                        }
                        try { closer.interrupt() } catch (_: Throwable) {}
                    } catch (t: Throwable) {
                        Log.w(TAG, "stream ended: ${t.message}")
                    } finally {
                        try { p?.destroy() } catch (_: Throwable) {}
                        touchProc = null
                    }
                    // 只有真正产生 SYN_REPORT 帧才算有效变体；Usage/能力头等垃圾行不算，
                    // 否则会把垃圾输出当"有效"导致紧循环刷屏、真正可用的变体永远轮不到
                    progressed = emittedFrames > emittedBefore
                    if (progressed) break // 该变体有效；若进程自然退出，外层循环会用同一列表重试
                }
                if (!progressed && touchRun) {
                    Log.w(TAG, "所有 getevent 变体均无输出")
                    try {
                        Thread.sleep(2500)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        touchThread = streamWorker
        streamWorker.start()
        Log.i(TAG, "touch stream started")
    }

    @Volatile private var touchCurSlot = -1

    private fun emitFrame(slots: HashMap<Int, IntArray>) {
        val cb = touchCb ?: return
        val now = System.currentTimeMillis()
        if (now - lastEmitAt < 16) return // 限流至 ~60fps
        lastEmitAt = now
        val list = ArrayList<TouchContact>(slots.size)
        for (arr in slots.values) {
            if (arr[0] >= 0) {
                val c = TouchContact()
                c.id = arr[0]; c.x = arr[1]; c.y = arr[2]
                c.pressure = arr[3]; c.major = arr[4]
                list.add(c)
            }
        }
        emittedFrames++
        if (emittedFrames % 300 == 1L) {
            Log.i(TAG, "emitFrame #${emittedFrames} contacts=${list.size} lines=$streamLines")
        }
        try {
            cb.onFrame(list.toTypedArray())
        } catch (t: Throwable) {
            Log.w(TAG, "onFrame failed: ${t.message}")
        }
    }

    override fun streamStats(): String =
        "lines=$streamLines emitted=$emittedFrames bad=$badLines touchRun=$touchRun " +
            "first=\"$firstLineSample\" second=\"$secondLineSample\" diag=\"$inputDiag\""


    override fun stopTouchStream() {
        touchRun = false
        touchCb = null
        try { touchProc?.destroy() } catch (_: Throwable) {}
        touchThread?.interrupt()
        touchThread = null
        Log.i(TAG, "touch stream stopped")
    }

    override fun exit() {
        stopTouchStream()
        System.exit(0)
    }

    companion object {
        private const val TAG = "CTGShellService"
        private val RUNTIME = Runtime.getRuntime()
    }
}

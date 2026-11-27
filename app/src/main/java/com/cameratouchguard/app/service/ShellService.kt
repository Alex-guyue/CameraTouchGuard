package com.cameratouchguard.app.service

import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.IBinder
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

    // ===== 虚拟显示器：SurfaceControl.createDisplay（隐藏静态 API，scrcpy 同款，shell uid 可用）=====
    override fun createVirtualDisplay(name: String, w: Int, h: Int, dpi: Int, surface: Surface): String =
        synchronized(vdLock) {
            try {
                releaseVirtualDisplayInternal()
                val cls = Class.forName("android.view.SurfaceControl")
                val create = cls.getDeclaredMethod("createDisplay", String::class.java, Boolean::class.javaPrimitiveType)
                create.isAccessible = true
                val token = create.invoke(null, name, false) as IBinder
                val setSurf = cls.getDeclaredMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
                setSurf.isAccessible = true
                setSurf.invoke(null, token, surface)
                // 投影：层叠区与显示区一致（1:1 全分辨率）
                val setProj = cls.getDeclaredMethod(
                    "setDisplayProjection",
                    IBinder::class.java, Int::class.javaPrimitiveType, Rect::class.java, Rect::class.java
                )
                setProj.isAccessible = true
                setProj.invoke(null, token, -1, Rect(0, 0, w, h), Rect(0, 0, w, h))
                vdToken = token
                val getId = try {
                    cls.getDeclaredMethod("getDisplayId", IBinder::class.java).also { it.isAccessible = true }
                } catch (_: Throwable) {
                    null
                }
                val id = (getId?.invoke(null, token) as? Int) ?: -1
                Log.i(TAG, "虚拟屏已创建(SurfaceControl) token=${token != null} id=$id")
                if (id > 0) "id:$id" else "displayunknown:${token != null}"
            } catch (t: Throwable) {
                Log.e(TAG, "SurfaceControl 建屏失败，尝试 DisplayManager 回退", t)
                vdToken = null
                try {
                    // 回退：ActivityThread.currentApplication() 上下文 + DisplayManager 隐藏重载
                    val at = Class.forName("android.app.ActivityThread")
                    val app = at.getDeclaredMethod("currentApplication").invoke(null) as? android.content.Context
                    if (app == null) return@synchronized "err:ActivityThread无Application"
                    val dm = app.getSystemService(android.content.Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
                    val flags = 1 or 16 or 32 or 512 // PUBLIC|OWN_FOCUS|SUPPORTS_TOUCH|TRUSTED
                    val m = dm.javaClass.getDeclaredMethod(
                        "createVirtualDisplay",
                        String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Surface::class.java,
                        android.hardware.display.VirtualDisplay.Callback::class.java,
                        android.os.Handler::class.java, String::class.java
                    )
                    m.isAccessible = true
                    val vdm = m.invoke(dm, name, w, h, dpi, flags, surface, null, null, name)
                            as android.hardware.display.VirtualDisplay
                    vdFallback = vdm
                    Log.i(TAG, "虚拟屏已创建(DisplayManager) id=${vdm.display.displayId}")
                    "id:" + vdm.display.displayId
                } catch (t2: Throwable) {
                    Log.e(TAG, "DisplayManager 建屏也失败", t2)
                    "err:" + t.javaClass.simpleName + ":" + (t.message ?: "?") + " | " +
                        t2.javaClass.simpleName + ":" + (t2.message ?: "?")
                }
            }
        }

    override fun releaseVirtualDisplay(): Boolean = synchronized(vdLock) { releaseVirtualDisplayInternal() }

    private fun releaseVirtualDisplayInternal(): Boolean {
        try { vdFallback?.release() } catch (_: Throwable) {}
        vdFallback = null
        val token = vdToken ?: return false
        return try {
            val cls = Class.forName("android.view.SurfaceControl")
            val destroy = cls.getDeclaredMethod("destroyDisplay", IBinder::class.java)
            destroy.isAccessible = true
            destroy.invoke(null, token)
            vdToken = null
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

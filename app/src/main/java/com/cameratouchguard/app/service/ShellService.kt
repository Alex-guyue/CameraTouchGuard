package com.cameratouchguard.app.service

import android.util.Log
import com.cameratouchguard.app.service.IShellService
import com.cameratouchguard.app.service.IShellTouchCallback
import com.cameratouchguard.app.service.TouchContact
import java.io.File
import java.util.Locale

/**
 * Shizuku 服务进程内执行器（adb shell/root 身份），本地经 Binder 调用。
 *
 * 触摸数据流：getevent -ql 读取 /dev/input/event*，协议 B 槽位解析，
 * 按 SYN_REPORT 帧回调活动触点（多指/压强/接触面积），供应用侧做手掌判定。
 * 事件行形如：/dev/input/event3: EV_ABS  ABS_MT_POSITION_X  0000012f（值为十六进制）
 */
class ShellService : IShellService.Stub() {

    @Volatile private var touchRun = false
    @Volatile private var touchCb: IShellTouchCallback? = null
    private var touchThread: Thread? = null
    @Volatile private var touchProc: Process? = null
    private var lastEmitAt = 0L
    @Volatile private var streamLines = 0L
    private var emittedFrames = 0L
    @Volatile private var badLines = 0L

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
        touchThread = Thread {
            while (touchRun) {
                var p: Process? = null
                try {
                    p = RUNTIME.exec(arrayOf("sh", "-c", "getevent -ql /dev/input/event*"))
                    touchProc = p
                    val reader = p!!.inputStream.bufferedReader()
                    val slots = HashMap<Int, IntArray>(5) // slot -> [id,x,y,pressure,major]
                    reader.forEachLine { line ->
                        if (!touchRun) return@forEachLine
                        if (streamLines == 0L) Log.i(TAG, "getevent 首行样本: $line")
                        streamLines++
                        val body = line.substringAfterLast(": ").trim()
                        val parts = body.split(" ").filter { it.isNotEmpty() }
                        if (parts.size < 3) return@forEachLine
                        val v = runCatching { parts[2].toInt(16) }.getOrElse {
                            if (badLines == 0L) Log.w(TAG, "无法解析的事件行: $line")
                            badLines++
                            return@forEachLine
                        }
                        when (parts[1]) {
                            "ABS_MT_SLOT" -> { /* 后续事件作用于该槽位 */ touchCurSlot = v }
                            "ABS_MT_TRACKING_ID" -> {
                                val s = touchCurSlot
                                if (v < 0) slots.remove(s) else slots.getOrPut(s) { IntArray(5) }[0] = v
                            }
                            "ABS_MT_POSITION_X" -> slots.getOrPut(touchCurSlot) { IntArray(5) }[1] = v
                            "ABS_MT_POSITION_Y" -> slots.getOrPut(touchCurSlot) { IntArray(5) }[2] = v
                            "ABS_MT_PRESSURE" -> slots.getOrPut(touchCurSlot) { IntArray(5) }[3] = v
                            "ABS_MT_TOUCH_MAJOR" -> slots.getOrPut(touchCurSlot) { IntArray(5) }[4] = v
                            "SYN_REPORT" -> emitFrame(slots)
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "getevent stream ended: ${t.message}")
                } finally {
                    try { p?.destroy() } catch (_: Throwable) {}
                    touchProc = null
                }
                if (touchRun) {
                    try { Thread.sleep(2000) } catch (_: InterruptedException) {}
                }
            }
        }.also { it.start() }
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
        "lines=$streamLines emitted=$emittedFrames bad=$badLines touchRun=$touchRun cb=${touchCb != null}"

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

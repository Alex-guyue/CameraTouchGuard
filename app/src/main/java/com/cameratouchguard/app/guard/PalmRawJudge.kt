package com.cameratouchguard.app.guard

import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.service.TouchContact

/**
 * 原始触摸流手掌判定（getevent 数据，与悬浮窗触摸无关，全半屏生效）：
 *  - 3 个及以上触点 => 立即手掌
 *  - 双指：跨度大或压强之和异常高，持续 200ms => 手掌
 *  - 单指：重压（>=90% 运行峰值）持续 600ms => 手掌（保留重压触发能力）
 *  - 解除：触点清空持续 400ms
 *
 * pressure 量纲因设备而异 => 用运行峰值 EMA 归一化（前 5 帧只采样不判定）。
 */
class PalmRawJudge {

    private var maxPressureEma = 80f
    private var frames = 0

    private var heavySince = 0L
    private var wideSince = 0L
    private var lastPalm = false
    private var emptySince = 0L
    private var lastFeed = 0L

    /** 输入已裁剪到防护半屏区域的触点 => 是否手掌覆盖 */
    fun feed(
        contacts: List<TouchContact>,
        screenW: Float,
        halfH: Float,
        now: Long
    ): Boolean {
        if (now - lastFeed < 28) return lastPalm // 限流 ~35fps
        lastFeed = now
        val n = contacts.size
        frames++

        var maxP = 0
        var sumP = 0
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE
        var maxY = Int.MIN_VALUE
        for (c in contacts) {
            if (c.pressure > maxP) maxP = c.pressure
            sumP += c.pressure
            if (c.x < minX) minX = c.x
            if (c.x > maxX) maxX = c.x
            if (c.y < minY) minY = c.y
            if (c.y > maxY) maxY = c.y
        }
        if (maxP > 0 && frames > 5) {
            // 峰值 EMA 只上浮不下沉，避免手掌大压强把基线抬高后普通触摸判不出来
            val capped = maxP.coerceAtMost((maxPressureEma * 1.6f).toInt())
            maxPressureEma = 0.9f * maxPressureEma + 0.1f * capped
        }
        val pressureNorm = if (maxPressureEma > 1f) sumP / (2.2f * maxPressureEma) else 0f
        val spanX = if (n >= 2 && maxX >= minX) (maxX - minX) / screenW else 0f
        val spanY = if (n >= 2 && maxY >= minY) (maxY - minY) / halfH else 0f

        var palm = lastPalm
        when {
            n >= 3 -> palm = true

            n == 2 -> {
                val wide = spanX >= 0.30f || spanY >= 0.45f
                val heavy = pressureNorm >= 0.85f
                if (wide) {
                    if (wideSince == 0L) wideSince = now
                } else wideSince = 0L
                if (heavy) {
                    if (heavySince == 0L) heavySince = now
                } else heavySince = 0L
                if ((wide && now - wideSince >= 200) ||
                    (heavy && now - heavySince >= 200)
                ) palm = true
            }

            n == 1 -> {
                val pn = if (maxPressureEma > 1f) maxP / maxPressureEma else 0f
                if (pn >= 0.9f) {
                    if (heavySince == 0L) heavySince = now
                } else heavySince = 0L
                if (heavySince != 0L && now - heavySince >= 600) palm = true
            }
        }

        if (n == 0) {
            if (emptySince == 0L) emptySince = now
            if (palm && now - emptySince >= 400) palm = false
        } else {
            emptySince = 0L
        }

        if (palm != lastPalm) {
            ErrorLog.log(
                "Raw",
                "原始流判定: 手掌=$palm n=$n pNorm=${"%.2f".format(pressureNorm)} spanX=${"%.2f".format(spanX)}"
            )
        }
        lastPalm = palm
        if (!palm) {
            wideSince = 0L
            heavySince = 0L
        }
        return palm
    }

    fun reset() {
        lastPalm = false
        emptySince = 0L
        wideSince = 0L
        heavySince = 0L
        frames = 0
    }
}

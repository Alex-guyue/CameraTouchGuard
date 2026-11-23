package com.cameratouchguard.app.guard

import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.service.TouchContact

/**
 * 原始触摸流手掌判定（getevent 数据，与悬浮窗无关，全半屏生效）：
 *  - 3 个及以上触点持续 120ms => 手掌（相机捏合缩放最多 2 指，不会冲突）
 *  - 单指刻意重压（>=90% 运行峰值）持续 900ms => 手掌（保留重压触发能力）
 *  - 解除：触点清空持续 400ms
 *
 * 刻意不做双指宽跨度规则：与相机捏合变焦手势冲突，误报率高。
 * pressure 量纲因设备而异 => 用运行峰值 EMA 归一化（前 5 帧只采样不判定）。
 */
class PalmRawJudge {

    private var maxPressureEma = 80f
    private var frames = 0

    private var heavySince = 0L
    private var tripleSince = 0L
    private var lastPalm = false
    private var emptySince = 0L
    private var lastFeed = 0L

    /** 输入已裁剪到防护半屏区域的触点 => 是否手掌覆盖 */
    fun feed(contacts: List<TouchContact>, now: Long): Boolean {
        if (now - lastFeed < 28) return lastPalm // 限流 ~35fps
        lastFeed = now
        val n = contacts.size
        frames++

        var maxP = 0
        var sumP = 0
        for (c in contacts) {
            if (c.pressure > maxP) maxP = c.pressure
            sumP += c.pressure
        }
        if (maxP > 0 && frames > 5) {
            // 峰值 EMA 只上浮不下沉，避免手掌大压强抬高基线后普通触摸判不出来
            val capped = maxP.coerceAtMost((maxPressureEma * 1.6f).toInt())
            maxPressureEma = 0.9f * maxPressureEma + 0.1f * capped
        }
        val pressureNorm = if (maxPressureEma > 1f) sumP / (2.2f * maxPressureEma) else 0f
        val singleNorm = if (maxPressureEma > 1f) maxP / maxPressureEma else 0f

        var palm = lastPalm
        when {
            n >= 3 -> {
                if (tripleSince == 0L) tripleSince = now
                if (now - tripleSince >= 120) palm = true
            }

            n == 1 -> {
                if (singleNorm >= 0.9f) {
                    if (heavySince == 0L) heavySince = now
                } else heavySince = 0L
                if (heavySince != 0L && now - heavySince >= 900) palm = true
            }
        }
        if (n < 3) tripleSince = 0L

        if (n == 0) {
            if (emptySince == 0L) emptySince = now
            if (palm && now - emptySince >= 400) palm = false
        } else {
            emptySince = 0L
        }

        if (palm != lastPalm) {
            ErrorLog.log(
                "Raw",
                "原始流判定: 手掌=$palm n=$n pNorm=${"%.2f".format(pressureNorm)}"
            )
        }
        lastPalm = palm
        if (!palm) heavySince = 0L
        return palm
    }

    fun reset() {
        lastPalm = false
        emptySince = 0L
        heavySince = 0L
        tripleSince = 0L
        frames = 0
    }
}

package com.cameratouchguard.app.guard

import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.service.TouchContact
import kotlin.math.hypot

/**
 * 原始触摸流手掌判定 v2（getevent 数据，与悬浮窗无关，全半屏生效）。
 *
 * 触发条件（满足其一，均带持续时长防瞬时噪声）：
 *  R1: 3 个及以上触点持续 tripleMs        —— 手掌必然多指，设备无关
 *  R2: 2 指静止且水平跨度宽 持续 twoMs     —— 手掌被驱动合并为双触点时；
 *                                            "静止"用于排除捏合变焦（捏合手指持续移动）
 *  R3: 单指"接触尺寸"超基线 持续 singleMs —— 手掌/大面积单点触控；
 *                                            尺寸取 压强 与 接触面积(TOUCH_MAJOR) 中较强信号
 *
 * 压强/面积量纲因设备而异 => 用运行峰值 EMA 自动校准（前 6 帧只采样不判定）。
 * 任何高于基线的新值会立刻抬高比值，所以手掌第一次压上来就能命中，无需预先训练。
 */
class PalmRawJudge {

    // 运行基线（自动校准）
    private var maxPressureEma = 80f
    private var maxMajorEma = 30f
    private var frames = 0

    // 阈值参数（随灵敏度缩放，configure() 设置）
    private var tripleMs = 120L
    private var singleMs = 900L
    private var twoMs = 600L
    private var heavyTh = 0.9f
    private var releaseMs = 400L

    // 帧间移动（区分静止双指与捏合变焦）
    private var lastPositions: Map<Int, Pair<Int, Int>> = emptyMap()

    // 持续计时
    private var tripleSince = 0L
    private var heavySince = 0L
    private var twoSince = 0L
    private var lastPalm = false
    private var emptySince = 0L
    private var lastFeed = 0L

    /** 灵敏度（prefs.sensitivity，典型 0.10~0.50）映射到各阈值 */
    fun configure(sensitivity: Float) {
        val t = ((sensitivity - 0.10f) / 0.40f).coerceIn(0f, 1f)
        tripleMs = (200 - 120 * t).toLong()      // 200ms(低) → 80ms(高)
        singleMs = (1400 - 900 * t).toLong()     // 1400ms → 500ms
        heavyTh = 1.0f - 0.25f * t               // 1.0 → 0.75
        releaseMs = (500 - 200 * t).toLong()     // 500ms → 300ms
        ErrorLog.log(
            "Raw",
            "参数(灵敏度=$sensitivity): triple=${tripleMs}ms single=${singleMs}ms two=${twoMs}ms heavy=$heavyTh release=${releaseMs}ms"
        )
    }

    /** 输入已裁剪到防护半屏区域的触点 => 是否手掌覆盖 */
    fun feed(contacts: List<TouchContact>, screenW: Float, now: Long): Boolean {
        if (now - lastFeed < 28) return lastPalm // 限流 ~35fps
        lastFeed = now
        val n = contacts.size
        frames++

        var maxP = 0
        var maxM = 0
        for (c in contacts) {
            if (c.pressure > maxP) maxP = c.pressure
            if (c.major > maxM) maxM = c.major
        }
        if (frames > 6 && (maxP > 0 || maxM > 0)) {
            val capP = maxP.coerceAtMost((maxPressureEma * 1.6f).toInt())
            val capM = maxM.coerceAtMost((maxMajorEma * 1.6f).toInt())
            maxPressureEma = 0.9f * maxPressureEma + 0.1f * capP
            maxMajorEma = 0.9f * maxMajorEma + 0.1f * capM
        }
        val pNorm = if (maxPressureEma > 1f) maxP / maxPressureEma else 0f
        val mNorm = if (maxMajorEma > 1f) maxM / maxMajorEma else 0f
        val sizeNorm = maxOf(pNorm, mNorm) // 取压强/面积中较强的信号

        // 帧间移动量（平均每指），用于 R2 的"静止"判定
        var move = 0f
        for (c in contacts) {
            val last = lastPositions[c.id]
            if (last != null) {
                move += hypot(
                    (c.x - last.first).toDouble(),
                    (c.y - last.second).toDouble()
                ).toFloat()
            }
        }
        val avgMove = if (n > 0) move / n else 0f
        lastPositions = contacts.associate { it.id to (it.x to it.y) }
        val static = avgMove < screenW * 0.01f

        val spanX = if (n >= 2 && contacts.size >= 2) {
            val minX = contacts.minOf { it.x }
            val maxX = contacts.maxOf { it.x }
            (maxX - minX) / screenW
        } else 0f

        var palm = lastPalm
        when {
            n >= 3 -> {
                if (tripleSince == 0L) tripleSince = now
                if (now - tripleSince >= tripleMs) palm = true
            }

            n == 2 -> {
                val cond = spanX >= 0.35f && static
                if (cond) {
                    if (twoSince == 0L) twoSince = now
                } else twoSince = 0L
                if (twoSince != 0L && now - twoSince >= twoMs) palm = true
            }

            n == 1 -> {
                if (sizeNorm >= heavyTh) {
                    if (heavySince == 0L) heavySince = now
                } else heavySince = 0L
                if (heavySince != 0L && now - heavySince >= singleMs) palm = true
            }
        }
        if (n < 3) tripleSince = 0L
        if (n < 2) twoSince = 0L

        if (n == 0) {
            if (emptySince == 0L) emptySince = now
            if (palm && now - emptySince >= releaseMs) palm = false
        } else {
            emptySince = 0L
        }

        if (palm != lastPalm) {
            ErrorLog.log(
                "Raw",
                "原始流判定: 手掌=$palm n=$n sizeNorm=${"%.2f".format(sizeNorm)} spanX=${"%.2f".format(spanX)} " +
                    "pNorm=${"%.2f".format(pNorm)} mNorm=${"%.2f".format(mNorm)} 静止=$static"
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
        twoSince = 0L
        lastPositions = emptyMap()
        frames = 0
    }
}

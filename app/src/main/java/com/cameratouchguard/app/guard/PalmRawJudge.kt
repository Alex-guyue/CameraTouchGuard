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
 *
 * v2.1：灵敏度滑块改为"全范围映射"——从极保守（几乎只有标准多指手势触发）
 * 到极激进（手掌一搭即触发），拉满全行程，保证滑块调整有真实手感：
 *  - 触发时长 320→70ms、900→300ms、1800→300ms 三路同时缩放
 *  - 双指跨度阈值 45%→23% 屏宽；高灵敏时不再要求"静止"（防捏合误报由时长兜底）
 *  - 新增 R2b：双指均为大触点时走更短时长（手掌边缘合并触点的典型形态）
 */
class PalmRawJudge {

    // 运行基线（自动校准）
    private var maxPressureEma = 80f
    private var maxMajorEma = 30f
    private var frames = 0

    // 阈值参数（随灵敏度全范围映射，configure() 设置）
    private var tripleMs = 200L
    private var singleMs = 1400L
    private var twoMs = 900L
    private var heavyTh = 1.0f
    private var releaseMs = 500L
    private var twoSpan = 0.45f
    private var requireStatic = true
    private var twoLargeMs = 450L

    // 帧间移动（区分静止双指与捏合变焦）
    private var lastPositions: Map<Int, Pair<Int, Int>> = emptyMap()

    // 持续计时
    private var tripleSince = 0L
    private var heavySince = 0L
    private var twoSince = 0L
    private var lastPalm = false
    private var emptySince = 0L
    private var lastFeed = 0L

    /** 灵敏度（prefs.sensitivity 0.05~0.60）全范围映射到各阈值 */
    // v0.2.8o 去重：滑块拖动时高频 configure，值未变直接跳过（防日志刷屏）
    @Volatile private var lastSens = -1f
    fun configure(sensitivity: Float) {
        if (lastSens == sensitivity) return
        lastSens = sensitivity
        val t = ((sensitivity - 0.05f) / 0.55f).coerceIn(0f, 1f)
        tripleMs = (320 - 250 * t).toLong()          // 320ms(低) → 70ms(高)
        singleMs = (1800 - 1500 * t).toLong()        // 1800ms → 300ms
        heavyTh = 1.15f - 0.55f * t                  // 1.15(几乎不触发) → 0.60
        releaseMs = (550 - 250 * t).toLong()         // 550ms → 300ms
        twoMs = (900 - 600 * t).toLong()             // 900ms → 300ms
        twoSpan = 0.45f - 0.22f * t                  // 跨度阈值 45%屏宽 → 23%
        requireStatic = t < 0.75f                    // 高灵敏时不再要求静止
        twoLargeMs = (450 - 250 * t).toLong()        // 双大触点加速路径
        ErrorLog.log(
            "Raw",
            "参数(灵敏度=$sensitivity t=$t): triple=${tripleMs}ms single=${singleMs}ms " +
                "two=${twoMs}ms twoLarge=${twoLargeMs}ms heavy=$heavyTh release=${releaseMs}ms " +
                "span=$twoSpan static=$requireStatic"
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

        // 大触点计数（手掌边缘被合并成 1~2 个大触点时的典型形态）
        var nLarge = 0
        for (c in contacts) {
            val pn = if (maxPressureEma > 1f) c.pressure / maxPressureEma else 0f
            val mn = if (maxMajorEma > 1f) c.major / maxMajorEma else 0f
            if (maxOf(pn, mn) >= heavyTh * 0.75f) nLarge++
        }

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
                // 宽跨度(不强制静止) 或 双大触点宽跨度
                val cond = (spanX >= twoSpan && (static || !requireStatic)) ||
                    (nLarge >= 2 && spanX >= twoSpan * 0.7f)
                val dur = if (nLarge >= 2) twoLargeMs else twoMs
                if (cond) {
                    if (twoSince == 0L) twoSince = now
                } else twoSince = 0L
                if (twoSince != 0L && now - twoSince >= dur) palm = true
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
                "原始流判定: 手掌=$palm n=$n nLarge=$nLarge sizeNorm=${"%.2f".format(sizeNorm)} " +
                    "spanX=${"%.2f".format(spanX)} pNorm=${"%.2f".format(pNorm)} " +
                    "mNorm=${"%.2f".format(mNorm)} 静止=$static"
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

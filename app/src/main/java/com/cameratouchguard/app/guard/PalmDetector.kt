package com.cameratouchguard.app.guard

import android.view.MotionEvent
import com.cameratouchguard.app.Prefs

/**
 * 手掌判定器（多信号融合）：
 *  - contactMax：最大单点接触分 = max(归一化面积 size, touchMajor/280dp)
 *  - 3 个及以上指针几乎必为手掌（相机内 2 指属正常捏合缩放）
 *  - 双指且两个触点都很大（手掌边缘+手指）、双指横向跨度大、压强之和异常高 => 手掌
 *  - 评分 >= 灵敏度阈值 => 手掌覆盖
 *
 * 单指正常点按：小触点 + 低压强和 => 评分低，不会误触发；
 * 单指重压：contactMax / 压强评分仍可触达阈值（保留原"按压力度"能力）。
 */
class PalmDetector(private val prefs: Prefs) {

    fun score(e: MotionEvent, density: Float, viewWidth: Float): Float {
        val n = e.pointerCount
        var contactMax = 0f
        var contactSum = 0f
        var pressureSum = 0f
        var contactsLarge = 0
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        for (i in 0 until n) {
            val sizeNorm = e.getSize(i)
            val majorNorm = e.getTouchMajor(i) / (280f * density)
            val contact = if (sizeNorm > majorNorm) sizeNorm else majorNorm
            if (contact > contactMax) contactMax = contact
            if (contact >= 0.22f) contactsLarge++
            contactSum += contact
            pressureSum += e.getPressure(i)
            val x = e.getX(i)
            if (x < minX) minX = x
            if (x > maxX) maxX = x
        }
        val spanX = if (n >= 2 && maxX > minX && viewWidth > 0f) {
            (maxX - minX) / viewWidth
        } else 0f

        if (n >= 3) return 1.2f // 多指覆盖兜底：捏合缩放最多 2 指

        var score = contactMax
        if (n == 2) {
            // 双指且两个触点都很大 => 手掌边缘+手指
            if (contactsLarge == 2) score = maxOf(score, 0.9f)
            // 双指接触面之和异常大（捏合缩放两指约 0.1~0.3）
            if (contactSum >= 0.45f) score = maxOf(score, 0.85f)
            // 双指跨度大且至少一个大触点 => 整只手掌平放
            if (spanX >= 0.28f && contactsLarge >= 1) score = maxOf(score, 0.8f)
            // 压强之和异常高（每指上限 1.0）
            if (pressureSum >= 2.0f) score = maxOf(score, 0.9f)
        } else if (spanX >= 0.30f && contactsLarge >= 1) {
            score = maxOf(score, 0.8f)
        }
        return score
    }

    fun isPalm(e: MotionEvent, density: Float, viewWidth: Float): Boolean =
        score(e, density, viewWidth) >= prefs.sensitivity

    /** 面积瞬间变小判定：上一时刻达到阈值，当前跌破阈值的 55% */
    fun collapsed(prevScore: Float, curScore: Float): Boolean =
        prevScore >= prefs.sensitivity && curScore < prefs.sensitivity * 0.55f
}

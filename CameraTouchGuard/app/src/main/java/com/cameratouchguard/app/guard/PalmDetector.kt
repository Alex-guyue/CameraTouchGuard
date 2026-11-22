package com.cameratouchguard.app.guard

import android.view.MotionEvent
import com.cameratouchguard.app.Prefs

/**
 * 手掌判定器：
 *  - 逐触点计算评分 = max(归一化触点面积 size, touchMajor 折算分)
 *  - 指针数量 >= 4 时直接视为手掌（多点覆盖兜底）
 *  - 评分 >= 灵敏度阈值 => 手掌覆盖
 *
 * MotionEvent.size 为 0~1 的归一化面积；touchMajor 为像素级接触椭圆长轴，
 * 除以 300dp 归一后与 size 同一量纲（手掌约 0.25~0.5，手指约 0.05~0.15）。
 */
class PalmDetector(private val prefs: Prefs) {

    fun score(e: MotionEvent, density: Float): Float {
        var max = 0f
        for (i in 0 until e.pointerCount) {
            val sizeNorm = e.getSize(i)
            val majorNorm = e.getTouchMajor(i) / (300f * density)
            val v = if (sizeNorm > majorNorm) sizeNorm else majorNorm
            if (v > max) max = v
        }
        if (e.pointerCount >= 4) {
            if (max < 1f) max = 1f
        }
        return max
    }

    fun isPalm(e: MotionEvent, density: Float): Boolean =
        score(e, density) >= prefs.sensitivity

    /** 面积瞬间变小判定：上一时刻达到阈值，当前跌破阈值的 55% */
    fun collapsed(prevScore: Float, curScore: Float): Boolean =
        prevScore >= prefs.sensitivity && curScore < prefs.sensitivity * 0.55f
}

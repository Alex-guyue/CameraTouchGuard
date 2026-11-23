package com.cameratouchguard.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View

/**
 * 磨砂模糊帽（Twitter/X 顶栏式）：
 * 独立小窗口的视图内容，窗口带 FLAG_BLUR_BEHIND + blurBehindRadius——
 * 模糊由 SurfaceFlinger 在合成器侧完成（Android 12+ 跨窗口模糊 API，最佳性能实践：
 * 不占用应用 GPU/不截图，纯合成器特效）。窗口尺寸恰好 = 面板顶部 1/3 帽区。
 *
 * 本视图只画一层"屏幕边缘侧较深 -> 接缝侧全透明"的暗色渐变罩：
 * 模糊后的相机画面从罩下透出 => "上半 1/3 渐变模糊，边缘逐渐透明，对接不透明滑块"。
 * 设备若在系统层关闭了跨窗口模糊（部分 ROM 默认关），则只剩渐变罩，布局不受影响。
 */
class BlurCapView(context: Context) : View(context) {

    var opacity = 0.72f
    var bottomAnchored = false

    private var progress = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 展开进度（由流体云容器同步）：同时控制整层淡入淡出 */
    fun setProgress(p: Float) {
        progress = p
        alpha = ((p - 0.30f) / 0.40f).coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        val y0 = if (bottomAnchored) h.toFloat() else 0f
        val y1 = if (bottomAnchored) 0f else h.toFloat()
        paint.shader = LinearGradient(
            0f, y0, 0f, y1,
            Color.argb((255f * 0.85f * opacity).toInt().coerceAtMost(255), 20, 20, 24),
            Color.argb(0, 20, 20, 24),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
    }
}

package com.cameratouchguard.app.guard

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.LinearLayout

/**
 * 色彩校准探针：四条纯色竖带（红/绿/蓝/白）。
 * GuardService 用 shell screencap 读取真实像素，与本应用读帧像素对比，
 * 自动判定 ImageReader 是否需要 R/B 通道对调。3 秒后自动关闭。
 */
class ColorProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val colors = listOf(
            0xFFFF0000.toInt(),  // 红
            0xFF00FF00.toInt(),  // 绿
            0xFF0000FF.toInt(),  // 蓝
            0xFFFFFFFF.toInt()   // 白
        )
        for (c in colors) {
            row.addView(
                android.view.View(this),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    setBackgroundColor(c)
                }
            )
        }
        setContentView(row)
        window.decorView.postDelayed({ finish() }, 3000)
    }
}

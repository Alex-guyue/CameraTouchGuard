package com.cameratouchguard.app.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.example.liquidglass.LiquidGlassTabBar

/**
 * v0.2.3.5：强调色玻璃导航栏。
 * 选中 = 强调色（colorPrimary）；未选中 = 全不透明 onSurfaceVariant 中性灰——
 * 明确表达"未选中但可点"（Material 惯例状态色），而非"禁用"的淡化观感。
 * 库内部 updateTabStyles 硬编码两档色值（55% 黑 / 白），无法注入自定义值，
 * 且 onAppearanceChanged 会随背景明暗随时重算——子类恒定强制亮底 + 视图树精确重刷。
 */
class AccentGlassTabBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LiquidGlassTabBar(context, attrs, defStyleAttr) {

    private var accent = 0
    private var unselected = 0

    init {
        onAppearanceChanged(true)
    }

    /** 宿主注入动态色：accent=colorPrimary，unselected=colorOnSurfaceVariant */
    fun setColorScheme(accent: Int, unselected: Int) {
        this.accent = accent
        this.unselected = unselected
        selectedTintColor = accent
        refreshColors()
    }

    /** 视图树强制重刷（在库 updateTabStyles 之后调用即生效） */
    fun refreshColors() {
        if (accent == 0) return
        val row = getChildAt(0) as? LinearLayout ?: return
        val sel = selectedIndex
        var index = 0
        for (j in 0 until row.childCount) {
            val slot = row.getChildAt(j) as? android.view.ViewGroup ?: continue
            var icon: ImageView? = null
            var label: TextView? = null
            for (c in 0 until slot.childCount) {
                when (val ch = slot.getChildAt(c)) {
                    is ImageView -> icon = ch
                    is TextView -> label = ch
                }
            }
            val color = if (index == sel) accent else unselected
            icon?.setColorFilter(color)
            label?.setTextColor(color)
            index++
        }
    }

    override fun onAppearanceChanged(isOverLight: Boolean) {
        super.onAppearanceChanged(true)
        refreshColors()
    }
}

package com.cameratouchguard.app.ui

import android.content.Context
import android.util.AttributeSet
import com.example.liquidglass.LiquidGlassTabBar

/**
 * v0.2.3.4：强调色玻璃导航栏——库的明暗自判定在用户设备上失效（未选中文字呈白色看不清）。
 * 恒定"亮底外观"：未选中=0x8C000000 高级灰、选中=selectedTintColor（动态 colorPrimary 强调色）。
 * 父类 onAppearanceChanged 会随背景明暗重算配色，子类恒定覆写保证稳定。
 */
class AccentGlassTabBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LiquidGlassTabBar(context, attrs, defStyleAttr) {

    init {
        // 初始也强制亮底（父类 init 用自判定结果，先覆写回来）
        onAppearanceChanged(true)
    }

    override fun onAppearanceChanged(isOverLight: Boolean) {
        super.onAppearanceChanged(true)
    }
}

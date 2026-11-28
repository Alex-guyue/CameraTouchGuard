package com.cameratouchguard.app.guard

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.LinearLayout

/**
 * 诊断弹窗（虚拟屏建屏失败等异常时弹出）：
 *  - 文本可选取复制（textIsSelectable）
 *  - "复制全部"按钮一键复制
 *  - 关闭不影响后台守护（回退胶囊照常）
 */
class ErrorDebugActivity : Activity() {

    companion object {
        @Volatile private var pendingText: String? = null

        /** 从服务/后台线程调用：暂存文本并拉起（SYSTEM_ALERT_WINDOW 已授权，允许后台启动） */
        fun show(text: String) {
            pendingText = text
            val svc = GuardService.instance ?: return
            try {
                svc.startActivity(
                    android.content.Intent(svc, ErrorDebugActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            } catch (t: Throwable) {
                // 后台启动被拒：文本保留，用户下次打开应用时再显示
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 40, 48, 40)
            setBackgroundColor(0xF2111111.toInt())
        }
        val title = TextView(this).apply {
            text = "诊断信息（长按选取 / 点复制全部）"
            setTextColor(0xFFFFC107.toInt())
            textSize = 15f
            setPadding(0, 0, 0, 24)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val body = TextView(this).apply {
            text = pendingText ?: "（无诊断内容）"
            setTextColor(0xFFE0E0E0.toInt())
            textSize = 12f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        scroll.addView(body)
        val btnCopy = Button(this).apply { text = "复制全部" }
        val btnClose = Button(this).apply { text = "关闭" }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 24, 0, 0)
            addView(btnCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 12 })
            addView(btnClose, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(title)
        root.addView(scroll)
        root.addView(btnRow)
        setContentView(root)

        btnCopy.setOnClickListener {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ctg_debug", body.text.toString()))
                btnCopy.text = "已复制"
            } catch (_: Throwable) {}
        }
        btnClose.setOnClickListener { finish() }
    }
}

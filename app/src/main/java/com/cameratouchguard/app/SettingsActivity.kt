package com.cameratouchguard.app

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar

/**
 * v0.2.1：独立设置页——UI 与逻辑在 SettingsPanelController（与主界面设置分页共享同一实现）。
 * 面板填充采用 inflate(root=null)+显式 addView，失败不崩溃（仅提示）。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var panel: SettingsPanelController
    private var panelReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        try {
            val panelView = layoutInflater.inflate(R.layout.settings_content, null)
            val container = findViewById<android.view.ViewGroup>(R.id.settingsContainer)
            container.addView(
                panelView,
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            panel = SettingsPanelController(this, findViewById(android.R.id.content))
            panelReady = true
        } catch (t: Throwable) {
            android.util.Log.e("CrashDiag", "设置面板填充失败", t)
            ErrorLog.err("CrashDiag", "设置面板填充失败", t)
            Toast.makeText(this, "设置面板加载失败：${'$'}{t.message}", Toast.LENGTH_LONG).show()
        }
        if (panelReady) panel.refreshMode()
    }

    override fun onResume() {
        super.onResume()
        if (panelReady) {
            panel.refreshMode()
            GuardBus.uiListener = { runOnUiThread { panel.refreshMode() } }
        }
    }

    override fun onPause() {
        if (GuardBus.uiListener != null) GuardBus.uiListener = null
        super.onPause()
    }
}

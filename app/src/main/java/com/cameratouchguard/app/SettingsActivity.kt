package com.cameratouchguard.app

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar

/**
 * v0.2.0：独立设置页——UI 与逻辑在 SettingsPanelController（与主界面设置分页共享同一实现）。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var panel: SettingsPanelController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        layoutInflater.inflate(R.layout.settings_content, findViewById(R.id.settingsContainer), true)
        panel = SettingsPanelController(this, findViewById(android.R.id.content))
        panel.refreshMode()
    }

    override fun onResume() {
        super.onResume()
        panel.refreshMode()
        GuardBus.uiListener = { runOnUiThread { panel.refreshMode() } }
    }

    override fun onPause() {
        if (GuardBus.uiListener != null) GuardBus.uiListener = null
        super.onPause()
    }
}

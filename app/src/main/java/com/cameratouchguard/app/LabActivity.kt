package com.cameratouchguard.app

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.cameratouchguard.app.guard.GuardService
import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.guard.ShellRunner
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * 实验室功能（子菜单页）：承载高风险/实验性特性。
 *
 * 1) 实时模糊背景：MediaProjection 屏幕采集（需系统投屏授权，会话期间系统有投屏提示），
 *    防误触期间以低分辨率(1/6)持续采集底层画面，帽区模糊实时流转。
 *    所有检测模式可用（不依赖 Shizuku）；关闭即停止采集。
 */
class LabActivity : AppCompatActivity() {

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            prefs.realtimeBlur = true
            sw.isChecked = true
            // 授权结果即时交给前台服务使用（Android 14+ 要求 FGS 先行再 getMediaProjection）
            startForegroundService(
                Intent(this, GuardService::class.java)
                    .setAction(GuardService.ACTION_PROJECTION)
                    .putExtra(GuardService.EXTRA_RESULT_CODE, result.resultCode)
                    .putExtra(GuardService.EXTRA_RESULT_DATA, data)
            )
        } else {
            prefs.realtimeBlur = false
            sw.isChecked = false
        }
    }

    private lateinit var sw: MaterialSwitch
    private lateinit var swVd: MaterialSwitch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lab)
        setTitle(R.string.lab_title)

        sw = findViewById(R.id.switchRealtimeBlur)
        sw.isChecked = prefs.realtimeBlur
        sw.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                // 每次开启都需要一次投屏授权（MediaProjection 令牌一次性）
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            } else {
                prefs.realtimeBlur = false
                startService(Intent(this, GuardService::class.java).setAction(GuardService.ACTION_PROJECTION_STOP))
            }
        }

        // 虚拟屏模式（实验性）：未显式设置过时仅 Shizuku 模式默认开启
        swVd = findViewById(R.id.switchVirtualDisplay)
        val shizukuActive = ShellRunner.channel == ShellRunner.Channel.SHIZUKU
        swVd.isChecked = if (prefs.virtualDisplayTouched) prefs.virtualDisplayMode else shizukuActive
        swVd.setOnCheckedChangeListener { _, checked ->
            prefs.virtualDisplayMode = checked
            ErrorLog.log("Lab", "虚拟屏模式已" + (if (checked) "开启" else "关闭") + "（武装中即时生效）")
            startService(
                Intent(this, GuardService::class.java)
                    .setAction(GuardService.ACTION_VD_REFRESH)
            )
        }

        // 镜像红蓝互换手动覆盖：开=强制对调（写持久化，服务端下帧生效）；关=回到自动自检
        // v0.2.4.7：调试探针落盘开关（自设置页迁入实验室）
        val swProbe = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchProbeDump)
        swProbe.isChecked = prefs.probeDump
        swProbe.setOnCheckedChangeListener { _, checked -> prefs.probeDump = checked }

        // v0.2.4.10:玻璃管线 A/B（开=库，关=内置 AGSL）
        val swGlass = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchGlassLib)
        swGlass.isChecked = prefs.libGlassOn
        swGlass.setOnCheckedChangeListener { _, checked -> prefs.libGlassOn = checked }

        // v0.2.4.16:采集软解二分
        val swSoft = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchSoftDecode)
        swSoft.isChecked = prefs.vdSoftDecode
        swSoft.setOnCheckedChangeListener { _, checked -> prefs.vdSoftDecode = checked }

        val swSwap = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchVdSwap)
        val sp = getSharedPreferences("vd_color", MODE_PRIVATE)
        swSwap.isChecked = sp.getBoolean("vd_swap_manual", false)
        swSwap.setOnCheckedChangeListener { _, checked ->
            sp.edit().putBoolean("vd_swap_manual", checked).commit()
            sp.edit().putBoolean("swap", checked).commit()
            ErrorLog.log("Lab", "镜像红蓝互换手动覆盖：" + (if (checked) "开（强制对调）" else "关（回到自动自检）"))
            GuardService.instance?.applyManualSwap(checked)
        }
    }

    private val prefs by lazy { Prefs(this) }
}

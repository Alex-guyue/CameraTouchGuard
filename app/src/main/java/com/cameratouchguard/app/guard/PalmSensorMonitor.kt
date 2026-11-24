package com.cameratouchguard.app.guard

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.cameratouchguard.app.ErrorLog

/**
 * 传感器辅助手掌判定：
 *  - 距离传感器：上半屏被手掌覆盖 => "近"（distance < maxRange*proxFrac，随灵敏度 10%→55%）
 *  - 光线传感器：环境光骤降（lux < EWMA*luxRatio 且 < luxFloor，随灵敏度 8lx→100lx）=> 被遮挡
 *  - 任一命中即回调 covered=true，恢复后回调 false（带迟滞）
 *
 * 仅在武装态启动；无传感器设备自动跳过；夜间/暗环境光传感器不触发（防误报）。
 */
class PalmSensorMonitor(
    context: Context,
    sens: Float,
    private val onCovered: (Boolean) -> Unit
) : SensorEventListener {

    // 阈值随"传感器灵敏度"映射（sens: 0=仅极值才触发，1=预留更大空间）：
    //   距离触发阈值 = maxRange 的 10%（贴紧屏幕）→ 55%
    //   光线触发下限 = 8lx（近乎全黑）→ 100lx；相对骤降比 0.25 → 0.60
    private val proxFrac = 0.10f + 0.45f * sens
    private val luxFloor = 8f + 92f * sens
    private val luxRatio = 0.25f + 0.35f * sens

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val proximity: Sensor? = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val light: Sensor? = sm.getDefaultSensor(Sensor.TYPE_LIGHT)

    private var proximityCovered = false
    private var lightCovered = false
    private var ewmaLux = -1f
    private var registered = false

    fun start() {
        if (registered) return
        if (proximity == null && light == null) {
            ErrorLog.log("Sensor", "无可用环境传感器，辅助判定禁用")
            return
        }
        proximity?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        light?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        registered = true
        ErrorLog.log("Sensor", "辅助判定启动 prox=${proximity != null} light=${light != null}")
    }

    fun stop() {
        if (!registered) return
        sm.unregisterListener(this)
        registered = false
        proximityCovered = false
        lightCovered = false
        ewmaLux = -1f
        ErrorLog.log("Sensor", "辅助判定停止")
    }

    private fun emit() {
        onCovered(proximityCovered || lightCovered)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                val max = event.sensor.maximumRange
                val dist = event.values[0]
                val covered = dist >= 0f && dist < max * proxFrac
                if (covered != proximityCovered) {
                    proximityCovered = covered
                    ErrorLog.log(
                        "Sensor",
                        "距离: $dist / max=$max => ${if (covered) "覆盖" else "移开"}"
                    )
                    emit()
                }
            }

            Sensor.TYPE_LIGHT -> {
                val lux = event.values[0]
                ewmaLux = if (ewmaLux < 0f) lux else 0.7f * ewmaLux + 0.3f * lux
                val was = lightCovered
                if (ewmaLux > luxFloor * 1.8f) {
                    // 只有环境光充足时才判定遮挡，避免暗光误报
                    lightCovered = lux < ewmaLux * luxRatio && lux < luxFloor
                } else if (lightCovered && lux > ewmaLux * 0.6f) {
                    lightCovered = false
                }
                if (lightCovered != was) {
                    ErrorLog.log(
                        "Sensor",
                        "光线: lux=$lux ewma=$ewmaLux => ${if (lightCovered) "遮挡" else "恢复"}"
                    )
                    emit()
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

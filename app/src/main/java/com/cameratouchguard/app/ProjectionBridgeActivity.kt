package com.cameratouchguard.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import com.cameratouchguard.app.guard.GuardService

/**
 * 透明桥 Activity：Shizuku 模式下实时模糊常开所需的 MediaProjection 授权中转。
 * 配合 shell `appops set <pkg> PROJECT_MEDIA allow` 多数 ROM 会跳过系统弹窗静默通过；
 * 弹窗出现的 ROM 则由用户确认一次。结果回传 GuardService 的 ACTION_PROJECTION。
 */
class ProjectionBridgeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), 1001)
        } catch (t: Throwable) {
            ErrorLog.err("Guard", "投影授权桥启动失败", t)
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK && data != null) {
            try {
                startForegroundService(
                    Intent(this, GuardService::class.java)
                        .setAction(GuardService.ACTION_PROJECTION)
                        .putExtra(GuardService.EXTRA_RESULT_CODE, resultCode)
                        .putExtra(GuardService.EXTRA_RESULT_DATA, data)
                )
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "投影授权桥回传失败", t)
            }
        } else {
            ErrorLog.log("Guard", "投屏授权被拒绝或取消，实时模糊回退静态快照")
        }
        finish()
    }
}

package com.cameratouchguard.app.guard

/**
 * dumpsys 输出解析：提取前台包名。
 * 兼容多种输出行：
 *   topResumedActivity=ActivityRecord{... u0 com.meizu.media.camera/...}
 *   mResumedActivity: ActivityRecord{... u0 com.meizu.media.camera/...}
 *   mCurrentFocus=Window{... u0 com.meizu.media.camera/...}
 */
object ForegroundParser {

    private val PKG_REGEX = Regex("""u\d+\s+([A-Za-z0-9_.]+)/""")

    fun parse(output: String): String? {
        for (line in output.lineSequence()) {
            val m = PKG_REGEX.find(line) ?: continue
            val pkg = m.groupValues[1]
            if (pkg.isBlank() || pkg.endsWith(".dex")) continue
            return pkg
        }
        return null
    }
}

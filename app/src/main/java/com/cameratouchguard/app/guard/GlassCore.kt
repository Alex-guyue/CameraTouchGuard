package com.cameratouchguard.app.guard

/**
 * 玻璃核心算法 v29（2026-12-19 视觉定稿，见项目记忆）：
 *
 *  - 渐进模糊场：模糊半径沿面板高度【线性】衰减——0.5 起满模糊，0.95 归零。
 *    底部"变透明"完全由模糊度承载，禁用透明度渐变 hack。
 *  - 饱和度 +20% 由渲染层 GPU ColorMatrix 承担（不在此烘焙）。
 *  - 边缘色散/亮边由 GlassPanelView 的 AGSL v2 着色器承担（斯涅尔折射+IOR 色散+TIR 亮边），
 *    CPU 侧不再做 edgeRefraction/edgeChromatic（v28 废稿已清除）。
 *
 * 纯数组运算，无 Android UI 依赖，与模拟器同源可移植。
 */
object GlassCore {

    /** 满模糊区下界（面板高度比例）——v0.2.7 用户定案：模糊区只占上半（含过渡区），清晰区占下半 */
    const val BLUR_HOLD = 0.35f
    /** 模糊归零位置（面板高度比例）=模糊/清晰分界 */
    const val BLUR_END = 0.50f
    /** 磨砂烘焙裁剪跨度（面板高度比例）：略过 BLUR_END，余下 2% 留给 CLAMP 兜底 */
    const val BLUR_CROP = 0.52f
    /** 定稿满模糊半径（px，以 1080 宽屏为基准，按屏宽等比缩放） */
    const val R_MAX_REF = 26f

    fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        var t = (x - e0) / Math.max(e1 - e0, 1e-6f)
        t = t.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** 逐行模糊半径剖面：hold 前恒 rMax，hold→end 从 rMax 线性衰减到 rEnd（默认 0） */
    fun radiusAt(k: Float, hold: Float, end: Float, rMax: Float, rEnd: Float = 0f): Float {
        if (k <= hold) return rMax
        if (k >= end) return rEnd
        val t = (k - hold) / (end - hold)
        return rMax + (rEnd - rMax) * t
    }

    /** 单向盒式模糊（滑动窗口 O(1)/像素，边界夹紧不吸黑）。argb=打包像素 */
    fun boxBlurPass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        if (horizontal) {
            for (y in 0 until h) {
                val row = y * w
                var rs = 0; var gs = 0; var bs = 0
                for (i in -r..r) {
                    val p = src[row + i.coerceIn(0, w - 1)]
                    rs += (p shr 16) and 255; gs += (p shr 8) and 255; bs += p and 255
                }
                val n = 2 * r + 1
                for (x in 0 until w) {
                    dst[row + x] = -0x1000000 or ((rs / n) shl 16) or ((gs / n) shl 8) or (bs / n)
                    val pa = src[row + (x + r + 1).coerceIn(0, w - 1)]
                    val ps = src[row + (x - r).coerceIn(0, w - 1)]
                    rs += ((pa shr 16) and 255) - ((ps shr 16) and 255)
                    gs += ((pa shr 8) and 255) - ((ps shr 8) and 255)
                    bs += (pa and 255) - (ps and 255)
                }
            }
        } else {
            val n = 2 * r + 1
            for (x in 0 until w) {
                var rs = 0; var gs = 0; var bs = 0
                for (i in -r..r) {
                    val p = src[i.coerceIn(0, h - 1) * w + x]
                    rs += (p shr 16) and 255; gs += (p shr 8) and 255; bs += p and 255
                }
                for (y in 0 until h) {
                    dst[y * w + x] = -0x1000000 or ((rs / n) shl 16) or ((gs / n) shl 8) or (bs / n)
                    val pa = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                    val ps = src[(y - r).coerceIn(0, h - 1) * w + x]
                    rs += ((pa shr 16) and 255) - ((ps shr 16) and 255)
                    gs += ((pa shr 8) and 255) - ((ps shr 8) and 255)
                    bs += (pa and 255) - (ps and 255)
                }
            }
        }
    }

    /** 3×盒式模糊 ≈ 高斯（高效高质量） */
    fun gaussian(src: IntArray, tmp: IntArray, dst: IntArray, w: Int, h: Int, radius: Float) {
        val r = Math.max(1, Math.round(radius / 1.7f))
        if (r < 1) { System.arraycopy(src, 0, dst, 0, w * h); return }
        boxBlurPass(src, tmp, w, h, r, true)
        boxBlurPass(tmp, dst, w, h, r, false)
        boxBlurPass(dst, tmp, w, h, r, true)
        boxBlurPass(tmp, dst, w, h, r, false)
    }

    /** 渐进式逐行高斯：多级模糊 + 逐行插值（等价 GPU 连续半径采样），就地写回 argb。
     *  rEnd=终止半径（默认 0=完全清晰；磨砂跨度烘焙时传面板 k=span 处的实际半径） */
    fun progressiveGaussian(argb: IntArray, w: Int, h: Int, rMax: Float, hold: Float, end: Float, rEnd: Float = 0f) {
        // v0.2.8：12→6 级——行间线性插值保证连续，26px 模糊下级差不可见；烘焙耗时减半（60fps 磨砂区的前提）
        val L = 6
        val lv = Array(L) { IntArray(0) }
        val tmp = IntArray(w * h)
        lv[0] = argb.clone()
        for (i in 1 until L) {
            lv[i] = IntArray(w * h)
            gaussian(argb, tmp, lv[i], w, h, rMax * i / (L - 1))
        }
        for (y in 0 until h) {
            val rr = radiusAt(y.toFloat() / h, hold, end, rMax, rEnd)
            val idx = (rr / Math.max(rMax, 1e-6f) * (L - 1)).coerceIn(0f, (L - 1).toFloat())
            val i0 = idx.toInt(); val i1 = Math.min(i0 + 1, L - 1)
            val w1 = idx - i0; val w0 = 1f - w1
            val row = y * w
            for (x in 0 until w) {
                val a = lv[i0][row + x]; val b = lv[i1][row + x]
                val r = (((a shr 16) and 255) * w0 + ((b shr 16) and 255) * w1).toInt()
                val g = (((a shr 8) and 255) * w0 + ((b shr 8) and 255) * w1).toInt()
                val bl = ((a and 255) * w0 + (b and 255) * w1).toInt()
                argb[row + x] = -0x1000000 or (r shl 16) or (g shl 8) or bl
            }
        }
    }
}

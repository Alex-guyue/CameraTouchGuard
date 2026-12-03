package com.cameratouchguard.app.guard

/**
 * 玻璃核心算法（v28 定版，与本地模拟器 scripts/GlassPreview.java 同源，纯数组运算可移植）。
 *
 * 无黑幕布：不透明感完全来自模糊本身；"哪里模糊、哪里透明"由 radiusAt/alphaAt 两个剖面函数决定。
 * 参数语义与 AGSL 着色器 uniform 一一对应。
 */
object GlassCore {

    const val BLUR_SOLID = 0.24f   // 顶部满模糊区比例
    const val BLUR_END   = 0.72f   // 模糊结束位置比例（过渡带上移，清晰区加大）
    const val ALPHA_HOLD = 0.60f   // 玻璃不透明区下界比例
    const val ALPHA_END  = 0.95f   // 完全透明位置比例
    const val EDGE_BAND  = 30f     // 边缘衍射带 px（全分辨率）
    const val EDGE_SHIFT = 7f      // 边缘色散最大偏移 px

    fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        var t = (x - e0) / Math.max(e1 - e0, 1e-6f)
        t = t.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** 逐行模糊半径剖面（"哪里模糊"） */
    fun radiusAt(k: Float, solid: Float, end: Float, rMax: Float): Float =
        rMax * (1f - smoothstep(solid, end, k))

    /** 逐行玻璃不透明度剖面（"哪里透明"） */
    fun alphaAt(k: Float, hold: Float, end: Float): Float =
        1f - smoothstep(hold, end, k)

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

    /** 3×盒式模糊 ≈ 高斯（全分辨率采样，高效高质量） */
    fun gaussian(src: IntArray, tmp: IntArray, dst: IntArray, w: Int, h: Int, radius: Float) {
        val r = Math.max(1, Math.round(radius / 1.7f))
        if (r < 1) { System.arraycopy(src, 0, dst, 0, w * h); return }
        boxBlurPass(src, tmp, w, h, r, true)
        boxBlurPass(tmp, dst, w, h, r, false)
        boxBlurPass(dst, tmp, w, h, r, true)
        boxBlurPass(tmp, dst, w, h, r, false)
    }

    /** 渐进式逐行高斯：12 级模糊 + 逐行插值（等价 GPU 连续半径采样） */
    fun progressiveGaussian(argb: IntArray, w: Int, h: Int, rMax: Float, solid: Float, end: Float) {
        val L = 12
        val lv = Array(L) { IntArray(0) }
        val tmp = IntArray(w * h)
        lv[0] = argb.clone()
        for (i in 1 until L) {
            lv[i] = IntArray(w * h)
            gaussian(argb, tmp, lv[i], w, h, rMax * i / (L - 1))
        }
        for (y in 0 until h) {
            val rr = radiusAt(y.toFloat() / h, solid, end, rMax)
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

    /** 边缘带折射提亮（液态玻璃"吸光"感，向边缘二次方增强） */
    fun edgeRefraction(argb: IntArray, w: Int, h: Int, band: Int) {
        for (y in 0 until h) {
            val dy = Math.min(y, h - 1 - y) / band.toFloat()
            for (x in 0 until w) {
                val dx = Math.min(x, w - 1 - x) / band.toFloat()
                val d = Math.min(dx, dy)
                val lift = 0.10f * (1f - d.coerceAtMost(1f)) * (1f - d.coerceAtMost(1f))
                if (lift <= 0.001f) continue
                val row = y * w
                val add = Math.round(lift * 255f)
                val p = argb[row + x]
                val r = Math.min(255, ((p shr 16) and 255) + add)
                val g = Math.min(255, ((p shr 8) and 255) + add)
                val b = Math.min(255, (p and 255) + add)
                argb[row + x] = -0x1000000 or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /** 边缘带色散（折射 RGB 分离）：靠边处 R/B 通道沿边缘法线反向偏移采样（苹果液态玻璃观感） */
    fun edgeChromatic(argb: IntArray, w: Int, h: Int, band: Int, maxShift: Float) {
        val src = argb.clone()
        for (y in 0 until h) {
            val dy = (h - 1 - y) / band.toFloat()   // 仅下边缘（顶部为屏幕锚定边，无玻璃边）
            for (x in 0 until w) {
                val dx = Math.min(x, w - 1 - x) / band.toFloat()
                val d = Math.min(dx, dy)
                if (d >= 1f) continue
                val s = (1f - d) * (1f - d)
                val shift = s * maxShift
                val dirX: Int; val dirY: Int          // 指向最近边缘的法线方向
                if (dy < dx) { dirX = 0; dirY = 1 } else { dirX = if (x < w / 2) -1 else 1; dirY = 0 }
                val xr = (x + Math.round(dirX * shift)).coerceIn(0, w - 1)
                val yr = (y + Math.round(dirY * shift)).coerceIn(0, h - 1)
                val xb = (x - Math.round(dirX * shift)).coerceIn(0, w - 1)
                val yb = (y - Math.round(dirY * shift)).coerceIn(0, h - 1)
                val pg = src[y * w + x]
                val r = (src[yr * w + xr] shr 16) and 255
                val g = (pg shr 8) and 255
                val b = src[yb * w + xb] and 255
                argb[y * w + x] = -0x1000000 or (r shl 16) or (g shl 8) or b
            }
        }
    }
}

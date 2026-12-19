package com.cameratouchguard.app.guard

import android.animation.ValueAnimator
import com.cameratouchguard.app.R
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import kotlin.random.Random

/** 下拉跟手目标（玻璃面板控件与悬浮窗 DynamicIslandView 共用最小接口） */
interface PullTarget {
    fun setPullProgress(p: Float)
    fun expand()
    fun collapse(onEnd: (() -> Unit)? = null)
}

/**
 * 玻璃面板控件 v28（虚拟屏展开面板全新重构，替代旧 VdGlassView 全部代码）。
 *
 * 结构：容器（轮廓裁切兜底）+ glassView（画实时帧 + AGSL 着色器）+ overlayView（描边/噪点/文字）。
 * 着色器 = 逐行半径高斯（全分辨率采样）+ 透明剖面 + 边缘折射提亮 + RGB 色散 + 圆角蒙版（圆角外忽略）。
 * 无黑幕布、无 CPU 逐行绘制——全部 GPU 单遍完成，60~120fps。
 * 可调参数（实时生效，uniform 直通）：blurRadiusDp / blurSolid / blurEnd / alphaHold / alphaEnd /
 * edgeBandPx / edgeShiftPx / cornerRadiusDp。
 * 专用日志：adb logcat -s GlassPanel（编译结果/几何/模式/帧率/逐帧耗时）。
 */
class GlassPanelView(context: Context) : FrameLayout(context), PullTarget {

    companion object {
        /** 专用 adb 日志：logcat -s GlassPanel */
        private const val TAG = "GlassPanel"
        private const val SHOW_LOG = true

        // AGSL：与模拟器 scripts/GlassPreview.java 同一算法
        private const val SHADER_AGSL = """
uniform shader uContent;
uniform float2 uSize;
uniform float uInverted;
uniform float uHold;
uniform float uAlphaEnd;
uniform float uEdgeBand;
uniform float uEdgeShift;
uniform float uCornerR;

half4 main(float2 p) {
    float w = max(uSize.x, 1.0);
    float h = max(uSize.y, 1.0);
    float k = p.y / h;
    if (uInverted > 0.5) { k = 1.0 - k; }
    // 1) 内容采样（模糊已由 CPU 烘焙进底图；恒执行无循环无分支采样——本机验证形态）
    half4 c = uContent.eval(p);
    // 2) 边缘衍射带：折射提亮 + RGB 色散（权重混合，eval 不进分支）
    float band = max(uEdgeBand, 1.0);
    float dx = min(p.x, w - 1.0 - p.x) / band;
    float dyF = (uInverted > 0.5 ? p.y : h - 1.0 - p.y) / band;
    float s = 1.0 - smoothstep(0.0, 1.0, min(dx, dyF));
    float2 dir = float2(0.0);
    if (dyF < dx) { dir.y = uInverted > 0.5 ? -1.0 : 1.0; }
    else { dir.x = p.x < w * 0.5 ? -1.0 : 1.0; }
    float pull = s * 12.0;
    float sh = s * uEdgeShift;
    float2 qr = clamp(p + dir * (pull + sh), float2(0.0), uSize);
    float2 qg = clamp(p + dir * pull, float2(0.0), uSize);
    float2 qb = clamp(p + dir * (pull - sh), float2(0.0), uSize);
    half3 col = half3(uContent.eval(qr).r, uContent.eval(qg).g, uContent.eval(qb).b);
    col += half3(0.10 * s);
    c = half4(mix(c.rgb, col, s), c.a);
    // 3) 圆角蒙版（圆角外忽略；近端角直角、远端角 uCornerR）
    float2 q2 = uInverted > 0.5 ? float2(p.x, h - 1.0 - p.y) : p;
    float rC = max(uCornerR, 1.0);
    float d;
    if (q2.y < h - rC) {
        d = -min(min(q2.x, w - 1.0 - q2.x), q2.y);
    } else {
        float2 cc = float2(q2.x < w * 0.5 ? rC : w - 1.0 - rC, h - rC);
        d = length(q2 - cc) - rC;
    }
    float corner = 1.0 - smoothstep(-1.5, 1.5, d);
    // 4) 透明剖面（下部清晰区由镜像透过 alpha 渐变提供）
    float alpha = (1.0 - smoothstep(uHold, uAlphaEnd, k)) * corner;
    return half4(c.rgb, c.a * alpha);
}
"""
    }

    private val dp = context.resources.displayMetrics.density
    private val screenW = context.resources.displayMetrics.widthPixels
    private val screenH = context.resources.displayMetrics.heightPixels

    // ---- 可调参数（实时生效，uniform 直通；默认=模拟器定版值） ----
    var blurRadiusPx = 34f * dp
    var edgeBandPx = GlassCore.EDGE_BAND
    var edgeShiftPx = GlassCore.EDGE_SHIFT
    var cornerRadiusPx = 34f * dp

    /** v28.26：手机物理屏幕圆角（px）。三级来源：系统 RoundedCorner insets > dumpsys display(shell) > 7mm 物理估算。
     *  魅族21=6.55" 直屏 393ppi（7mm≈108px）；拿到真实值后以 setScreenCornerPx 注入。 */
    var screenCornerPx = 7.0f / 25.4f * context.resources.displayMetrics.xdpi
        private set
    fun setScreenCornerPx(px: Float) {
        if (px <= 0) return
        screenCornerPx = px
        Log.i(TAG, "屏幕圆角注入=" + px + "px")
        applyGeometry()
    }

    // ---- 剖面（实时值，随动画 progress 插值；模糊本身由 CPU 烘焙底图提供） ----
    private var alphaHold = GlassCore.ALPHA_HOLD
    private var alphaEnd = GlassCore.ALPHA_END

    // ---- 状态 ----
    var mode = 0; private set            // 0 隐藏 / 1 胶囊 / 2 面板
    var progress = 0f; private set
    private var pillW = (230 * dp).toInt()
    private var pillH = (56 * dp).toInt()
    private var halfH = 0
    private var inverted = false
    private var animator: ValueAnimator? = null
    private var uniformsDirty = true

    // ---- 实时帧 ----
    private var frame: Bitmap? = null
    private var frameCount = 0
    private var fpsLast = 0L

    private val shader: RuntimeShader? = if (Build.VERSION.SDK_INT >= 33) {
        try {
            val s = RuntimeShader(SHADER_AGSL.trimIndent())
            Log.i(TAG, "AGSL 着色器编译成功（逐行高斯+色散+圆角蒙版）")
            s
        } catch (t: Throwable) {
            Log.e(TAG, "AGSL 编译失败→回退无模糊直显", t)
            null
        }
    } else {
        Log.w(TAG, "API<33 无 AGSL，回退无模糊直显")
        null
    }

    private val glassView = object : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG).also {
            // v28.23：iOS 液态玻璃质感——玻璃内容轻微提饱和（+20%），GPU ColorMatrix
            val cm = android.graphics.ColorMatrix()
            cm.setSaturation(1.2f)
            it.colorFilter = android.graphics.ColorMatrixColorFilter(cm)
        }
        private val profilePaint = Paint().also {
            it.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        }
        // v28.30：透镜衍射双色环画笔（ADD 叠加，贴轮廓描边）
        private val rimOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.5f * dp
            color = 0x5CFF8A5A
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
        }
        private val rimInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.5f * dp
            color = 0x5C58B8FF
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
        }
        private val locBuf = IntArray(2)
        private val src = Rect()
        private val dst = RectF()
        private var syncedW = -1
        private var syncedH = -1
        override fun onDraw(canvas: Canvas) {
        if (libGlassActive) return  // v0.2.4.8：库玻璃接管内容
        // v0.2.4.9：绘制耗时取证 + 面板期 30fps 降载（GPU 减压防采集饥饿）
        val t0 = android.os.SystemClock.elapsedRealtime()
        drawTick++
        if (drawTick % 2 == 1L && height > 600) { postDelayed({ invalidate() }, 16L); return }
            val gw = width; val gh = height
            if (gw <= 0 || gh <= 0) return
            // v28.27：尺寸守卫——视图实测尺寸≠几何权威(glassCurW/H)时布局未生效，禁止绘制
            //（用户破案：v28.24/25 摘掉容器裁切后，错误宽度的内容/描边首次裸露——此前一直被裁切遮蔽）
            if (gw != glassCurW || gh != glassCurH) {
                if (sizeGuardKey != glassCurW) {
                    sizeGuardKey = glassCurW
                    Log.w(TAG, "尺寸未生效 view=" + gw + "x" + gh + " 权威=" + glassCurW + "x" + glassCurH + " → requestLayout")
                }
                post { requestLayout() }
                return
            }
            // v28.20：微图级联软件绘制——模糊底图（272px 级联输出）+ DST_IN 渐变透明剖面（GPU 合成放大）。
            // RenderEffect 三种层形态在本机均输出 alpha=0（v28.13-19 红块探针实证），层管线弃用。
            val blur = blurBmp
            // v0.2.4.18:烘焙底图(平滑磨砂,图一认可形态)优先;GPU 13-tap 链仅作烘焙缺失兜底(全分辨率 tap 有离散拷贝,仿真台实锤)
            val hf = hwFrame
            val bs0 = blurShader
            if (false && hf != null && !hf.isRecycled && bs0 != null && canvas.isHardwareAccelerated && hwScreenH > 0) {
                try {
                    val gwv = width.toFloat(); val ghv = height.toFloat()
                    // v0.2.4.17:先 GPU blit 降采样 1/4(硬件位图→硬件位图,纯 GPU),再在小图上 13-tap
                    val dw = (hf.width / 4).coerceAtLeast(64)
                    val dh = (hf.height / 4).coerceAtLeast(64)
                    var ds = dsBmp
                    if (ds == null || ds.width != dw || ds.height != dh || ds.isRecycled) {
                        ds = try { Bitmap.createBitmap(dw, dh, Bitmap.Config.HARDWARE) } catch (_: Throwable) { Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888) }
                        dsBmp = ds
                    }
                    val dc = Canvas()
                    try { dc.setBitmap(ds) } catch (_: Throwable) { }  // setBitmap 返回 void(API<29 形态),不可取非
                    dc.drawBitmap(hf, null, android.graphics.Rect(0, 0, dw, dh), dsPaint)
                    val bshader = android.graphics.BitmapShader(ds, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    val mx = android.graphics.Matrix()
                    // 视图坐标→小图坐标:水平 0.25;垂直:视图 1174 行对应帧 2340 行→小图 585 行=0.25
                    mx.setScale(dw.toFloat() / hf.width.toFloat(), (dh.toFloat() / hf.height.toFloat()) * (hf.height.toFloat() / hwScreenH.toFloat()))
                    if (inverted) mx.postTranslate(0f, (hwScreenH / 4f - dh) + (dh - ghv * dh / hf.width.toFloat()) * 0f)
                    bshader.setLocalMatrix(mx)
                    bs0.setInputBuffer("uContent", bshader)
                    bs0.setFloatUniform("uSize", gwv, ghv)
                    bs0.setFloatUniform("uInverted", if (inverted) 1f else 0f)
                    bs0.setFloatUniform("uHold", alphaHold)
                    bs0.setFloatUniform("uAlphaEnd", alphaEnd)
                    bs0.setFloatUniform("uCornerR", cornerRadiusPx)
                    bs0.setFloatUniform("uBlurR", blurRadiusPx.coerceAtMost(26f))
                    val p2 = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                    val cm2 = android.graphics.ColorMatrix()
                    cm2.setSaturation(1.2f)
                    p2.colorFilter = android.graphics.ColorMatrixColorFilter(cm2)
                    p2.shader = bs0
                    canvas.drawRoundRect(0f, 0f, gwv, ghv, glassCurR, glassCurR, p2)
                    val dt = android.os.SystemClock.elapsedRealtime() - t0
                    if (dt > 16) Log.w(TAG, "玻璃 GPU 绘制耗时 " + dt + "ms（GPU 过载？）")
                    if (!blurAgslLogged) {
                        blurAgslLogged = true
                        Log.i(TAG, "GPU 模糊路径生效 frame=" + hf.width + "x" + hf.height + " r=" + blurRadiusPx.coerceAtMost(26f))
                    }
                    return
                } catch (t: Throwable) {
                    Log.e(TAG, "GPU 模糊绘制失败→回退旧链", t)
                    hwFrame = null
                }
            }
            val b: Bitmap
            if (blur != null && blurBaseH > 0) {
                // v28.25：srcRect 用 view 实测屏幕坐标映射（v28.20-24 假设窗口=整屏居中——
                // 若窗口被系统 insets/兼容缩放改变，内容相对玻璃整体偏移，边缘观感"裁切/对不上"）。
                val sx = blur.width / screenW.toFloat()
                val sy = blur.height / blurBaseH.toFloat()
                val loc = locBuf
                getLocationOnScreen(loc)
                src.set(Math.round(loc[0] * sx), Math.round(loc[1] * sy),
                    Math.round((loc[0] + gw) * sx), Math.round((loc[1] + gh) * sy))
                b = blur
            } else {
                // 模糊底图缺失时不画锐利帧（锐利透出=伪装玻璃在工作），留空仅 overlay 呈现
                return
            }
            dst.set(0f, 0f, gw.toFloat(), gh.toFloat())
            // 透明剖面=软件 DST_IN 渐变（14 站点 smoothstep 采样，与 AGSL 剖面一致）
            val top = if (inverted) gh.toFloat() else 0f
            val bot = if (inverted) 0f else gh.toFloat()
            val hold = alphaHold; val end = alphaEnd
            val stops = 14
            val cols = IntArray(stops + 2); val poss = FloatArray(stops + 2)
            cols[0] = 0xFF000000.toInt(); poss[0] = 0f
            cols[stops + 1] = 0x00000000; poss[stops + 1] = 1f
            for (i in 0 until stops) {
                val t = i.toFloat() / (stops - 1)
                val kk = hold + (end - hold) * t
                // v28.22 修复"顶部半透明"：smoothstep 必须作用在归一化 t（hold~end 段内），
                // 原作用在未归一化 kk 上 → 顶部从 f=0 就开始衰减（f=hold 处仅剩 35% 不透明度）。
                // 修正后：f<=hold 段恒为完全不透明（255），hold~end 平滑衰减到 0。
                val sm = t * t * (3f - 2f * t)
                poss[i + 1] = kk
                cols[i + 1] = ((255f * (1f - sm)).toInt() shl 24)
            }
            profilePaint.shader = android.graphics.LinearGradient(0f, top, 0f, bot, cols, poss, android.graphics.Shader.TileMode.CLAMP)
            val sl = canvas.saveLayer(dst, null)
            canvas.drawBitmap(b, src, dst, paint)
            // v28.30：透镜衍射=贴合轮廓的双色细环（外暖内冷，ADD）——完全跟随胶囊/面板轮廓弯曲，
            // 取代 v28.22-25 的矩形条带（条带在圆角处直角相交、不贴合轮廓，观感潦草——用户判定）。
            // 外环暖(红橙)=长波折射外偏、内环冷(天蓝)=短波内偏，ADD 叠加成经典色差 fringe；
            // 环宽 1.5dp≈4px（用户指定 4~5px 观感）；位置紧贴 v28.29 内收描边之内。
            if (edgeShiftPx > 0.5f) {
                val dOut = 2.75f * dp
                val dIn = 4.75f * dp
                canvas.drawPath(buildOutline(dOut, dOut, gw - 2f * dOut, gh - 2f * dOut,
                    Math.max(0f, glassCurR - dOut), Math.max(0f, glassCurTopR - dOut), progress < 0.5f), rimOuterPaint)
                canvas.drawPath(buildOutline(dIn, dIn, gw - 2f * dIn, gh - 2f * dIn,
                    Math.max(0f, glassCurR - dIn), Math.max(0f, glassCurTopR - dIn), progress < 0.5f), rimInnerPaint)
            }
            canvas.drawRect(dst, profilePaint)
            canvas.restoreToCount(sl)
            frameCount++
            val now = SystemClock.elapsedRealtime()
            if (fpsLast == 0L) fpsLast = now
            else if (now - fpsLast >= 5000) {
                Log.i(TAG, "帧率 " + (frameCount * 1000 / (now - fpsLast)) + "fps（5s，含实时帧+动画帧）")
                fpsLast = now; frameCount = 0
            }
        }
    }

    // v0.2.4.4 路线一阶段2：硬件帧直喂（GPU 绘制期模糊，零 CPU 烘焙）
    @Volatile private var hwFrame: Bitmap? = null
    @Volatile private var hwScreenH = 0
    fun setHardwareFrame(b: Bitmap, screenH: Int) {
        hwFrame = b
        hwScreenH = screenH
        glassView.invalidate()
    }
    fun clearHardwareFrame() { hwFrame = null; glassView.invalidate() }

    // v0.2.4.8：LiquidGlassView 库接管（backdrop 全分辨率窗口捕获，绕开跨缓冲鬼影）
    @Volatile var libGlassActive = false
    var onGeometryChanged: (() -> Unit)? = null
    fun libGlassSync(host: android.view.ViewGroup, lv: android.view.View): Boolean {
        val root = IntArray(2); host.getLocationInWindow(root)
        val gl = IntArray(2); glassView.getLocationInWindow(gl)
        val lp = lv.layoutParams as? android.widget.FrameLayout.LayoutParams
            ?: android.widget.FrameLayout.LayoutParams(glassView.width, glassView.height)
        lp.width = glassView.width; lp.height = glassView.height
        lp.leftMargin = gl[0] - root[0]; lp.topMargin = gl[1] - root[1]
        lv.layoutParams = lp
        runCatching { lv.javaClass.getMethod("setCornerRadius", Float::class.java).invoke(lv, glassCurR) }
        runCatching { lv.javaClass.getMethod("setCornerRadius", Int::class.java).invoke(lv, glassCurR.toInt()) }
        return true
    }

    private val BLUR_AGSL = """
uniform shader uContent;
uniform float2 uSize;
uniform float uInverted;
uniform float uHold;
uniform float uAlphaEnd;
uniform float uBlurR;
uniform float uCornerR;
half4 main(float2 p) {
    float w = max(uSize.x, 1.0);
    float h = max(uSize.y, 1.0);
    float k = p.y / h;
    if (uInverted > 0.5) { k = 1.0 - k; }
    float r = max(uBlurR, 0.5);
    float2 px = float2(r, 0.0);
    float2 py = float2(0.0, r);
    half4 c = uContent.eval(p) * 0.2178;
    c += (uContent.eval(p + px) + uContent.eval(p - px)) * 0.1937;
    c += (uContent.eval(p + py) + uContent.eval(p - py)) * 0.1937;
    c += (uContent.eval(p + px + py) + uContent.eval(p - px - py)) * 0.1341;
    c += (uContent.eval(p + px - py) + uContent.eval(p - px + py)) * 0.1341;
    c += (uContent.eval(p + px * 2.0) + uContent.eval(p - px * 2.0)) * 0.0631;
    c += (uContent.eval(p + py * 2.0) + uContent.eval(p - py * 2.0)) * 0.0631;
    float2 q2 = uInverted > 0.5 ? float2(p.x, h - 1.0 - p.y) : p;
    float rC = max(uCornerR, 1.0);
    float d;
    if (q2.y < h - rC) { d = -min(min(q2.x, w - 1.0 - q2.x), q2.y); }
    else {
        float2 cc = float2(q2.x < w * 0.5 ? rC : w - 1.0 - rC, h - rC);
        d = length(q2 - cc) - rC;
    }
    float corner = 1.0 - smoothstep(-1.5, 1.5, d);
    float alpha = (1.0 - smoothstep(uHold, uAlphaEnd, k)) * corner;
    return half4(c.rgb, c.a * alpha);
}
"""
    private val blurShader: RuntimeShader? = if (Build.VERSION.SDK_INT >= 33) {
        try {
            RuntimeShader(BLUR_AGSL.trimIndent()).also {
                Log.i(TAG, "模糊 AGSL 编译成功（13-tap GPU 高斯）")
            }
        } catch (t: Throwable) { Log.e(TAG, "模糊 AGSL 编译失败→回退旧链", t); null }
    } else null
    private var blurAgslLogged = false
    // v0.2.4.17:GPU 链 1/4 降采样工作图（13-tap 在小图坐标系采样,等效 tap 间距 1.6px→平滑无离散拷贝;全 GPU 零 CPU 参与）
    private var dsBmp: Bitmap? = null
    private var dsPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var drawTick = 0L

    // v28.20：微图级联模糊底图（服务端 bakeGlassBlur 产出，最新帧优先投递）
    private var blurBmp: Bitmap? = null
    private var blurBaseH = 0
    private var blurArrive = 0
    fun setBlurFrame(b: Bitmap, baseH: Int) {
        blurBmp = b
        blurBaseH = baseH
        blurArrive++
        if (blurArrive == 1 || blurArrive % 300 == 0) {
            Log.i(TAG, "模糊底图到达#" + blurArrive + " " + b.width + "x" + b.height + " baseH=" + baseH)
        }
        glassView.invalidate()
    }

    private val overlayView = OverlayView(context)

    init {
        // v28.24：内容裁切下放到 glassView 自身（精确轮廓 0..gw × 0..gh，圆角=glassCurR）；
        // overlay 完全不受裁切——描边对称外溢 1~2dp 即 iOS 外辉光，右缘永不缺失、圆角恒同心。
        glassView.clipToOutline = true
        glassView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (glassCurW <= 0 || glassCurH <= 0) {
                    return outline.setRect(0, 0, view.width, view.height)
                }
                outline.setPath(buildOutline(0f, 0f, glassCurW.toFloat(), glassCurH.toFloat(),
                    glassCurR, glassCurTopR, progress < 0.5f))
            }
        }
        // v28.25：容器不再裁切子视图边界（描边外溢 1~2dp 形成 iOS 外辉光；内容裁切已由 glassView 自身轮廓承担）
        clipChildren = false
        // v28.20：glassView 直挂容器（GPU 层管线已弃用——RenderEffect 三形态均 alpha=0）
        addView(glassView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        addView(overlayView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        visibility = View.GONE
        Log.i(TAG, "GlassPanelView 初始化[v0.2.0 面板=轮廓裁切+回弹曲线+描边内收+贴合衍射环]：hold=" + alphaHold + " alphaEnd=" + alphaEnd +
            " band=" + edgeBandPx + " shift=" + edgeShiftPx +
            "（68px微图高斯→272px上采样，GPU合成放大+DST_IN剖面；RenderEffect三形态本机均alpha=0已弃用）")
    }

    private var syncCount = 0
    private fun syncUniforms() {
        val s = shader ?: return
        syncCount++
        if (syncCount == 1 || syncCount % 120 == 0) {
            Log.i(TAG, "uniform: size=" + glassView.width + "x" + glassView.height +
                " hold=" + alphaHold + " aEnd=" + alphaEnd + " inv=" + inverted +
                " frame=" + (frame != null))
        }
        val gw = glassView.width.coerceAtLeast(1)
        val gh = glassView.height.coerceAtLeast(1)
        try {
            s.setFloatUniform("uSize", gw.toFloat(), gh.toFloat())
            s.setFloatUniform("uInverted", if (inverted) 1f else 0f)
            s.setFloatUniform("uHold", alphaHold)
            s.setFloatUniform("uAlphaEnd", alphaEnd)
            s.setFloatUniform("uEdgeBand", edgeBandPx)
            s.setFloatUniform("uEdgeShift", edgeShiftPx)
            s.setFloatUniform("uCornerR", cornerRadiusPx)
        } catch (t: Throwable) {
            Log.e(TAG, "uniform 更新失败", t)
        }
    }

    /** 实时帧直通（引用赋值，零拷贝；60~120Hz 随源）。首帧探针：内容采样进日志，区分"内容白"与"着色器白" */
    fun setFrame(b: Bitmap) {
        frame = b
        if (!frameProbed) {
            frameProbed = true
            try {
                val cx = b.width / 2
                val cy = b.height / 2
                val sb = StringBuilder("首帧探针: ")
                    .append(b.width).append("x").append(b.height)
                    .append(" cfg=").append(b.config)
                    .append(" hw=").append(b.config == Bitmap.Config.HARDWARE)
                    .append(" recycled=").append(b.isRecycled)
                for (pt in intArrayOf(0, b.width / 4, cx, b.width * 3 / 4)) {
                    val px = b.getPixel(pt.coerceIn(0, b.width - 1), cy)
                    sb.append(" [").append(pt).append("]=#").append(Integer.toHexString(px))
                }
                Log.i(TAG, sb.toString())
            } catch (t: Throwable) {
                Log.w(TAG, "首帧探针失败（硬件位图回读受限，不影响显示）: " + t.message)
            }
        }
        glassView.invalidate()
    }
    private var frameProbed = false

    /** 模糊底图直通（CPU 烘焙，30fps 上限；控件只换引用+重绘） */


    // ---- 模式 API（服务层调用，与旧控件同名） ----

    fun showPill(pw: Int, ph: Int) {
        animator?.cancel()
        geo2Done = false
        mode = 1
        pillW = pw; pillH = ph
        inverted = GuardService.instance?.isInverted() ?: false
        progress = 0f
        applyGeometry()
        visibility = View.VISIBLE
        alpha = 1f
        Log.i(TAG, "胶囊模式 " + pw + "x" + ph + " inverted=" + inverted)
    }

    fun showPullPanel(halfHeight: Int, inv: Boolean) {
        animator?.cancel()
        geo2Done = false
        mode = 2
        halfH = halfHeight
        inverted = inv
        progress = 0f
        applyGeometry()
        visibility = View.VISIBLE
        alpha = 1f
        Log.i(TAG, "面板几何 halfH=" + halfHeight + " inverted=" + inv)
    }

    fun showPanel(halfHeight: Int, inv: Boolean) {
        showPullPanel(halfHeight, inv)
        expand()
    }

    fun hide() {
        animator?.cancel()
        mode = 0
        visibility = View.GONE
        Log.i(TAG, "隐藏")
    }

    override fun setPullProgress(p: Float) {
        animator?.cancel()
        setProgress(p.coerceIn(0f, 1f))
    }

    override fun expand() {
        // v0.2.0：展开回弹（轻微过冲后落定，替代生硬的减速曲线）
        animateTo(1f, 430L, null, android.view.animation.OvershootInterpolator(1.1f))
    }

    override fun collapse(onEnd: (() -> Unit)?) {
        // v0.2.0：收起回弹（越过目标再弹回，胶囊压缩后弹回原尺寸）
        animateTo(0f, 360L, onEnd, android.view.animation.OvershootInterpolator(1.35f))
    }

    fun collapseToPill(pw: Int, ph: Int) {
        collapse {
            if (mode != 0) showPill(pw, ph)
        }
    }

    private fun animateTo(target: Float, duration: Long, onEnd: (() -> Unit)? = null,
                          interp: android.animation.TimeInterpolator? = null) {
        animator?.cancel()
        val a = ValueAnimator.ofFloat(progress, target).apply {
            this.duration = duration
            this.interpolator = interp ?: android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { setProgress(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var fired = false
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!fired) { fired = true; onEnd?.invoke() }
                }
            })
        }
        animator = a
        a.start()
    }

    /** 动画/跟手进度：几何 + 剖面 uniform 一起插值（零重建，60/120fps 直通） */
    private fun setProgress(p: Float) {
        progress = p
        applyGeometry()
        if (Math.abs(p - (lastLoggedProgress ?: -1f)) > 0.2f || p <= 0.01f || p >= 0.99f) {
            lastLoggedProgress = p
            Log.i(TAG, "progress=" + String.format("%.2f", p))
        }
    }
    private var lastLoggedProgress: Float? = null
    private var lastGeoKey: String? = null
    private var sizeGuardKey = -1
    private var geo2Done = false

    private fun applyGeometry() {
        // v0.2.4.8：几何变更通知（库玻璃同步）
        post { onGeometryChanged?.invoke() }
        val p = progress
        // 容器与玻璃矩形随 progress 插值（与模拟器 render(progress) 完全一致）
        val gw = ((pillW + (screenW - pillW) * p).toInt()).coerceAtMost(screenW)
        val gh = (pillH + (Math.max(halfH, pillH) - pillH) * p).toInt()
        val contH = gh
        // v28.29：分段半径——胶囊段(p<0.5)端帽恒=gh/2（半圆随高度生长，避免拉长后矩形化）；
        // 展开段从 p=0.5 处半径连续 morph 到玻璃圆角/屏幕物理圆角。
        val gh05 = pillH + (Math.max(halfH, pillH) - pillH) * 0.5f
        val rMid = gh05 / 2f
        val rEff: Float
        val rTop: Float
        if (p < 0.5f) {
            rEff = gh / 2f
            rTop = rEff
        } else {
            val t = (p - 0.5f) * 2f
            rEff = rMid + (cornerRadiusPx - rMid) * t
            rTop = rMid + (screenCornerPx - rMid) * t
        }
        glassCurW = gw; glassCurH = gh; glassCurR = rEff; glassCurTopR = rTop
        glassView.invalidateOutline()
        // v28.25：几何实测审计——右缘裁切久治不愈，以布局后真实坐标一次定位
        //（验证：窗口宽 vs screenW、glass/overlay 实际位置、模糊位图尺寸与采样比例、镜像位图 vs 窗口）
        val gk = "$mode/$gw/$gh"
        if (gk != lastGeoKey) {
            lastGeoKey = gk
            glassView.post {
                val rl = IntArray(2); this@GlassPanelView.getLocationOnScreen(rl)
                val gl = IntArray(2); glassView.getLocationOnScreen(gl)
                val ol = IntArray(2); overlayView.getLocationOnScreen(ol)
                Log.i(TAG, "GEO screenW=$screenW root=[" + rl[0] + "," + rl[1] + " " + width + "x" + height + "]" +
                    " glass=[" + gl[0] + "," + gl[1] + " " + glassView.width + "x" + glassView.height + "]" +
                    " overlay=[" + ol[0] + "," + ol[1] + " " + overlayView.width + "x" + overlayView.height + "]" +
                    " cur=" + gw + "x" + gh + " r=" + String.format("%.1f", glassCurR) +
                    " blur=" + (blurBmp?.width ?: -1) + "x" + (blurBmp?.height ?: -1) + " baseH=" + blurBaseH)
            }
        }
        (layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = contH
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            layoutParams = it
        }
        // v28.27：布局参数强收敛——实测宽高≠权威值时直接新建 LayoutParams（杜绝 MATCH_PARENT 残留）
        val gGravity = Gravity.CENTER_HORIZONTAL or (if (inverted) Gravity.BOTTOM else Gravity.TOP)
        val glp = glassView.layoutParams
        if (glp == null || glp.width != gw || glp.height != gh) {
            glassView.layoutParams = LayoutParams(gw, gh, gGravity)
        }
        val olp = overlayView.layoutParams
        if (olp == null || olp.width != gw || olp.height != gh) {
            overlayView.layoutParams = LayoutParams(gw, gh, gGravity)
        }
        // 透明剖面阈值随 progress 插值（0=均匀磨砂胶囊 → 1=定版面板剖面），
        // p=0 取超界非退化值（1.5/2.0）避免 smoothstep 除零 NaN=白屏（v28.1 教训）
        alphaHold = 1.5f + (GlassCore.ALPHA_HOLD - 1.5f) * p
        alphaEnd = 2f + (GlassCore.ALPHA_END - 2f) * p
        syncUniforms()
        invalidate()
        overlayView.invalidate()
    }
    private var glassCurW = 0
    private var glassCurH = 0
    private var glassCurR = 0f
    private var glassCurTopR = 0f

    /** 触点是否落在胶囊形体内（±padDp 容差） */
    fun hitPill(x: Float, y: Float, padDp: Float): Boolean {
        val pad = padDp * dp
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val cx = loc[0] + width / 2f
        val y0 = loc[1].toFloat()
        val half = pillW / 2f + pad
        val bodyH = if (mode == 2) pillH.toFloat() else height.toFloat()
        return x >= cx - half && x <= cx + half && y >= y0 - pad && y <= y0 + bodyH + pad
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (mode == 2) return true
        return hitPill(e.rawX, e.rawY, 0f)
    }

    /** 轮廓路径构造（x0,y0 起点的胶囊/面板形，capsule=全圆角） */
    /** v28.26：近屏端两角跟随手机物理屏幕圆角（修复用户指出的"顶部直角"），
     *  远端两角为玻璃圆角 rBottom；动画中近端角从胶囊半径 morph 到屏幕圆角。 */
    private fun buildOutline(x0: Float, y0: Float, w: Float, h: Float, rBottom: Float, rTop: Float, capsule: Boolean): Path {
        val p = Path()
        val rect = RectF(x0, y0, x0 + w, y0 + h)
        if (capsule) {
            val r = rBottom.coerceIn(0f, Math.min(w, h) / 2f)
            p.addRoundRect(rect, r, r, Path.Direction.CW)
        } else {
            val halfMin = Math.min(w, h) / 2f
            val rt = rTop.coerceIn(0f, halfMin)
            val rb = rBottom.coerceIn(0f, halfMin)
            val radii = if (!inverted) {
                // 正立：面板贴屏幕顶 → 近端=顶部两角=屏幕圆角，远端=底部两角=玻璃圆角
                floatArrayOf(rt, rt, rt, rt, rb, rb, rb, rb)
            } else {
                floatArrayOf(rb, rb, rb, rb, rt, rt, rt, rt)
            }
            p.addRoundRect(rect, radii, Path.Direction.CW)
        }
        return p
    }

    /** 覆盖层描边路径（覆盖层自身坐标：玻璃矩形占满覆盖层）
     *  v28.23：恢复与内容完全同心的精确几何——v28.22 内收 2.5dp 使描边圆角与内容圆角不同心
     *  （用户截图：左右圆角观感不一致）。暗描边改为不再偏移（同心叠加），裁切对称无损。 */
    /** 描边/噪点/文字/退出条（不参与模糊；着色器只处理 glassView） */
    private inner class OverlayView(ctx: Context) : View(ctx) {
        private val noisePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = 13 }
        private val edgeLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2f * dp; color = 0x59FFFFFF
        }
        private val edgeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 4f * dp; color = 0x1FFFFFFF
        }
        private val edgeDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2.5f * dp; color = 0x1F000000
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; typeface = Typeface.SANS_SERIF; textSize = 14f * dp
            textAlign = Paint.Align.CENTER
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 20f * dp; textAlign = Paint.Align.CENTER
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt(); typeface = Typeface.SANS_SERIF
            textSize = 12f * dp; textAlign = Paint.Align.CENTER
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x48FFFFFF }
        private var noiseReady = false

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || mode == 0) return
            // v28.27：同 glassView——描边绝不以错误宽度绘制
            if (width != glassCurW || height != glassCurH) {
                post { requestLayout() }
                return
            }
            // v28.28：GEO2——布局必然已生效时刻的实测坐标（v28.25 GEO 在 GONE 期打印全 0，时序作废）
            if (!geo2Done) {
                geo2Done = true
                val rl = IntArray(2); this@GlassPanelView.getLocationOnScreen(rl)
                val gl = IntArray(2); glassView.getLocationOnScreen(gl)
                val ol = IntArray(2); overlayView.getLocationOnScreen(ol)
                val expectL = (screenW - glassCurW) / 2
                Log.i(TAG, "GEO2 screenW=$screenW 期望左=$expectL" +
                    " root=[" + rl[0] + "," + rl[1] + " " + this@GlassPanelView.width + "x" + this@GlassPanelView.height + "]" +
                    " glass=[" + gl[0] + "," + gl[1] + " " + glassView.width + "x" + glassView.height + "]" +
                    " overlay=[" + ol[0] + "," + ol[1] + " " + width + "x" + height + "]" +
                    " glass-overlay位移=[" + (gl[0] - ol[0]) + "," + (gl[1] - ol[1]) + "]" +
                    " cur=" + glassCurW + "x" + glassCurH +
                    " blur=" + (blurBmp?.width ?: -1) + "x" + (blurBmp?.height ?: -1) + " baseH=" + blurBaseH)
            }
            // v0.2.0：overlay 全部内容裁切到玻璃轮廓——噪点填充是矩形(0..w×0..h)，
            // 圆角外四个直角区裸露（用户：展开动画中圆角外出现直角透明面板=v28.24 摘容器裁切的遗留）
            canvas.save()
            canvas.clipPath(buildOutline(0f, 0f, w, h, glassCurR, glassCurTopR, progress < 0.5f))
            if (!noiseReady) { noisePaint.shader = makeNoise(); noiseReady = true }
            canvas.drawRect(0f, 0f, w, h, noisePaint)
            // v28.23：三重描边全部同心叠加（辉光→暗→亮），iOS 风格干净 rim；不再对角偏移
            // v28.29：描边整体收进玻璃（外沿贴齐玻璃边缘）——修复"胶囊边框尺寸大于玻璃"：
            // 旧实现描边中心线=玻璃边线，宽度外溢一半（glow 2dp / dark 1.25dp / light 1dp），
            // 胶囊四边外溢全可见→显大；全屏时外溢出屏→显对。字面执行用户"边框对齐裁剪尺寸"。
            val caps = progress < 0.5f
            val ow = width.toFloat()
            val oh = height.toFloat()
            val dG = edgeGlowPaint.strokeWidth * 0.5f
            canvas.drawPath(buildOutline(dG, dG, ow - 2f * dG, oh - 2f * dG,
                Math.max(0f, glassCurR - dG), Math.max(0f, glassCurTopR - dG), caps), edgeGlowPaint)
            val dD = edgeDarkPaint.strokeWidth * 0.5f
            canvas.drawPath(buildOutline(dD, dD, ow - 2f * dD, oh - 2f * dD,
                Math.max(0f, glassCurR - dD), Math.max(0f, glassCurTopR - dD), caps), edgeDarkPaint)
            val dL = edgeLightPaint.strokeWidth * 0.5f
            canvas.drawPath(buildOutline(dL, dL, ow - 2f * dL, oh - 2f * dL,
                Math.max(0f, glassCurR - dL), Math.max(0f, glassCurTopR - dL), caps), edgeLightPaint)
            if (mode == 1) {
                // v28.23：胶囊文字底部对齐（顶部被挖孔摄像头遮挡，用户实测）
                canvas.drawText(context.getString(R.string.island_pill_text), w / 2f, h - 7f * dp, pillPaint)
                canvas.restore()
                return
            }
            val a = ((progress - 0.35f) / 0.4f).coerceIn(0f, 1f)
            if (a > 0f) {
                val plateau = pillH.toFloat()
                val titleY: Float; val subY: Float
                if (!inverted) { titleY = plateau * 0.40f; subY = plateau * 0.74f }
                else { titleY = h - plateau * 0.40f; subY = h - plateau * 0.74f }
                canvas.saveLayerAlpha(0f, 0f, w, h, (255f * a).toInt())
                canvas.drawText(context.getString(R.string.island_expanded_title), w / 2f, titleY, titlePaint)
                canvas.drawText(context.getString(R.string.island_expanded_sub), w / 2f, subY, subPaint)
                canvas.restore()
            }
            val barW = 64f * dp; val barH = 4f * dp
            val barY = if (!inverted) h - 7f * dp else 7f * dp
            canvas.drawRoundRect(RectF(w / 2f - barW / 2f, barY - barH / 2f, w / 2f + barW / 2f, barY + barH / 2f),
                barH / 2f, barH / 2f, barPaint)
            canvas.restore()
        }

        private fun makeNoise(): Shader {
            val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val rnd = Random(7)
            for (y in 0 until 96) for (x in 0 until 96) {
                val v = 128 + rnd.nextInt(64) - 32
                bmp.setPixel(x, y, Color.argb(255, v, v, v))
            }
            return android.graphics.BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }
}

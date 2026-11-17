package com.qingping

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import kotlin.math.min

/**
 * 自绘控件：系统控件样式受 ROM 主题影响太大，
 * 自绘才能保证在小米/澎湃 OS、类原生、Android 15 上长得一样。
 */

/** 状态环一圈的时长（毫秒）。1.4~1.8s 是 loading 环的常见区间，太快显焦虑 */
private const val SPIN_PERIOD_MS = 1600L


/** 颜色线性插值，t ∈ [0,1] */
private fun lerpColor(a: Int, b: Int, t: Float): Int {
    val k = t.coerceIn(0f, 1f)
    val ar = (a shr 16) and 0xFF
    val ag = (a shr 8) and 0xFF
    val ab = a and 0xFF
    val br = (b shr 16) and 0xFF
    val bg = (b shr 8) and 0xFF
    val bb = b and 0xFF
    return Color.argb(
        0xFF,
        (ar + (br - ar) * k).toInt(),
        (ag + (bg - ag) * k).toInt(),
        (ab + (bb - ab) * k).toInt()
    )
}

/**
 * 状态环：运行中时一段渐变弧在匀速旋转，静止时是一个完整的淡环 + 中心点。
 *
 * ## 转圈流畅性的正解（0.9.13 第三次重写，这次是对的方向）
 *
 * 前两版都栽在同一个思路上——**自己算角度、自己 invalidate**：
 *
 * - 0.9.1：`ValueAnimator` 每帧回调，再用时间戳丢掉 3/4 的帧 → 节奏不均 + 白唤醒；
 * - 0.9.12：`postOnAnimationDelayed` 每 33ms 走固定角度 → 节奏匀了，但**还是 30fps**。
 *   120Hz 屏上匀速圆周运动只有 30 个采样点，人眼一眼就能看出"一格一格跳"。
 *
 * 只要还在主线程逐帧算角度，就注定要跟 VSYNC 抢时间，也注定只能做到 30/60fps。
 * 主流应用（Material 的 indeterminate progress、各家 loading 环）不这么干：
 *
 * **它们让整个 View 旋转，把插值交给 RenderThread。**
 *
 * `View.ROTATION` 是 RenderNode 属性，`ObjectAnimator` 驱动它时动画在渲染线程上跑，
 * UI 线程只在启动/停止时参与一次。结果：
 *
 * - 帧率 = 屏幕刷新率（这台机器 120Hz 就是 120fps），不是 30；
 * - 主线程再怎么忙（扫描、GC），转圈都不掉帧；
 * - `onDraw` 一次都不重复调用，只有 Rotate 变换，GPU 开销近乎为零。
 *
 * 所以这里的画法是：**弧线角度固定不画变**，View 整体转。
 * 环是圆的，转起来视觉上就是弧在绕圈——和手算角度效果一致，但流畅度差一个数量级。
 *
 * 之前加的那段半透明"拖尾"也去掉了：它本来是想补速度感，但在低帧率下
 * 反而像糊了一块，用户第一眼就看出是脏的。干净的一段弧更利落。
 */
class SpinnerRingView(ctx: Context) : View(ctx) {

    private val d = ctx.resources.displayMetrics.density

    /** 底环：很淡，只交代"这是一个环" */
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.4f * d
        color = Color.WHITE
        alpha = 40
    }

    /** 转动的弧：白→半透明白的渐变，头重尾轻，运动感来自这里 */
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.8f * d
        color = Color.WHITE
    }

    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val rect = RectF()

    /** 缓存的渐变（0.9.19）：尺寸和颜色不变时复用，避免每帧分配一个 Shader */
    private var arcShader: LinearGradient? = null
    private var shaderKey: Int = 0

    /**
     * 当前弧线角度。
     *
     * 0.9.15 改回"逐帧计算 + invalidate"，但**不再限帧**：
     * 每帧跟随 VSYNC（`postOnAnimation`），60/120Hz 屏幕就是 60/120fps。
     * 0.9.12 卡是因为我把步长限成 33ms（30fps）；0.9.14 换 `View.rotation`
     * 想交给 RenderThread，实机验证没转起来——那条路在自绘 View 上不可靠。
     * 满帧重绘一个 56dp 的圆环，GPU 成本可以忽略，而"转得顺"是第一位的。
     */
    private var angle = -90f
    private var startedAt = 0L
    private var ticking = false

    /** 是否旋转（= 拦截引擎正在运行） */
    var running: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            if (v) startSpin() else stopSpin()
            invalidate()
        }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) {
                ticking = false
                return
            }
            val el = (SystemClock.uptimeMillis() - startedAt) % SPIN_PERIOD_MS
            angle = -90f + el * 360f / SPIN_PERIOD_MS
            invalidate()
            // 下一个动画帧继续，跟随 VSYNC。比 postOnAnimationDelayed 少了人为节流
            postOnAnimation(this)
        }
    }

    private fun startSpin() {
        if (ticking) return
        ticking = true
        startedAt = SystemClock.uptimeMillis()
        postOnAnimation(tick)
        invalidate()
    }

    private fun stopSpin() {
        ticking = false
        removeCallbacks(tick)
        angle = -90f
        invalidate()
    }

    /** 页面离开前台时调用：停掉动画并复位角度 */
    fun stop() {
        running = false
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            if (running) startSpin()
        } else {
            stopSpin()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            if (running) startSpin()
        } else {
            stopSpin()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running) startSpin()
    }

    override fun onDetachedFromWindow() {
        stopSpin()
        running = false
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = (56f * d).toInt()
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - arc.strokeWidth / 2f - 1f * d
        rect.set(cx - r, cy - r, cx + r, cy + r)

        // 深色卡上用品牌色当主角，浅色的绿底上则必须是白色（品牌色在绿底上对比不够）
        val base = if (Ui.night) Ui.BRAND else Color.WHITE
        val tail = (base and 0x00FFFFFF) or 0x5A000000

        // 底环要先 setColor 再 setAlpha —— setColor 会把 alpha 一并覆盖成 0xFF，
        // 顺序写反的话淡底环会变成实心环，整圈一样亮，看不出哪段弧在转（0.9.16 的 bug）。
        track.color = base
        track.alpha = 32
        canvas.drawCircle(cx, cy, r, track)

        if (running) {
            // 弧头亮、弧尾淡。
            //
            // 0.9.19：Shader 改成只在尺寸/颜色变化时重建。旧实现每帧 new 一个
            // LinearGradient——running 时每帧 invalidate，120Hz 屏上就是
            // 每秒 120 个 shader 对象分配，对这个"小圆环"来说完全是浪费。
            // 渐变的起止点只依赖 cx/cy/r，尺寸不变时是常量。
            if (arcShader == null || shaderKey != base) {
                arcShader = LinearGradient(
                    cx - r, cy - r, cx + r, cy + r,
                    base, tail,
                    Shader.TileMode.CLAMP
                )
                shaderKey = base
            }
            arc.shader = arcShader
            canvas.drawArc(rect, angle, 100f, false, arc)
            arc.shader = null
        } else {
            core.color = base
            canvas.drawCircle(cx, cy, 4.5f * d, core)
        }
    }
}

/**
 * 自绘开关：系统 Switch 在 MIUI 上会被套成橙色胶囊、在类原生上是灰绿，
 * 自绘保证配色统一，并且带弹性动画。
 */
class ToggleView(ctx: Context, initiallyOn: Boolean, private val onToggle: (Boolean) -> Unit) : View(ctx) {

    private val d = ctx.resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private var progress = if (initiallyOn) 1f else 0f
    private var animator: ValueAnimator? = null

    private val offColor: Int get() = if (Ui.night) 0xFF333F46.toInt() else 0xFFD6DDE1.toInt()
    private val onColor: Int get() = Ui.BRAND

    var isOn: Boolean = initiallyOn
        set(v) {
            if (field == v) return
            field = v
            // 状态变了要让读屏软件知道，否则念的还是旧状态
            contentDescription = if (v) "已开启" else "已关闭"
            animateTo(if (v) 1f else 0f)
        }

    init {
        isClickable = true
        // 0.9.19：补齐无障碍语义。自绘 View 默认对 TalkBack 只是一个"按钮"，
        // 开和关念法完全相同——而清屏本身是靠无障碍服务工作的应用，
        // 自己的界面把人挡在门外说不过去。
        isFocusable = true
        contentDescription = if (initiallyOn) "已开启" else "已关闭"
        setOnClickListener {
            isOn = !isOn
            onToggle(isOn)
        }
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        val a = ValueAnimator.ofFloat(progress, target).apply {
            duration = 190L
            // 轻微回弹：iOS 开关按下去的那一下就是这种手感，过硬会显得廉价
            interpolator = android.view.animation.PathInterpolator(0.32f, 0.72f, 0f, 1f)
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
        }
        animator = a
        a.start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((48f * d).toInt(), (30f * d).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f

        track.color = lerpColor(offColor, onColor, progress)
        canvas.drawRoundRect(0f, 0f, w, h, r, r, track)

        val pad = 3f * d
        val rad = r - pad
        val cx = r + (w - 2f * r) * progress
        val cy = h / 2f

        // 拇指落点阴影：一个略微下移、颜色很淡的圆，代替真实阴影
        halo.color = 0x1A000000
        canvas.drawCircle(cx, cy + 0.6f * d, rad * 0.98f, halo)
        canvas.drawCircle(cx, cy, rad, thumb)
    }
}

/**
 * 近 N 天拦截趋势的迷你柱状图。
 *
 * 今天的柱子用品牌色渐变、其余按时间由近到远递减饱和度；零值日画一条很矮的
 * 胶囊而不是细线，保持节奏又不会显得"断档"。
 */
class MiniBarsView(ctx: Context) : View(ctx) {

    private val d = ctx.resources.displayMetrics.density
    private var values: List<Int> = emptyList()
    private var labels: List<String> = emptyList()

    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isSubpixelText = true
    }
    private val rect = RectF()

    fun setData(v: List<Int>, l: List<String>) {
        values = v
        labels = l
        invalidate()
    }

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = View.MeasureSpec.getSize(widthMeasureSpec)
        val h = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.EXACTLY) {
            View.MeasureSpec.getSize(heightMeasureSpec)
        } else {
            (96f * d).toInt()
        }
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val n = values.size
        if (n == 0) {
            txt.textSize = sp(12f)
            txt.color = Ui.TEXT_3
            txt.textAlign = Paint.Align.CENTER
            canvas.drawText("暂无数据", width / 2f, height / 2f, txt)
            return
        }

        val band = width.toFloat() / n
        val labelSize = sp(10.5f)
        val labelH = labelSize * 2.0f
        val chartBottom = height - labelH
        val chartTop = sp(14f)
        val maxV = (values.maxOrNull() ?: 0).coerceAtLeast(1)
        // 更细的柱子：band 的 36%，上限 20dp。细柱 + 大留白是高级感的主要来源
        val barW = min(band * 0.36f, 20f * d)
        val radius = barW / 2f

        txt.textAlign = Paint.Align.CENTER

        for (i in 0 until n) {
            val cx = band * i + band / 2f
            val v = values[i]
            val isToday = i == n - 1

            val avail = chartBottom - chartTop
            val bh = if (v <= 0) 4f * d else (avail * (v.toFloat() / maxV)).coerceAtLeast(8f * d)
            val top = chartBottom - bh
            val left = cx - barW / 2f
            val right = cx + barW / 2f

            if (v <= 0) {
                bar.color = if (Ui.night) 0xFF252E34.toInt() else 0xFFE6EAED.toInt()
                bar.shader = null
                rect.set(left, top, right, chartBottom)
                canvas.drawRoundRect(rect, radius, radius, bar)
            } else if (isToday) {
                bar.shader = LinearGradient(
                    0f, top, 0f, chartBottom,
                    Ui.BRAND,
                    lerpColor(Ui.BRAND, Ui.BRAND_SOFT, 0.55f),
                    Shader.TileMode.CLAMP
                )
                rect.set(left, top, right, chartBottom)
                canvas.drawRoundRect(rect, radius, radius, bar)
                bar.shader = null
            } else {
                val t = if (n <= 1) 0f else i.toFloat() / (n - 2).coerceAtLeast(1)
                bar.color = lerpColor(Ui.BRAND_SOFT, Ui.BRAND, 0.35f + t.coerceIn(0f, 1f) * 0.45f)
                bar.shader = null
                rect.set(left, top, right, chartBottom)
                canvas.drawRoundRect(rect, radius, radius, bar)
            }

            if (v > 0) {
                txt.textSize = sp(10f)
                txt.color = if (isToday) Ui.BRAND_DEEP else Ui.TEXT_3
                canvas.drawText(v.toString(), cx, top - 5f * d, txt)
            }

            if (i < labels.size) {
                txt.textSize = labelSize
                txt.color = if (isToday) Ui.BRAND_DEEP else Ui.TEXT_3
                canvas.drawText(labels[i], cx, height - 2f * d, txt)
            }
        }
    }
}

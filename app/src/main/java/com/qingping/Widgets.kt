package com.qingping

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.TypedValue
import android.view.View
import kotlin.math.min

/**
 * 自绘控件（0.9.12 重做）：系统控件样式受 ROM 主题影响太大，
 * 自绘才能保证在小米/澎湃 OS、类原生、Android 15 上长得一样。
 */

/**
 * 状态环的步进参数。
 *
 * 目标是「约 30fps + 一圈 1.1 秒」：1100ms ÷ 33ms ≈ 33 步，360° ÷ 33 ≈ 10.9°。
 * 角度增量恒定是匀速转动的关键——用时间来算角度会因为掉帧而忽快忽慢。
 */
private const val FRAME_INTERVAL_MS = 33L
private const val STEP_DEG = 360f / 33f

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
 * 状态光环：服务运行中时有一小段弧在转，静止时是一个完整的淡环 + 中心实心点。
 * 只做状态指示，不承载任何数据，所以不存在"进度"的误导。
 *
 * ## 为什么改成自己驱动帧（0.9.12）
 *
 * 旧实现用 `ValueAnimator` + 时间戳判断来"限帧"：动画仍按屏幕刷新率（120Hz）
 * 每 8.3ms 回调一次，只是在回调里丢掉约 3/4 的帧。这带来两个问题：
 *
 * 1. **节奏不均**：33ms 与 8.3ms 不是整数倍关系，有效重绘落在 30fps 网格的
 *    错位处，看起来一顿一顿——比匀速 30fps 更难受；
 * 2. **白干**：动画照样每 8.3ms 唤醒一次主线程算插值再丢掉结果，省不下 CPU。
 *
 * 现在改成 `postOnAnimationDelayed` 自驱：每 33ms 走一个固定角度并重绘一次。
 * 唤醒次数与重绘次数同时降到 1/4，角度增量恒定，转动是匀速的。
 * 代价是主线程真卡顿时转速会变慢（而不是跳帧），对这种"呼吸感"指示器反而更自然。
 */
class SpinnerRingView(ctx: Context) : View(ctx) {

    private val d = ctx.resources.displayMetrics.density

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.2f * d
        color = Color.WHITE
    }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    // 复用同一个 RectF。每帧 new 一个的话，120Hz 屏上等于每秒制造 120 个短命对象。
    private val arcRect = RectF()

    private var angle = -90f

    /** 是否旋转（= 拦截引擎正在运行） */
    var running: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            if (v) startSpin() else stopSpin()
            invalidate()
        }

    /** 可见性：不可见时彻底停掉自驱，不留一个还在跑的 Runnable */
    private var visible = false

    private val tick = object : Runnable {
        override fun run() {
            if (!running || !visible) return
            angle = (angle + STEP_DEG) % 360f
            invalidate()
            // 用 postOnAnimationDelayed 而不是 postDelayed：它跟的是 VSYNC 时间轴，
            // 不会在两次垂直同步之间插进去多画一帧。
            postOnAnimationDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    private fun startSpin() {
        if (visible && running) {
            removeCallbacks(tick)
            postOnAnimationDelayed(tick, FRAME_INTERVAL_MS)
        }
    }

    private fun stopSpin() {
        removeCallbacks(tick)
        angle = -90f
    }

    /** 页面离开前台时调用：停掉动画，同时把状态复位，回来时能重新转起来 */
    fun stop() {
        running = false
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        visible = visibility == VISIBLE
        if (visible) startSpin() else removeCallbacks(tick)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            visible = true
            startSpin()
        } else {
            visible = false
            removeCallbacks(tick)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        visible = isShown
        if (visible && running) startSpin()
    }

    override fun onDetachedFromWindow() {
        visible = false
        removeCallbacks(tick)
        running = false
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = (54f * d).toInt()
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - ring.strokeWidth / 2f - 1f * d

        // 底环：很淡，只提供"这是一个环"的轮廓
        ring.alpha = 48
        canvas.drawCircle(cx, cy, r, ring)

        if (running) {
            // 主弧：不透明；尾端再加一小段半透明弧，做出"拖动残影"的速度感
            ring.alpha = 255
            arcRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(arcRect, angle, 78f, false, ring)

            ring.alpha = 90
            canvas.drawArc(arcRect, angle - 26f, 22f, false, ring)
        } else {
            ring.alpha = 255
            canvas.drawCircle(cx, cy, 4f * d, core)
        }
        ring.alpha = 255
    }
}

/**
 * 自绘开关：系统 Switch 在 MIUI 上会被套成橙色胶囊、在类原生上是灰绿，
 * 自绘保证配色统一，并且带弹性动画。
 *
 * 0.9.12：去掉 `setLayerType(LAYER_TYPE_SOFTWARE)`。原本是为了让
 * `setShadowLayer` 生效，但那等于让这个 View 放弃硬件加速、每帧在软件层重绘。
 * 现在不用阴影，改用一个稍大的半透明圆模拟"拇指落在轨道上的厚度"，
 * 效果接近，代价几乎为零。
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
    private var animator: android.animation.ValueAnimator? = null

    private val offColor: Int get() = if (Ui.night) 0xFF333F46.toInt() else 0xFFD6DDE1.toInt()
    private val onColor: Int get() = Ui.BRAND

    var isOn: Boolean = initiallyOn
        set(v) {
            if (field == v) return
            field = v
            animateTo(if (v) 1f else 0f)
        }

    init {
        isClickable = true
        setOnClickListener {
            isOn = !isOn
            onToggle(isOn)
        }
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        val a = android.animation.ValueAnimator.ofFloat(progress, target).apply {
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
 * 0.9.12 重做视觉：柱子更细、顶部圆角更圆（ios 的胶囊柱），
 * 今天用渐变色柱 + 更实的标签，其余按时间由近到远递减饱和度。
 * 零值的日子画一条很矮的胶囊而不是细线，保持节奏又不会显得"断档"。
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
                // 今天：上深下浅的渐变，视觉锚点，但亮度克制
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
                // 历史：按"越早越淡"降饱和度，最低保到能看见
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

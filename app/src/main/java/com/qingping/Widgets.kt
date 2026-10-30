package com.qingping

import android.animation.ValueAnimator
import android.content.Context
import android.os.SystemClock
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min

/**
 * 自绘控件（0.9 新增）：系统控件样式受 ROM 主题影响太大，
 * 自绘才能保证在小米/澎湃 OS、类原生、Android 15 上长得一样。
 */

/** 颜色线性插值，t ∈ [0,1] */
/** 状态光环的重绘间隔（约 30fps） */
private const val FRAME_INTERVAL_MS = 33L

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
 * 状态环：服务运行中时有一小段弧在转，静止时是一个完整的淡环 + 中心实心点。
 * 只做状态指示，不承载任何数据，所以不存在"进度"的误导。
 */
class SpinnerRingView(ctx: Context) : View(ctx) {

    private val d = ctx.resources.displayMetrics.density

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.4f * d
        color = Color.WHITE
    }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    // 复用同一个 RectF。原来每帧 new 一个，120Hz 屏上等于每秒制造 120 个短命对象。
    private val arcRect = RectF()
    private var angle = -90f
    private var anim: ValueAnimator? = null
    private var lastFrameAt = 0L

    /** 是否旋转（= 拦截引擎正在运行） */
    var running: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            if (v) startSpin() else stopSpin()
            invalidate()
        }

    private fun startSpin() {
        if (anim != null) return
        lastFrameAt = 0L
        val a = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                // 限到约 30fps。这个光环只是个"服务在跑"的状态指示，跟着 120Hz
                // 满帧转圈等于让 GPU 常驻有活干，对一个后台常驻服务不划算；
                // 30fps 看起来仍然顺滑，一秒钟却少重绘 90 次。
                val now = SystemClock.uptimeMillis()
                if (now - lastFrameAt < FRAME_INTERVAL_MS) return@addUpdateListener
                lastFrameAt = now
                angle = (it.animatedValue as Float) - 90f
                invalidate()
            }
        }
        anim = a
        a.start()
    }

    /** 页面不可见时挂起动画（保留当前角度，回来接着转） */
    private fun pauseSpin() {
        val a = anim ?: return
        if (!a.isPaused) a.pause()
    }

    private fun resumeSpin() {
        val a = anim ?: return
        if (a.isPaused) {
            lastFrameAt = 0L
            a.resume()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) resumeSpin() else pauseSpin()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) resumeSpin() else pauseSpin()
    }

    override fun onDetachedFromWindow() {
        stopSpin()
        super.onDetachedFromWindow()
    }

    private fun stopSpin() {
        anim?.cancel()
        anim = null
        angle = -90f
    }

    /** 页面离开前台时调用：停掉动画，同时把状态复位，回来时能重新转起来 */
    fun stop() {
        running = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = (52f * d).toInt()
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - ring.strokeWidth / 2f - 2f * d

        ring.alpha = 56
        canvas.drawCircle(cx, cy, r, ring)
        ring.alpha = 255

        if (running) {
            arcRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(arcRect, angle, 92f, false, ring)
        } else {
            canvas.drawCircle(cx, cy, 4.2f * d, core)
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
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private var progress = if (initiallyOn) 1f else 0f
    private var animator: ValueAnimator? = null

    private val offColor: Int get() = if (Ui.night) 0xFF36444B.toInt() else 0xFFD3DDE2.toInt()
    private val onColor: Int get() = Ui.BRAND

    var isOn: Boolean = initiallyOn
        set(v) {
            if (field == v) return
            field = v
            animateTo(if (v) 1f else 0f)
        }

    init {
        isClickable = true
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        setOnClickListener {
            isOn = !isOn
            onToggle(isOn)
        }
        thumb.setShadowLayer(1.6f * d, 0f, 0.8f * d, 0x40000000)
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        val a = ValueAnimator.ofFloat(progress, target).apply {
            duration = 170L
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
        }
        animator = a
        a.start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((46f * d).toInt(), (28f * d).toInt())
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
        canvas.drawCircle(cx, h / 2f, rad, thumb)
    }
}

/**
 * 近 N 天拦截趋势的迷你柱状图。
 * 今天用品牌色实心柱，越早越淡；数值为 0 的日子画一条 3dp 的底色短线，保持节奏感。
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
            (92f * d).toInt()
        }
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val n = values.size
        if (n == 0) {
            txt.textSize = sp(11f)
            txt.color = Ui.TEXT_3
            canvas.drawText("暂无数据", width / 2f, height / 2f, txt)
            return
        }

        val band = width.toFloat() / n
        val labelSize = sp(10f)
        val labelH = labelSize * 1.9f
        val chartBottom = height - labelH
        val chartTop = sp(13f)
        val maxV = (values.maxOrNull() ?: 0).coerceAtLeast(1)
        val barW = min(band * 0.44f, 22f * d)
        val radius = barW / 2f

        txt.textAlign = Paint.Align.CENTER

        for (i in 0 until n) {
            val cx = band * i + band / 2f
            val v = values[i]
            val isToday = i == n - 1

            val hRatio = v.toFloat() / maxV
            val avail = chartBottom - chartTop
            val bh = if (v <= 0) 3f * d else (avail * hRatio).coerceAtLeast(6f * d)
            val top = chartBottom - bh

            // 时间越近颜色越实
            val t = if (n == 1) 1f else (i.toFloat() / (n - 1)) * 0.75f
            bar.color = if (v <= 0) {
                if (Ui.night) 0xFF2E3B41.toInt() else 0xFFE3EAED.toInt()
            } else {
                lerpColor(Ui.BRAND_SOFT, Ui.BRAND, 0.45f + t * 0.55f)
            }

            val left = cx - barW / 2f
            val right = cx + barW / 2f
            if (isToday && v > 0) {
                // 今天的柱子加一圈淡底，作为视觉锚点
                bar.color = Ui.BRAND
            }
            canvas.drawRoundRect(left, top, right, chartBottom, radius, radius, bar)

            if (v > 0) {
                txt.textSize = sp(10f)
                txt.color = if (isToday) Ui.BRAND_DEEP else Ui.TEXT_2
                canvas.drawText(v.toString(), cx, top - 4f * d, txt)
            }

            if (i < labels.size) {
                txt.textSize = labelSize
                txt.color = if (isToday) Ui.BRAND_DEEP else Ui.TEXT_3
                canvas.drawText(labels[i], cx, height - 3f * d, txt)
            }
        }
    }
}

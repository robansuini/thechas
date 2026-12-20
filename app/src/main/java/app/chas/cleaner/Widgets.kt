package app.chas.cleaner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import java.util.Random

/** The Chas! palette: deep night and warm dust. */
object Pal {
    const val BG0 = 0xFF0D0B18.toInt()
    const val BG1 = 0xFF1A1433.toInt()
    const val CARD = 0xFF211A3B.toInt()
    const val CARD2 = 0xFF2A2250.toInt()
    const val STROKE = 0xFF31295A.toInt()
    const val TEXT = 0xFFF3EFFF.toInt()
    const val MUTED = 0xFFA79FC4.toInt()
    const val DUST = 0xFFFFB547.toInt()
    const val EMBER = 0xFFFF7A59.toInt()
    const val SAND = 0xFFF3D9A4.toInt()
    const val VIOLET = 0xFF8B6CFF.toInt()
    const val GOOD = 0xFF5BD6A0.toInt()
    const val DANGER = 0xFFFF5A6E.toInt()
}

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeWidth: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (strokeWidth > 0) setStroke(strokeWidth, stroke)
}

fun brandGradient(radius: Float) = GradientDrawable(
    GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Pal.VIOLET, Pal.EMBER)
).apply { cornerRadius = radius }

/**
 * "Hold to confirm" button: it fills while you keep your finger down and only fires
 * when full. Prevents accidental snaps without confirmation dialogs. Sliding the finger off
 * cancels it. With TalkBack, "double tap and hold" (the long-click action) is the hold.
 */
class HoldButton(ctx: Context, private val base: Int, private val fill: Int) : View(ctx) {
    var label = ""
        set(v) { field = v; contentDescription = v; invalidate() }
    var armed = true
        set(v) { field = v; invalidate() }
    var onComplete: (() -> Unit)? = null
    var onShortTap: (() -> Unit)? = null

    private val holdMs = 850f
    private val d = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = base }
    private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val txt = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val clip = Path()
    private var progress = 0f
    private var downAt = 0L
    private var holding = false
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    init {
        isClickable = true
        isHapticFeedbackEnabled = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((200 * d).toInt(), widthMeasureSpec), (56 * d).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2
        rect.set(0f, 0f, w, h)
        bg.alpha = if (armed) 255 else 110
        c.drawRoundRect(rect, r, r, bg)
        if (progress > 0f) {
            c.save()
            clip.reset()
            clip.addRoundRect(rect, r, r, Path.Direction.CW)
            c.clipPath(clip)
            c.drawRect(0f, 0f, w * progress, h, fg)
            c.restore()
        }
        txt.alpha = if (armed) 255 else 150
        val t = TextUtils.ellipsize(label, txt, w - 32 * d, TextUtils.TruncateAt.END).toString()
        c.drawText(t, w / 2, h / 2 - (txt.descent() + txt.ascent()) / 2, txt)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!holding) return
            progress = ((SystemClock.uptimeMillis() - downAt) / holdMs).coerceAtMost(1f)
            invalidate()
            if (progress >= 1f) {
                holding = false
                progress = 0f
                performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                invalidate()
                onComplete?.invoke()
            } else postOnAnimation(this)
        }
    }

    /** Stops a hold in progress without firing anything. */
    private fun stopHold() {
        holding = false
        progress = 0f
        removeCallbacks(tick)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stopHold()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!armed) return true
                holding = true
                downAt = SystemClock.uptimeMillis()
                parent?.requestDisallowInterceptTouchEvent(true)
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                postOnAnimation(tick)
            }
            MotionEvent.ACTION_MOVE -> {
                val out = e.x < -slop || e.y < -slop || e.x > width + slop || e.y > height + slop
                if (holding && out) stopHold()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasHolding = holding
                val p = progress
                stopHold()
                if (wasHolding && e.actionMasked == MotionEvent.ACTION_UP && p < 0.35f) onShortTap?.invoke()
                if (!armed && e.actionMasked == MotionEvent.ACTION_UP) onShortTap?.invoke()
                if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (armed) info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, label))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_LONG_CLICK -> { if (armed) onComplete?.invoke(); return armed }
            AccessibilityNodeInfo.ACTION_CLICK -> { onShortTap?.invoke(); return true }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * Particle layer that only exists while a snap is running.
 * Primitive arrays and no per-frame allocations: cheap even on modest phones.
 * In reverse mode the dust gathers towards the center (reverse snap).
 */
class DustView(ctx: Context, private val reverse: Boolean) : View(ctx) {
    private val n = 520
    private val x = FloatArray(n)
    private val y = FloatArray(n)
    private val vx = FloatArray(n)
    private val vy = FloatArray(n)
    private val life = FloatArray(n)
    private val maxLife = FloatArray(n)
    private val size = FloatArray(n)
    private val col = IntArray(n)
    private val d = resources.displayMetrics.density
    private val rnd = Random()
    private val p = Paint()
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Pal.TEXT
        textSize = 17f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val palette = if (reverse) intArrayOf(Pal.VIOLET, Pal.GOOD, Pal.SAND, Pal.TEXT)
    else intArrayOf(Pal.DUST, Pal.EMBER, Pal.SAND, 0xFFBFAF96.toInt(), Pal.VIOLET)
    private var running = true
    private var dim = 0f
    private var last = 0L
    private var started = false
    var message = ""
    var onFinished: (() -> Unit)? = null

    init {
        isClickable = true   // blocks touches while animating
    }

    private fun spawn(count: Int) {
        var made = 0
        var i = 0
        while (i < n && made < count) {
            if (life[i] <= 0f) {
                val w = width.toFloat()
                val h = height.toFloat()
                if (reverse) {
                    // start scattered and travel to the center
                    x[i] = rnd.nextFloat() * w
                    y[i] = rnd.nextFloat() * h
                    val tx = w / 2 + (rnd.nextFloat() - 0.5f) * w * 0.3f
                    val ty = h * 0.45f + (rnd.nextFloat() - 0.5f) * h * 0.2f
                    maxLife[i] = 0.8f + rnd.nextFloat() * 0.6f
                    vx[i] = (tx - x[i]) / maxLife[i]
                    vy[i] = (ty - y[i]) / maxLife[i]
                } else {
                    x[i] = rnd.nextFloat() * w
                    y[i] = h * (0.12f + rnd.nextFloat() * 0.76f)
                    vx[i] = (40 + rnd.nextFloat() * 140) * d
                    vy[i] = -(20 + rnd.nextFloat() * 110) * d
                    maxLife[i] = 0.8f + rnd.nextFloat() * 1.3f
                }
                life[i] = maxLife[i]
                size[i] = (1.5f + rnd.nextFloat() * 3.5f) * d
                col[i] = palette[rnd.nextInt(palette.size)]
                made++
            }
            i++
        }
    }

    fun finish() {
        running = false
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (last == 0L) 0.016f else ((now - last) / 1000f).coerceAtMost(0.05f)
        last = now
        if (!started && width > 0) { spawn(n * 2 / 3); started = true }
        dim = if (running) (dim + dt * 2.2f).coerceAtMost(0.78f) else (dim - dt * 1.6f).coerceAtLeast(0f)
        c.drawColor(Color.argb((dim * 255).toInt(), 13, 11, 24))
        if (running) spawn((dt * 360).toInt().coerceAtLeast(1))

        var any = false
        for (i in 0 until n) {
            if (life[i] <= 0f) continue
            life[i] -= dt
            if (!reverse) { vx[i] += 30 * d * dt; vy[i] -= 12 * d * dt }
            x[i] += vx[i] * dt
            y[i] += vy[i] * dt
            val a = (life[i] / maxLife[i]).coerceIn(0f, 1f)
            p.color = col[i]
            p.alpha = ((if (reverse) 1f - a * 0.6f else a) * 255).toInt()
            c.drawRect(x[i], y[i], x[i] + size[i], y[i] + size[i], p)
            any = true
        }
        if (message.isNotEmpty()) {
            tp.alpha = ((dim / 0.78f) * 255).toInt().coerceIn(0, 255)
            c.drawText(message, width / 2f, height * 0.45f, tp)
        }
        if (running || any || dim > 0.01f) postInvalidateOnAnimation()
        else onFinished?.invoke()
    }
}

/** Storage bar: used space (violet) and the part that is easy to free (dust). */
class StorageBar(ctx: Context) : View(ctx) {
    var used = 0f
    var freeable = 0f
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((200 * d).toInt(), widthMeasureSpec), (10 * d).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val rad = h / 2
        p.color = Pal.STROKE
        r.set(0f, 0f, w, h); c.drawRoundRect(r, rad, rad, p)
        val u = used.coerceIn(0f, 1f)
        p.color = Pal.VIOLET
        r.set(0f, 0f, w * u, h); c.drawRoundRect(r, rad, rad, p)
        val f = freeable.coerceIn(0f, u)
        if (f > 0f) {
            p.color = Pal.DUST
            r.set(w * (u - f), 0f, w * u, h); c.drawRoundRect(r, rad, rad, p)
        }
    }
}

/** Square FrameLayout for thumbnail grid cells. */
class SquareFrame(ctx: Context) : FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

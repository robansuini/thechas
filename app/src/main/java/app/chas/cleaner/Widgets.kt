package app.chas.cleaner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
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

/** Text size in px, following the user's font size. */
private fun View.sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

/**
 * "Hold to confirm" button: it fills while you keep your finger (or the Enter key) down and only
 * fires when full. Prevents accidental snaps without confirmation dialogs. Sliding the finger off
 * cancels it. With TalkBack, "double tap and hold" (the long-click action) is the hold.
 *
 * It ignores touches that go through another app's window, which could trick someone into
 * holding it. [permanent] buttons, for what can't be undone, do so even if that window only
 * covers some other part of the screen.
 */
class HoldButton(ctx: Context, private val base: Int, private val fill: Int, private val permanent: Boolean = false) : View(ctx) {
    var label = ""
        set(v) {
            if (field == v) return
            field = v; contentDescription = v; text = null
            requestLayout(); invalidate()
        }
    var armed = true
        set(v) { field = v; invalidate() }
    var onComplete: (() -> Unit)? = null
    var onShortTap: (() -> Unit)? = null
    /** Another app's window is on top, so the touch was ignored. */
    var onCovered: (() -> Unit)? = null

    private val holdMs = 850f
    private val d = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = base }
    private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.TEXT; style = Paint.Style.STROKE; strokeWidth = 2 * d }
    private val txt = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(15f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private var text: StaticLayout? = null
    private val rect = RectF()
    private val clip = Path()
    private var progress = 0f
    private var downAt = 0L
    private var holding = false
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    init {
        isClickable = true
        isFocusable = true
        defaultFocusHighlightEnabled = false   // it draws its own ring
        isHapticFeedbackEnabled = true
    }

    /** The label for a button [w] px wide: large text takes more lines instead of losing the amount. */
    private fun textFor(w: Int): StaticLayout {
        val room = (w - 32 * d).toInt().coerceAtLeast(1)
        text?.let { if (it.width == room) return it }
        return StaticLayout.Builder.obtain(label, 0, label.length, txt, room)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END)
            .build().also { text = it }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize((200 * d).toInt(), widthMeasureSpec)
        setMeasuredDimension(w, maxOf((56 * d).toInt(), textFor(w).height + (24 * d).toInt()))
    }

    private fun drawText(c: Canvas, color: Int) {
        val t = textFor(width)
        txt.color = color
        txt.alpha = if (armed) 255 else 150
        c.save()
        c.translate(16 * d, (height - t.height) / 2f)
        t.draw(c)
        c.restore()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = minOf(h / 2, 28 * d)
        rect.set(0f, 0f, w, h)
        bg.alpha = if (armed) 255 else 110
        c.drawRoundRect(rect, r, r, bg)
        drawText(c, Color.WHITE)
        if (progress > 0f) {
            c.save()
            clip.reset()
            clip.addRoundRect(rect, r, r, Path.Direction.CW)
            c.clipPath(clip)
            c.clipRect(0f, 0f, w * progress, h)
            c.drawRect(rect, fg)
            drawText(c, Pal.BG0)   // dark text reads better on the bright fill
            c.restore()
        }
        if (isFocused) {
            rect.inset(d, d)
            c.drawRoundRect(rect, r - d, r - d, ring)
        }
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

    private fun startHold() {
        if (!armed) return
        holding = true
        downAt = SystemClock.uptimeMillis()
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        postOnAnimation(tick)
    }

    /** Stops a hold in progress without firing anything. */
    private fun stopHold() {
        holding = false
        progress = 0f
        removeCallbacks(tick)
        invalidate()
    }

    /** Let go: a hold that had barely started was a tap, which only explains how this works. */
    private fun release() {
        val tapped = !armed || holding && progress < 0.35f
        stopHold()
        if (tapped) onShortTap?.invoke()
    }

    override fun onDetachedFromWindow() {
        stopHold()
        super.onDetachedFromWindow()
    }

    override fun onFilterTouchEventForSecurity(e: MotionEvent): Boolean {
        val covered = MotionEvent.FLAG_WINDOW_IS_OBSCURED or
            if (permanent) MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED else 0
        if (e.flags and covered == 0) return super.onFilterTouchEventForSecurity(e)
        stopHold()
        if (e.actionMasked == MotionEvent.ACTION_DOWN) onCovered?.invoke()
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (armed) parent?.requestDisallowInterceptTouchEvent(true)
                startHold()
            }
            MotionEvent.ACTION_MOVE -> {
                val out = e.x < -slop || e.y < -slop || e.x > width + slop || e.y > height + slop
                if (holding && out) stopHold()
            }
            MotionEvent.ACTION_UP -> { release(); performClick() }
            MotionEvent.ACTION_CANCEL -> stopHold()
        }
        return true
    }

    private fun isConfirm(key: Int) = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER ||
        key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_SPACE

    override fun onKeyDown(keyCode: Int, e: KeyEvent): Boolean {
        if (!isConfirm(keyCode)) return super.onKeyDown(keyCode, e)
        if (e.repeatCount == 0) startHold()
        return true
    }

    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean {
        if (!isConfirm(keyCode)) return super.onKeyUp(keyCode, e)
        if (e.isCanceled) stopHold() else release()
        return true
    }

    override fun onFocusChanged(gain: Boolean, direction: Int, previous: Rect?) {
        super.onFocusChanged(gain, direction, previous)
        stopHold()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) stopHold()   // the key or finger may be let go in another window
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
        textSize = sp(17f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val palette = if (reverse) intArrayOf(Pal.VIOLET, Pal.GOOD, Pal.SAND, Pal.TEXT)
    else intArrayOf(Pal.DUST, Pal.EMBER, Pal.SAND, 0xFFBFAF96.toInt(), Pal.VIOLET)
    private var running = true
    private var dim = 0f
    private var last = 0L
    private var started = false
    private var ended = false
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
        else if (!ended) {
            ended = true
            post { onFinished?.invoke() }   // it removes this view, which can't happen while drawing
        }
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

package nl.tv.ravcast

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.max
import kotlin.random.Random

/**
 * Soft drifting bokeh balls over a dark gradient. ~20 fps, no blur, pre-built shaders.
 * Low alpha and constant motion keep it OLED-friendly. Paused while the activity is stopped.
 */
class BokehView(ctx: Context) : View(ctx) {

    private class Ball(var x: Float, var y: Float, val r: Float, val vx: Float, val vy: Float, val paint: Paint)

    private val palette = intArrayOf(
        0xFFFFB46B.toInt(), // amber
        0xFFFF7A9C.toInt(), // rose
        0xFF7FD6D0.toInt(), // teal
        0xFFB59CFF.toInt(), // lavender
        0xFF8FB8FF.toInt(), // soft blue
    )
    private val balls = ArrayList<Ball>()
    private val bgPaint = Paint()
    private var lastFrame = 0L
    var running = false
        set(value) {
            field = value
            lastFrame = SystemClock.uptimeMillis()
            if (value) postInvalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        bgPaint.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(0xFF080B18.toInt(), 0xFF120F26.toInt(), 0xFF1C0F24.toInt()), null, Shader.TileMode.CLAMP)
        balls.clear()
        val rnd = Random(7)
        val d = resources.displayMetrics.density
        repeat(16) {
            val r = (40 + rnd.nextFloat() * 130) * d
            val color = palette[rnd.nextInt(palette.size)]
            val a = 0.06f + rnd.nextFloat() * 0.14f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(0f, 0f, r,
                    intArrayOf(withAlpha(color, a), withAlpha(color, a * 0.85f), withAlpha(color, a * 0.45f), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.7f, 0.9f, 1f), Shader.TileMode.CLAMP)
            }
            val speed = (4 + rnd.nextFloat() * 10) * d // px per second
            val angle = rnd.nextFloat() * 6.283f
            balls += Ball(rnd.nextFloat() * w, rnd.nextFloat() * h, r,
                kotlin.math.cos(angle) * speed, kotlin.math.sin(angle) * speed, paint)
        }
    }

    private fun withAlpha(c: Int, a: Float) = Color.argb((a * 255).toInt(), Color.red(c), Color.green(c), Color.blue(c))

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val now = SystemClock.uptimeMillis()
        val dt = if (running) max(0L, now - lastFrame).coerceAtMost(200L) / 1000f else 0f
        lastFrame = now
        for (b in balls) {
            b.x += b.vx * dt
            b.y += b.vy * dt
            // wrap around so balls drift in and out of view
            if (b.x < -b.r) b.x = w + b.r
            if (b.x > w + b.r) b.x = -b.r
            if (b.y < -b.r) b.y = h + b.r
            if (b.y > h + b.r) b.y = -b.r
            canvas.save()
            canvas.translate(b.x, b.y)
            canvas.drawCircle(0f, 0f, b.r, b.paint)
            canvas.restore()
        }
        if (running) postInvalidateDelayed(50)
    }
}

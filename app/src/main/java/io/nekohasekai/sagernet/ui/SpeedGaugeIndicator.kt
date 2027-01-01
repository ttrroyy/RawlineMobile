package app.rawline.mobile.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/** The desktop's speed test mark (NewHome.cpp): a gauge whose needle sweeps while the server is measured. */
internal class SpeedGaugeIndicator(context: Context) : View(context) {
    private val unit = resources.displayMetrics.density
    private val ink = MobilePalette.text
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * unit
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f + 3 * unit
        val r = 10 * unit
        // From the clock, so a row drawn anew goes on from the same place.
        val swing = sin(Math.toRadians((SystemClock.uptimeMillis() * 0.27) % 360)).toFloat()
        line.color = (ink and 0x00FFFFFF) or (90 shl 24)
        canvas.drawArc(x - r, y - r, x + r, y + r, 160f, 220f, false, line)
        line.color = ink
        canvas.drawArc(x - r, y - r, x + r, y + r, 160f, 110f + 95f * swing, false, line)
        val angle = Math.toRadians(90.0 - 95.0 * swing)
        canvas.drawLine(x, y, x + (cos(angle) * r * .72).toFloat(), y - (sin(angle) * r * .72).toFloat(), line)
        canvas.drawCircle(x, y, 2 * unit, dot)
        postInvalidateOnAnimation()
    }
}

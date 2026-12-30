package app.rawline.mobile.ui

import android.graphics.*
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils

/** The new style's surface: a translucent body, a little lighter at the top, and one thin even rim. */
class MobileGlass(val radius: Float, private val tint: Int? = null) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private var corner = 0f
    private var body: Shader? = null
    private var rim: Shader? = null
    private val density get() = android.content.res.Resources.getSystem().displayMetrics.density

    override fun onBoundsChange(bounds: Rect) {
        if (MobileStyle.material) {
            corner = minOf(radius, bounds.height() / 2f, bounds.width() / 2f)
            box.set(bounds)
            return
        }
        val light = MobilePalette.light
        val h = bounds.height().toFloat().coerceAtLeast(1f)
        val top = bounds.top.toFloat()
        corner = minOf(radius, h / 2, bounds.width() / 2f)
        val inset = density * .5f
        box.set(bounds); box.inset(inset, inset)
        val pastel = MobileStyle.pastel
        val high = tint?.let { ColorUtils.setAlphaComponent(it, if (pastel && light) 88 else if (pastel) 96 else if (light) 36 else 44) } ?: when {
            pastel && light -> Color.argb(248, 255, 255, 255)
            pastel -> Color.argb(236, 54, 46, 82)
            light -> Color.argb(205, 255, 255, 255)
            else -> Color.argb(15, 255, 255, 255)
        }
        val low = tint?.let { ColorUtils.setAlphaComponent(it, if (pastel && light) 48 else if (pastel) 64 else if (light) 20 else 26) } ?: when {
            pastel && light -> Color.argb(242, 255, 250, 252)
            pastel -> Color.argb(230, 36, 40, 70)
            light -> Color.argb(160, 248, 248, 250)
            else -> Color.argb(9, 255, 255, 255)
        }
        body = LinearGradient(0f, top, 0f, top + h, high, low, Shader.TileMode.CLAMP)
        val line = tint ?: if (pastel) Color.WHITE else if (light) Color.BLACK else Color.WHITE
        val rimTop = if (tint != null) 90 else if (pastel && light) 200 else if (pastel) 56 else if (light) 20 else 30
        val rimBottom = if (tint != null) 50 else if (pastel && light) 70 else if (pastel) 24 else if (light) 12 else 14
        rim = LinearGradient(0f, top, 0f, top + h,
            ColorUtils.setAlphaComponent(line, rimTop),
            ColorUtils.setAlphaComponent(line, rimBottom), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        if (MobileStyle.material) {
            paint.style = Paint.Style.FILL
            paint.color = MobileSegment.fill(tint)
            canvas.drawRoundRect(box, corner, corner, paint)
            return
        }
        if (MobileStyle.pastel && tint == null) {
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = Color.argb(if (MobilePalette.light) 28 else 64, 60, 36, 100)
            val shadow = RectF(box)
            shadow.offset(0f, density * 5f)
            canvas.drawRoundRect(shadow, corner, corner, paint)
        }
        paint.style = Paint.Style.FILL
        paint.shader = body
        canvas.drawRoundRect(box, corner, corner, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density * .75f
        paint.shader = rim
        canvas.drawRoundRect(box, corner, corner, paint)
        paint.shader = null
    }
    override fun getOutline(outline: Outline) { outline.setRoundRect(bounds, minOf(radius, bounds.height() / 2f)) }
    override fun setAlpha(alpha: Int) { }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * A row of a Material 3 grouped list: the group's outer corners are round, those between its rows nearly square.
 * [edges] tells whether the row is the first and the last of its group, asked at every draw: rows come, go and move.
 */
class MobileSegment(private val tint: Int? = null, private val edges: () -> Pair<Boolean, Boolean>) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val box = RectF()
    // Not in draw: the style is read from the database.
    private val color = fill(tint)

    override fun draw(canvas: Canvas) {
        val density = android.content.res.Resources.getSystem().displayMetrics.density
        val (first, last) = edges()
        val top = (if (first) OUTER_DP else INNER_DP) * density
        val bottom = (if (last) OUTER_DP else INNER_DP) * density
        box.set(bounds)
        path.rewind()
        path.addRoundRect(box, floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom), Path.Direction.CW)
        paint.color = color
        canvas.drawPath(path, paint)
    }
    override fun setAlpha(alpha: Int) { }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        const val OUTER_DP = 24f
        const val INNER_DP = 4f
        const val GAP_DP = 2
        /** For a row of a plain column, swipeable or not: its neighbours there decide the corners. */
        fun row(view: android.view.View, tint: Int?) = MobileSegment(tint) {
            val item = view.parent as? MobileSwipeTile ?: view
            val column = item.parent as? android.view.ViewGroup
            val index = column?.indexOfChild(item) ?: 0
            !joins(column?.getChildAt(index - 1)) to !joins(column?.getChildAt(index + 1))
        }
        private fun joins(item: android.view.View?): Boolean {
            val background = (item as? MobileSwipeTile)?.row?.background ?: item?.background
            return background is MobileSegment || (background as? android.graphics.drawable.RippleDrawable)?.getDrawable(0) is MobileSegment
        }
        /** Redraws the rows of [column] when one comes, goes or moves. */
        fun follow(column: android.view.ViewGroup) {
            column.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                for (index in 0 until column.childCount) column.getChildAt(index).let { ((it as? MobileSwipeTile)?.row ?: it).invalidate() }
            }
        }
        /** The flat fill of a Material 3 surface: plain, chosen (the accent) or a light wash of any other colour. */
        fun fill(tint: Int?) = when (tint) {
            null -> MobilePalette.surface
            MobilePalette.role(app.rawline.mobile.R.color.m3_primary) -> MobilePalette.role(app.rawline.mobile.R.color.m3_secondary_container)
            else -> ColorUtils.blendARGB(MobilePalette.surface, tint, .22f)
        }
    }
}

/** The panel at the bottom of the new style's home screen: the same glass, its top edge rising round the connect button. */
class MobileDockGlass(private val corner: Float, private val discY: Float, private val radius: Float, private val edge: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shape = Path()
    private var body: Shader? = null
    private var rim: Shader? = null
    private val density get() = android.content.res.Resources.getSystem().displayMetrics.density

    override fun onBoundsChange(bounds: Rect) {
        val inset = density * .5f
        val left = bounds.left + inset; val right = bounds.right - inset; val bottom = bounds.bottom - inset
        val top = bounds.top + edge; val centreY = bounds.top + discY; val cx = bounds.exactCenterX()
        val span = kotlin.math.sqrt(radius * radius - (top - centreY) * (top - centreY))
        val fillet = 16 * density
        // The arc starts a little above where the circle meets the edge, so a soft curve can join them.
        val start = Math.toDegrees(kotlin.math.atan2((top - centreY).toDouble(), -span.toDouble())).toFloat() + 14f
        val rad = Math.toRadians(start.toDouble())
        val joinX = (radius * kotlin.math.cos(rad)).toFloat(); val joinY = centreY + (radius * kotlin.math.sin(rad)).toFloat()
        shape.rewind()
        shape.moveTo(left, top + corner); shape.quadTo(left, top, left + corner, top)
        shape.lineTo(cx - span - fillet, top); shape.quadTo(cx - span, top, cx + joinX, joinY)
        shape.arcTo(RectF(cx - radius, centreY - radius, cx + radius, centreY + radius), start, 540f - 2f * start, false)
        shape.quadTo(cx + span, top, cx + span + fillet, top)
        shape.lineTo(right - corner, top); shape.quadTo(right, top, right, top + corner)
        shape.lineTo(right, bottom - corner); shape.quadTo(right, bottom, right - corner, bottom)
        shape.lineTo(left + corner, bottom); shape.quadTo(left, bottom, left, bottom - corner)
        shape.close()
        val light = MobilePalette.light
        // Pastel and Material You: the dock is one solid plate, as their rows are.
        val pastel = MobileStyle.pastel || MobileStyle.material
        val high = centreY - radius
        // Pastel's rows and cards are one solid plate (MobilePalette.shape): the dock is the same plate, not a glass of its own.
        val plate = if (MobileStyle.material) MobilePalette.surface else if (light) Color.WHITE else Color.rgb(42, 36, 62)
        val topColor = when {
            pastel -> plate
            light -> Color.argb(205, 255, 255, 255)
            else -> Color.argb(22, 255, 255, 255)
        }
        val bottomColor = when {
            pastel -> plate
            light -> Color.argb(160, 248, 248, 250)
            else -> Color.argb(9, 255, 255, 255)
        }
        body = LinearGradient(0f, high, 0f, bottom, topColor, bottomColor, Shader.TileMode.CLAMP)
        val line = if (pastel) Color.WHITE else if (light) Color.BLACK else Color.WHITE
        val rimTop = if (pastel) 0 else if (light) 24 else 44
        val rimBottom = if (pastel) 0 else if (light) 12 else 14
        rim = LinearGradient(0f, high, 0f, bottom, ColorUtils.setAlphaComponent(line, rimTop), ColorUtils.setAlphaComponent(line, rimBottom), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        paint.style = Paint.Style.FILL; paint.shader = body
        canvas.drawPath(shape, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = density * .75f; paint.shader = rim
        canvas.drawPath(shape, paint)
        paint.shader = null
    }
    override fun setAlpha(alpha: Int) { }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Where a remote, keyboard or car controller stands: a ring around the control in focus. Touch never shows it. */
object MobileFocusRing {
    fun attach(window: android.view.Window) {
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { old, now ->
            old?.foreground = null
            if (now == null || now.isInTouchMode || now.background is MobilePowerArtwork || now is android.widget.EditText) return@addOnGlobalFocusChangeListener
            // A list that takes the focus itself (its rows not loaded yet) ringed the whole screen, and the remote's
            // arrows searched past it: the focus goes on to its first row, now or once the rows are there.
            if (isList(now)) { now.post { enterList(now as android.view.ViewGroup) }; return@addOnGlobalFocusChangeListener }
            val density = now.resources.displayMetrics.density
            now.foreground = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = MobilePalette.rowDp * density
                setStroke((2 * density).toInt(), MobilePalette.text)
            }
        }
    }

    fun isList(view: android.view.View) = view is androidx.recyclerview.widget.RecyclerView || view is android.widget.ScrollView ||
        view is androidx.core.widget.NestedScrollView || view is android.widget.AbsListView

    private fun enterList(list: android.view.ViewGroup) {
        fun enter(): Boolean {
            if (!list.isFocused) return true
            if (list is androidx.recyclerview.widget.RecyclerView) {
                val layout = list.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
                val position = layout?.findFirstCompletelyVisibleItemPosition()?.takeIf { it >= 0 }
                    ?: layout?.findFirstVisibleItemPosition() ?: -1
                if (position >= 0 && layout?.findViewByPosition(position)?.requestFocus() == true) return true
            }
            val found = ArrayList<android.view.View>()
            list.addFocusables(found, android.view.View.FOCUS_DOWN)
            return found.firstOrNull { it !== list }?.requestFocus() == true
        }
        if (enter()) return
        list.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() { if (enter()) list.viewTreeObserver.removeOnGlobalLayoutListener(this) }
        })
    }
}

package app.rawline.mobile.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View

object MobileFeedback {
    /** A view tagged with this keeps its plain look when touched. */
    const val NONE = "mobileFeedbackNone"
    /** The new style, on the first touch of a window: whatever control lies under the finger presses like glass, set up here once. */
    fun onTouchDown(root: View, event: android.view.MotionEvent) {
        if(event.actionMasked!=android.view.MotionEvent.ACTION_DOWN) return
        val target=controlAt(root,event.x,event.y) ?: return
        // The connect button presses and animates by itself; a ripple around it would hide it from the home screen.
        if(target.background is MobilePowerArtwork || target.tag==NONE) return
        val density=target.resources.displayMetrics.density
        // Sheets and whole panels are clickable only to stop touches; the switch, inputs and lists have their own response.
        if(target.height>220*density || target is android.widget.EditText || target is android.widget.CompoundButton || target is android.widget.AbsListView) return
        if(target !is com.google.android.material.button.MaterialButton) apply(target)
    }
    private fun controlAt(view: View, x: Float, y: Float): View? {
        if(view.visibility!=View.VISIBLE || x<0 || y<0 || x>=view.width || y>=view.height) return null
        if(view is android.view.ViewGroup) for(index in view.childCount-1 downTo 0) {
            val child=view.getChildAt(index)
            controlAt(child,x+view.scrollX-child.left-child.translationX,y+view.scrollY-child.top-child.translationY)?.let { return it }
        }
        return view.takeIf { (it.isClickable || it.isLongClickable) && it.isEnabled }
    }
    fun apply(view: View, radius: Float = MobilePalette.rowDp.toFloat(), circle: Boolean = false, white: Boolean = false) {
        if(view.background is RippleDrawable) return
        // The ripple takes the control's own shape when its background has one, not the row's radius for all.
        val own=view.background
        val mask=GradientDrawable().apply {
            setColor(Color.WHITE)
            when {
                circle || (own is GradientDrawable && own.shape==GradientDrawable.OVAL) -> shape=GradientDrawable.OVAL
                own is MobileGlass -> cornerRadius=own.radius
                // Android 7–10 can throw instead of returning null for a uniform corner radius.
                own is GradientDrawable && android.os.Build.VERSION.SDK_INT>=24 -> runCatching { own.cornerRadii }.getOrNull()?.let { cornerRadii=it } ?: run { cornerRadius=own.cornerRadius }
                else -> cornerRadius=radius*view.resources.displayMetrics.density
            }
        }
        // A segment's corners depend on its place in the list: without a mask the ripple keeps to what it draws.
        val shape=if(own is MobileSegment) null else mask
        val colour=if(MobilePalette.light && !white) Color.argb(28,0,0,0) else Color.argb(56,255,255,255)
        view.background=RippleDrawable(ColorStateList.valueOf(colour),view.background,shape)
    }
}

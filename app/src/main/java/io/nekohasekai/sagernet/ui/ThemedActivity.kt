package app.rawline.mobile.ui

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import app.rawline.mobile.R
import app.rawline.mobile.utils.Theme
import app.rawline.mobile.widget.applyTopInset

abstract class ThemedActivity : AppCompatActivity, androidx.preference.PreferenceFragmentCompat.OnPreferenceDisplayDialogCallback {
    constructor() : super()
    constructor(contentLayoutId: Int) : super(contentLayoutId)

    companion object {
        // The scrims androidx.activity uses for 3-button navigation.
        private val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        private val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
    }

    var themeResId = 0
    var uiMode = 0
    open val isDialog = false

    /** Dark status bar icons (a light toolbar colour). */
    var lightStatusBar = false
        private set

    /** The new style's icons live in res/drawable-mcc999: only its screens ask for that country code, notifications and widgets never do. */
    override fun attachBaseContext(newBase: android.content.Context) {
        if (MobileStyle.throne) {
            // Before AppCompat takes the night mode: the colours of this theme come from values-night.
            Theme.applyNightTheme()
            super.attachBaseContext(newBase)
        } else super.attachBaseContext(newBase.createConfigurationContext(Configuration(newBase.resources.configuration).apply { mcc = 999 }))
        app.rawline.mobile.utils.RuText.refresh(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyLook()
        Theme.applyNightTheme()
        if (!isDialog) enableEdgeToEdge(statusBarStyle(), navigationBarStyle())

        // MobileNavigationStrip is what lies under the buttons; the system's own veil would only grey it.
        if (!isDialog && !MobileStyle.throne && android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false

        super.onCreate(savedInstanceState)
        MobileScreenMotion.fullFrameRate(window)
        MobileFocusRing.attach(window)
        if (!isDialog && !MobileStyle.throne) MobileScreenMotion.open(this)
        if (!isDialog) MobileScreenMotion.fadeAfterRecreate(this)
        if (MobileStyle.throne) {
            // The theme's own window, a dialog's included.
        } else if (!isDialog) {
            window.setBackgroundDrawable(MobileHomeBackdrop())
        } else {
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.setDimAmount(MobilePalette.windowDim)
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply {
                    blurBehindRadius = (MobilePalette.BLUR_DP * resources.displayMetrics.density).toInt()
                }
            }
        }
        if (!isDialog && !MobileStyle.throne) MobileNavigationStrip.attach(window)
        if (!isDialog && MobileStyle.winter) MobileSnow.attach(this)

        supportFragmentManager.registerFragmentLifecycleCallbacks(object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(manager: androidx.fragment.app.FragmentManager, fragment: androidx.fragment.app.Fragment, view: android.view.View, state: Bundle?) {
                if(fragment is androidx.preference.PreferenceFragmentCompat) MobileSettingsStyle.apply(fragment,view)
            }
            override fun onFragmentStarted(manager: androidx.fragment.app.FragmentManager, fragment: androidx.fragment.app.Fragment) {
                val dialog=(fragment as? androidx.fragment.app.DialogFragment)?.dialog as? androidx.appcompat.app.AlertDialog ?: return
                MobileAlertDialogBuilder.style(dialog)
            }
        },true)
        uiMode = resources.configuration.uiMode
    }

    private fun applyLook() = if (isDialog) Theme.applyDialog(this) else Theme.apply(this)

    /**
     * On a change of day, night or language AppCompat applies the base theme again, over the surface, the shapes and the
     * font: the screen that opened right after it had the stock switches and titles. This comes before any view is made.
     */
    override fun onNightModeChanged(mode: Int) {
        super.onNightModeChanged(mode)
        applyLook()
    }

    override fun onLocalesChanged(locales: androidx.core.os.LocaleListCompat) {
        super.onLocalesChanged(locales)
        applyLook()
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!MobileStyle.throne) MobileFeedback.onTouchDown(window.decorView, event)
        return super.dispatchTouchEvent(event)
    }

    override fun finish() {
        super.finish()
        if (!isDialog && !MobileStyle.throne) MobileScreenMotion.close(this)
    }

    override fun onPreferenceDisplayDialog(caller: androidx.preference.PreferenceFragmentCompat, pref: androidx.preference.Preference): Boolean =
        when(pref) {
            is androidx.preference.EditTextPreference -> { MobilePreferenceDialog.show(caller,pref); true }
            is androidx.preference.ListPreference -> MobileSelector.show(this,pref)
            else -> false
        }

    /** Status bar icons in contrast to the toolbar colour (dark icons on light bars such as the white theme's). */
    private fun statusBarStyle(): SystemBarStyle {
        val toolbar = if (MobileStyle.throne) MobilePalette.toolbar else MaterialColors.getColor(this, R.attr.colorPrimary, Color.BLACK)
        lightStatusBar = ColorUtils.calculateLuminance(toolbar) > 0.5
        return if (lightStatusBar) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
    }

    /** Navigation bar icons follow the window background. Android 7 has only white buttons: they keep the dark scrim. */
    private fun navigationBarStyle() =
        if (android.os.Build.VERSION.SDK_INT < 26 || MobileStyle.throne) SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { !MobilePalette.light }
        else SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { !MobilePalette.light }

    override fun onContentChanged() {
        super.onContentChanged()
        findViewById<AppBarLayout>(R.id.appbar)?.apply {
            applyTopInset()
            setBackgroundColor(MobilePalette.toolbar)
        }
        findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar)?.apply {
            setBackgroundColor(MobilePalette.toolbar)
            setTitleTextColor(MobilePalette.text)
            navigationIcon?.setTint(MobilePalette.text)
            post {
                for (i in 0 until childCount) {
                    val tv = getChildAt(i) as? TextView ?: continue
                    tv.maxLines = 1
                    androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                        tv, 13, 20, 1, android.util.TypedValue.COMPLEX_UNIT_SP,
                    )
                }
            }
        }
    }

    override fun setTheme(resId: Int) {
        super.setTheme(resId)

        themeResId = resId
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        if (newConfig.uiMode != uiMode) {
            uiMode = newConfig.uiMode
            ActivityCompat.recreate(this)
        }
    }

    fun snackbar(@StringRes resId: Int): Snackbar = snackbar("").setText(resId)
    fun snackbar(text: CharSequence): Snackbar = snackbarInternal(text).apply {
        val density=resources.displayMetrics.density
        // Pulled down or swiped sideways it goes away immediately, like system notifications.
        var downX=Float.NaN
        var downY=Float.NaN
        var swiping=false
        view.setOnTouchListener { bar,event ->
            when(event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX=event.rawX
                    downY=event.rawY
                    swiping=false
                }
                android.view.MotionEvent.ACTION_MOVE -> if(!downY.isNaN()) {
                    val dx=event.rawX-downX
                    val dy=(event.rawY-downY).coerceAtLeast(0f)
                    if (!swiping && (kotlin.math.abs(dx) > 8 * density || dy > 8 * density)) {
                        swiping = true
                        bar.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (swiping) {
                        if (kotlin.math.abs(dx) > dy) {
                            bar.translationX = dx
                            bar.translationY = 0f
                            bar.alpha = (1f - kotlin.math.abs(dx) / (bar.width.coerceAtLeast(1) * 0.7f)).coerceIn(0.2f, 1f)
                        } else {
                            bar.translationY = dy
                            bar.translationX = 0f
                            bar.alpha = (1f - dy / (bar.height.coerceAtLeast(1) * 1.2f)).coerceIn(0.2f, 1f)
                        }
                    }
                }
                android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL -> {
                    val dx = if (downX.isNaN()) 0f else event.rawX - downX
                    val dy = if (downY.isNaN()) 0f else event.rawY - downY
                    if (dy > 20 * density || kotlin.math.abs(dx) > 48 * density) {
                        dismiss()
                    } else {
                        bar.animate().translationX(0f).translationY(0f).alpha(1f).setDuration(120).start()
                    }
                    downX = Float.NaN
                    downY = Float.NaN
                    swiping = false
                }
            }
            swiping
        }
        if (MobileStyle.throne) {
            view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).maxLines = 10
            return@apply
        }
        setTextColor(MobilePalette.text)
        setActionTextColor(MobilePalette.accent(this@ThemedActivity))
        view.backgroundTintList=null
        view.background=android.graphics.drawable.GradientDrawable().apply {
            setColor(MobilePalette.frosted)
            cornerRadius=MobilePalette.cardDp*density
            setStroke(1,MobilePalette.outline)
        }
        view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).apply {
            maxLines = 10
            textSize=14f
        }
        view.findViewById<TextView>(com.google.android.material.R.id.snackbar_action)?.apply {
            textSize=14f
            MobileFeedback.apply(this)
        }
    }

    internal open fun snackbarInternal(text: CharSequence): Snackbar =
        Snackbar.make(findViewById(android.R.id.content), text, Snackbar.LENGTH_LONG)

}

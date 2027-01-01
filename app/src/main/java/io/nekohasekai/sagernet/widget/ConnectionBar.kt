package app.rawline.mobile.widget

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Outline
import android.text.format.Formatter
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import app.rawline.mobile.R
import app.rawline.mobile.bg.BaseService
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.utils.LanAddresses
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.dp2px
import app.rawline.mobile.ktx.dp2pxf
import app.rawline.mobile.ktx.getColorAttr
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.ui.test.LatencyColors
import app.rawline.mobile.ui.test.TestFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The connection at the bottom of the profiles screen: the server's name, the speeds or the state, the exit's flag and
 * the latency of the running connection (a tap measures it), and the start button.
 */
class ConnectionBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private companion object {
        const val LAN_REFRESH_MS = 3000L

        /** From this much room on, the bar stands at the end side with a fixed width. */
        const val WIDE_DP = 560
        const val WIDE_BAR_DP = 416
        const val SHOW_MS = 180L
    }

    val button: ServiceButton
    val body: View
    private val name: TextView
    private val status: TextView
    private val speeds: View
    private val down: TextView
    private val up: TextView
    private val lanLine: TextView
    private val check: View
    private val flag: TextView
    private val checkIcon: ImageView
    private val checkProgress: View
    private val latency: TextView

    private val owner get() = context as? LifecycleOwner
    private val corner = resources.getDimension(R.dimen.floating_corner_radius)
    private val surface = context.getColorAttr(R.attr.floatingBarColor)
    private val toned = context.getColorAttr(R.attr.barTintBlue) != context.getColorAttr(R.attr.onBarColor)
    private val latencyColors by lazy { LatencyColors.text(context, surface) }

    /** The URL test through the running connection, off the main thread. */
    lateinit var urlTest: () -> Int
    lateinit var report: (CharSequence) -> Unit

    /** The bar belongs on this screen; false from the moment it starts to leave. */
    var wanted = false
        private set

    /** Where other devices reach the mixed inbound, one line per local network; empty while they cannot. */
    var lanAddresses = ""
        private set

    private var state = BaseService.State.Idle
    private var stateReported = false
    private var profileId = 0L
    private var nameJob: Job? = null
    private var pollJob: Job? = null
    private var testJob: Job? = null
    private val exitListener = { showExit() }

    init {
        inflate(context, R.layout.layout_connection_bar, this)
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = MaterialShapeDrawable(ShapeAppearanceModel.builder().setAllCornerSizes(corner).build())
            .apply { fillColor = ColorStateList.valueOf(surface) }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, corner)
        }
        clipToOutline = true
        elevation = dp2pxf(4)
        // Taps between the parts must not reach the list below.
        isClickable = true
        isFocusable = false

        body = findViewById(R.id.connection_body)
        button = findViewById(R.id.connection_button)
        name = findViewById(R.id.connection_name)
        status = findViewById(R.id.connection_status)
        speeds = findViewById(R.id.connection_speeds)
        down = findViewById(R.id.connection_down)
        up = findViewById(R.id.connection_up)
        lanLine = findViewById(R.id.connection_lan)
        check = findViewById(R.id.connection_check)
        flag = findViewById(R.id.connection_flag)
        checkIcon = findViewById(R.id.connection_check_icon)
        checkProgress = findViewById(R.id.connection_check_progress)
        latency = findViewById(R.id.connection_latency)
        check.setOnClickListener { testConnection() }
        updateSpeed(0, 0)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val room = MeasureSpec.getSize(widthMeasureSpec)
        val width = if (room < dp2px(WIDE_DP)) room else dp2px(WIDE_BAR_DP)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    /** From outside, the D-pad comes to the button first. */
    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (hasFocus() || direction == FOCUS_FORWARD || direction == FOCUS_BACKWARD) super.addFocusables(views, direction, focusableMode)
        else button.addFocusables(views, direction, focusableMode)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ExitIp.listener = exitListener
        showExit()
        val owner = owner ?: return
        pollJob = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Polled: no public callback tells when the phone's own hotspot starts or stops.
                while (true) {
                    showLan()
                    delay(LAN_REFRESH_MS)
                }
            }
        }
    }

    // A rotation keeps the lookup; a destroyed activity drops it, since the service may restart unseen meanwhile.
    override fun onDetachedFromWindow() {
        if (ExitIp.listener === exitListener) ExitIp.listener = null
        if ((context as? Activity)?.isChangingConfigurations != true) ExitIp.clear()
        pollJob?.cancel()
        pollJob = null
        super.onDetachedFromWindow()
    }

    fun setShown(show: Boolean, animate: Boolean) {
        if (wanted == show && (show == isVisible || !show)) return
        wanted = show
        animate().cancel()
        val away = dp2pxf(24)
        if (!animate || !isLaidOut) {
            isVisible = show
            alpha = 1f
            translationY = 0f
        } else if (show) {
            if (!isVisible) {
                alpha = 0f
                translationY = away
            }
            isVisible = true
            animate().alpha(1f).translationY(0f).setDuration(SHOW_MS).withEndAction(null).start()
        } else {
            animate().alpha(0f).translationY(away).setDuration(SHOW_MS).withEndAction {
                if (!wanted) isVisible = false
            }.start()
        }
    }

    // ------------------------------------------------------------------------------------------------ state

    /** The profile the service runs, or would start. */
    fun showProfile(id: Long) {
        if (id != profileId) resetTest()
        profileId = id
        refreshName()
    }

    fun refreshName() {
        nameJob?.cancel()
        val id = profileId
        nameJob = owner?.lifecycleScope?.launch {
            val text = withContext(Dispatchers.IO) { if (id > 0L) ProfileManager.getProfile(id)?.displayName() else null }
            name.text = text ?: context.getString(R.string.widget_no_profile)
        }
    }

    fun changeState(state: BaseService.State, animate: Boolean) {
        // A pause repeats Stopped, which the button already shows.
        if (state != this.state || !animate) button.changeState(state, animate)
        if (state != this.state) resetTest()
        this.state = state
        val connected = state == BaseService.State.Connected
        when {
            connected -> ExitIp.ensure()
            // A new main window reports Idle before its service connection knows better: the lookup stays.
            state != BaseService.State.Idle || stateReported -> ExitIp.clear()
        }
        stateReported = true
        speeds.isVisible = connected
        status.isVisible = !connected
        check.isVisible = connected
        if (!connected) {
            updateSpeed(0, 0)
            status.text = when {
                state == BaseService.State.Connecting -> context.getText(R.string.connecting)
                state == BaseService.State.Stopping -> context.getText(R.string.stopping)
                else -> context.getText(R.string.not_connected)
            }
        }
        showExit()
        owner?.lifecycleScope?.launch { showLan() }
    }

    fun updateSpeed(txRate: Long, rxRate: Long) {
        fun rate(arrow: String, value: Long) =
            "$arrow\u2009" + context.getString(R.string.speed, Formatter.formatFileSize(context, value))
        down.text = rate("↓", rxRate)
        up.text = rate("↑", txRate)
    }

    /**
     * runningCountryInfo (mainwindow_view.cpp:151-165): the exit's flag. Hidden while exit_country_lookup is off:
     * ExitIp then holds no result and runs no lookup, a test's refresh() included.
     */
    private fun showExit() {
        val info = ExitIp.info?.takeIf { state == BaseService.State.Connected }
        val text = info?.let { TestFormat.flag(it.countryCode) }.orEmpty()
        flag.text = text
        flag.isVisible = text.isNotEmpty()
        flag.contentDescription = info?.let { TestFormat.countryName(it.countryCode) }
        flag.alpha = if (ExitIp.refreshing) 0.5f else 1f
    }

    /** label_inbound (mainwindow_view.cpp:343-352), on every local network the phone is on. */
    private suspend fun showLan() {
        val text = if (state == BaseService.State.Connected) withContext(Dispatchers.IO) { readLan() } else ""
        lanAddresses = if (state == BaseService.State.Connected) text else ""
        val line = lanAddresses.replace("\n", " · ")
        if (lanLine.text.toString() != line) lanLine.text = line
        lanLine.isVisible = line.isNotEmpty()
    }

    private fun readLan(): String {
        if (DataStore.mixedInboundDisabled || !DataStore.allowLanAccess) return ""
        val port = DataStore.inboundSocksPort
        val entries = LanAddresses.list(DataStore.inboundAddress)
        entries.singleOrNull()?.let { return context.getString(R.string.stats_mixed, "${it.ip}:$port") }
        return entries.joinToString("\n") { "${context.getString(it.network)}: ${it.ip}:$port" }
    }

    // ------------------------------------------------------------------------------------------------ test

    private fun resetTest() {
        testJob?.cancel()
        testJob = null
        showTest(testing = false, null)
    }

    private fun showTest(testing: Boolean, elapsed: Int?) {
        checkProgress.isVisible = testing
        latency.isVisible = !testing && elapsed != null
        checkIcon.isVisible = !testing && elapsed == null
        val text = when {
            elapsed == null -> ""
            elapsed > 0 -> "$elapsed\u00A0ms"
            else -> TestFormat.latency(context, elapsed)
        }
        latency.text = text
        if (elapsed != null && toned) latency.setTextColor(latencyColors.of(elapsed))
        val label = context.getString(R.string.connection_test)
        check.contentDescription = listOf(label, flag.contentDescription, text).filterNot { it.isNullOrEmpty() }.joinToString(", ")
        TooltipCompat.setTooltipText(check, label)
    }

    private fun testConnection() {
        if (testJob?.isActive == true) return
        showTest(testing = true, null)
        testJob = owner?.lifecycleScope?.launch {
            val result = withContext(Dispatchers.IO) { runCatching { urlTest() } }
            val elapsed = result.getOrNull()
            showTest(testing = false, elapsed)
            result.exceptionOrNull()?.let {
                Logs.w(it.toString())
                report(context.getString(R.string.connection_test_error, it.readableMessage))
            }
            // After the test, not beside it: one request at a time through the running connection.
            ExitIp.refresh()
        }
    }
}

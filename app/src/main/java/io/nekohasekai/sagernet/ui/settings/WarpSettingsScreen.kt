package app.rawline.mobile.ui.settings

import app.rawline.mobile.ui.showRowsNow
import app.rawline.mobile.ui.FirstFrame
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceDataStore
import androidx.preference.SwitchPreference
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.SettingValidators
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.database.preference.OnPreferenceDataStoreChangeListener
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.ktx.runOnIoDispatcher
import app.rawline.mobile.ktx.runOnMainDispatcher
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.types.Masque
import app.rawline.mobile.scan.ScanProfiles
import app.rawline.mobile.ui.MobileAlertDialogBuilder
import app.rawline.mobile.ui.MobileFeedback
import app.rawline.mobile.ui.MobilePalette
import app.rawline.mobile.ui.MobileSelector
import app.rawline.mobile.ui.ProfileSelectActivity
import app.rawline.mobile.ui.profile.profileSettingsIntent
import app.rawline.mobile.ui.scan.ScanClient
import app.rawline.mobile.ui.scan.WarpFinderActivity
import app.rawline.mobile.ui.warp.WarpClient
import app.rawline.mobile.ui.warp.WarpGenerate
import app.rawline.mobile.ui.warp.WarpProfiles
import app.rawline.mobile.utils.ru
import app.rawline.mobile.validation.Validation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Routing Settings › WARP, laid out like the desktop's WARP tab: the switch for all traffic with the WARP it uses, the
 * user's WARPs, and what only matters when Cloudflare does not answer. A WARP is saved only after a page opened through it.
 */
class WarpSettingsFragment : SettingsScreenFragment(R.xml.settings_warp) {

    private class Row(val id: Long, val name: String, val mode: String, val address: String, val handshakeOnly: Boolean, val region: String)

    private var rows = emptyList<Row>()
    private val selectedWarpIds = mutableSetOf<Long>()
    private var warpBackCallback: androidx.activity.OnBackPressedCallback? = null
    private var chosen = 0L
    /** The selected server when a WARP can go behind it; 0 otherwise. */
    private var serverId = 0L
    private var serverName = ""
    private var loaded = false
    private val model: Model by viewModels()
    private var progress: TextView? = null
    private var progressDialog: Dialog? = null
    /** The result of a try that waits for an answer; shown again after a rotation. */
    private var outcomeDialog: Dialog? = null
    private var formDialog: Dialog? = null
    private var readForm: (() -> NewWarp)? = null

    /** Outlives a rotation: the running checks, the WARP being added and the registrations not saved yet. */
    class Model : ViewModel() {
        internal val results = HashMap<Long, String>()
        internal val resultsChanged = MutableLiveData<Unit>()
        /** Kept until its WARP is saved, so another try does not register another device. */
        internal val identities = HashMap<String, WarpClient.Identity>()
        /** The filled in dialog a rotation closed, and the server picked for it meanwhile. */
        internal var form: NewWarp? = null
        internal var pickedServer = 0L
        internal var pending: NewWarp? = null
        /** What is being done for the new WARP; null when nothing is. */
        internal val progress = MutableLiveData<String?>()
        internal val outcome = MutableLiveData<Pair<NewWarp, WarpClient.Draft>?>()
        internal val saved = MutableLiveData<Unit>()
        private var checking = false
        private var job: Job? = null

        /** Opens a page through the WARP: directly, and behind the selected server when there is one. */
        internal fun check(id: Long, behind: Long, behindName: String) {
            if (checking) return
            checking = true
            results[id] = ru("Проверяю…")
            resultsChanged.value = Unit
            viewModelScope.launch {
                try {
                    val outbound = withContext(Dispatchers.IO) { WarpProfiles.byId(id) }
                    if (outbound == null) {
                        results.remove(id)
                        return@launch
                    }
                    val direct = WarpClient.check(outbound, 0L)
                    if (direct.error.isNotEmpty()) Logs.w("[WARP] ${direct.error}")
                    var text = ru("Напрямую") + ": " + checkText(direct)
                    if (behind > 0) {
                        val through = WarpClient.check(outbound, behind)
                        if (through.error.isNotEmpty()) Logs.w("[WARP] ${through.error}")
                        text += "\n«$behindName»: " + checkText(through)
                    }
                    results[id] = text
                } finally {
                    checking = false
                    resultsChanged.value = Unit
                }
            }
        }

        /** Registers and checks; nothing is saved unless a page opened through the new WARP. */
        internal fun prepare(request: NewWarp) {
            job?.cancel()
            outcome.value = null
            progress.value = ru("Регистрирую WARP в Cloudflare…")
            // Started once [job] is set: the first step may report before it suspends.
            job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                val own = coroutineContext[Job]
                val draft = try {
                    WarpClient.prepare(
                        request.mode, request.name, request.serverId, identities, request.handshakeOnly, request.handshakeRegion,
                        request.masqueSni, request.masquePort, request.masqueHttpVersion,
                    ) { if (own === job) progress.value = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logs.w(e)
                    WarpClient.Draft(null, null, e.readableMessage, "")
                }
                if (draft.details.isNotEmpty()) Logs.w("[WARP] ${draft.details}")
                progress.value = null
                val outbound = draft.outbound
                if (outbound != null && draft.ready && draft.check?.unsupported != true) save(request, outbound)
                else outcome.value = request to draft
            }
            job?.start()
        }

        internal fun cancel() {
            job?.cancel()
            job = null
            progress.value = null
        }

        internal fun save(request: NewWarp, outbound: Outbound) {
            outcome.value = null
            identities.remove(if (outbound.type == "masque") WarpClient.TUNNEL_MASQUE else WarpClient.TUNNEL_WIREGUARD)
            viewModelScope.launch {
                withContext(NonCancellable + Dispatchers.IO) {
                    val server = if (request.chain) ProfileManager.getProfile(request.serverId) else null
                    val saved = WarpProfiles.save(outbound, server, request.groupId)
                    // The first one is ready for the switch right away; the switch itself stays the user's.
                    if (!WarpClient.isGenerated()) WarpProfiles.choose(saved.id)
                }
                saved.value = Unit
            }
        }

        private fun checkText(check: WarpClient.Check): String = when {
            check.unsupported -> ru("заранее не проверить")
            !check.connected -> ru("не подключается")
            else -> ru("${check.latency} мс") + if (check.node.isEmpty()) "" else ", " + check.node
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        warpBackCallback = object : androidx.activity.OnBackPressedCallback(selectedWarpIds.isNotEmpty()) {
            override fun handleOnBackPressed() { clearWarpSelection() }
        }.also { requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, it) }
        attachWarpSwipe()
        listView?.setOnTouchListener { v, event ->
            if (event.action == android.view.MotionEvent.ACTION_UP && selectedWarpIds.isNotEmpty()) {
                val child = (v as? androidx.recyclerview.widget.RecyclerView)?.findChildViewUnder(event.x, event.y)
                if (child == null) clearWarpSelection()
            }
            false
        }
        var lastTestRelevant = false
        viewLifecycleOwner.lifecycleScope.launch {
            app.rawline.mobile.ui.test.TestSessionClient.state.collect { state ->
                if (!isAdded) return@collect
                val warpIds = rows.asSequence().map { it.id }.filter { it > 0L }.toSet()
                val relevant = warpIds.isNotEmpty() && (
                    state.rows.keys.any { it in warpIds } ||
                        state.speed?.profileId in warpIds ||
                        (state.running && warpIds.any { it in app.rawline.mobile.ui.test.TestSessionClient.queuedProfiles.value })
                    )
                if (relevant || lastTestRelevant) {
                    lastTestRelevant = relevant
                    listView?.adapter?.notifyDataSetChanged()
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            app.rawline.mobile.ui.test.TestSessionClient.queuedProfiles.collect { queued ->
                if (!isAdded) return@collect
                val hasWarp = rows.any { it.id > 0L && it.id in queued }
                if (hasWarp || lastTestRelevant) {
                    lastTestRelevant = hasWarp || app.rawline.mobile.ui.test.TestSessionClient.state.value.running
                    listView?.adapter?.notifyDataSetChanged()
                }
            }
        }
        loaded = false
        FirstFrame.hold(view) { loaded }
        reload()
        model.resultsChanged.observe(viewLifecycleOwner) { showRows() }
        model.saved.observe(viewLifecycleOwner) { reload() }
        model.progress.observe(viewLifecycleOwner) { showProgress(it) }
        model.outcome.observe(viewLifecycleOwner) { if (it != null) showOutcome(it.first, it.second) }
    }

    override fun onDestroyView() {
        model.form = readForm?.invoke()
        readForm = null
        for (dialog in listOf(progressDialog, outcomeDialog, formDialog)) dialog?.dismiss()
        progressDialog = null
        outcomeDialog = null
        formDialog = null
        progress = null
        super.onDestroyView()
    }

    override fun bind() {
        pref<PreferenceCategory>(KEY_ALL).title = ru("Весь трафик через WARP")
        pref<PreferenceCategory>(KEY_PROFILES).apply {
            title = ru("Мои WARP")
            summary = ru("Это обычные профили: к WARP можно подключиться и отдельно, поставить его в цепочку после сервера или выбрать в правиле маршрутизации.")
        }
        pref<PreferenceCategory>(KEY_EXTRA).apply {
            title = ru("Дополнительно")
            summary = ru("Нужно, только если Cloudflare не отвечает при добавлении WARP.")
        }
        pref<Preference>(KEY_ABOUT).summary = ru("Сайты увидят адрес Cloudflare вместо адреса вашего сервера. Отдельные сайты можно пустить мимо: в правилах маршрутизации выберите «В обход WARP».")

        val enable = pref<SwitchPreference>(SettingsRegistry.ENABLE_WARP.key)
        enable.title = ru("Пускать весь трафик через WARP")
        enable.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            // load() has read it off the main thread; until then the tap waits for the list.
            if (enabled && !loaded) return@setOnPreferenceChangeListener false
            if (enabled && chosen == 0L) {
                if (rows.isEmpty()) askNewWarp() else askChosen()
                return@setOnPreferenceChangeListener false
            }
            DataStore.enableWarp = enabled
            if (DataStore.serviceState.started) SagerNet.reloadService()
            showPath()
            true
        }
        pref<Preference>(KEY_CHOSEN).apply {
            title = ru("Какой WARP использовать")
            setOnPreferenceClickListener {
                if (rows.isEmpty()) askNewWarp() else askChosen()
                true
            }
        }
        pref<Preference>(KEY_PROFILE_CREATE).apply {
            title = ru("Добавить WARP")
            summary = ru("Rawline зарегистрирует его в Cloudflare, проверит подключение и только после этого добавит.")
            setOnPreferenceClickListener {
                askNewWarp()
                true
            }
        }
        pref<Preference>(KEY_FIND_ENDPOINT).apply {
            title = ru("Найти рабочий адрес WARP")
            summary = ru("Подберёт рабочую конечную точку Cloudflare для вашей сети.")
            setOnPreferenceClickListener {
                openEndpointFinder()
                true
            }
        }
        showRows()

        // editWarpApiHosts (dialog_manage_routes.cpp:51-81): shows the default host while empty, saves normalised.
        val hosts = pref<StringListPreference>(SettingsRegistry.WARP_API_HOSTS.key)
        hosts.dialogMessage = getString(R.string.warp_api_hosts_message, WarpClient.DEFAULT_API_HOST)
        hosts.summaryProvider = Preference.SummaryProvider<StringListPreference> {
            if (it.text.isNullOrBlank()) {
                getString(R.string.setting_default_value, WarpClient.DEFAULT_API_HOST)
            } else {
                LinesSummaryProvider(maxLines = 3).provideSummary(it)
            }
        }
        hosts.setOnBindEditTextListener { editText ->
            if (editText.text.isNullOrBlank()) editText.setText(WarpClient.DEFAULT_API_HOST)
            editText.setHorizontallyScrolling(true)
            editText.setSelection(editText.text.length)
        }
        hosts.setOnPreferenceChangeListener { _, newValue ->
            hosts.text = WarpClient.normalizeApiHosts(newValue as String?).joinToString("\n")
            false
        }

        val fragment = pref<SwitchPreference>(SettingsRegistry.WARP_API_TLS_FRAGMENT.key)
        val fallbackDelay = pref<EditTextPreference>(SettingsRegistry.WARP_API_TLS_FRAGMENT_FALLBACK_DELAY.key)
        fallbackDelay.isEnabled = fragment.isChecked
        fragment.setOnPreferenceChangeListener { _, newValue ->
            fallbackDelay.isEnabled = newValue as Boolean
            validation.refresh()
            true
        }
        gateText(
            fallbackDelay.key, Validation.Rules.duration(), reload = false,
            invalid = R.string.invalid_duration, valid = SettingValidators::isDurationOrEmpty,
        )
        fallbackDelay.summaryProvider = DefaultSummaryProvider("500ms")
    }

    override fun onResume() {
        super.onResume()
        // An editor opened from the list may have renamed or deleted a profile, and the switch lives on the home screen too.
        reload()
    }

    // ------------------------------------------------------------------------------------------------ the list

    private fun reload() {
        lifecycleScope.launch {
            load()
            val form = model.form ?: return@launch
            model.form = null
            askNewWarp(form)
        }
    }

    private suspend fun load() {
        val (list, used, server) = withContext(Dispatchers.IO) {
            val saved = WarpProfiles.all().map { it.id to it.outbound }
            val builtin = listOf(WarpProfiles.BUILTIN_WIREGUARD, WarpProfiles.BUILTIN_MASQUE).mapNotNull { id ->
                WarpProfiles.byId(id)?.let { id to it.apply { name = ru("Общий WARP") } }
            }
            val list = (saved + builtin).map { (id, outbound) ->
                val masque = outbound as? Masque
                val modeLabel = when {
                    masque != null && masque.handshake_region.isNotEmpty() && masque.detour_handshake_only ->
                        ru("MASQUE · ${masque.handshake_region} (регион через Psiphon, трафик напрямую)")
                    masque != null && masque.handshake_region.isNotEmpty() ->
                        ru("MASQUE · ${masque.handshake_region} (весь трафик через Psiphon)")
                    masque?.detour_handshake_only == true ->
                        ru("MASQUE (регион через сервер, трафик напрямую)")
                    else -> WarpProfiles.modeName(outbound)
                }
                Row(id, outbound.displayName(), modeLabel, outbound.displayAddress(),
                    masque?.detour_handshake_only == true, masque?.handshake_region.orEmpty())
            }
            Triple(list, WarpProfiles.chosenId(), ProfileManager.getProfile(DataStore.selectedProxy))
        }
        if (!isAdded) return
        rows = list
        selectedWarpIds.retainAll(list.filter { it.id > 0L }.map { it.id }.toSet())
        warpBackCallback?.isEnabled = selectedWarpIds.isNotEmpty()
        chosen = used
        val first = !loaded
        loaded = true
        serverName = server?.displayName().orEmpty()
        serverId = server?.takeIf { usableServer(it) && !WarpProfiles.isWarp(it.outbound) }?.id ?: 0L
        pref<SwitchPreference>(SettingsRegistry.ENABLE_WARP.key).isChecked = DataStore.enableWarp
        showRows()
        showPath()
        if (first) showRowsNow()
    }

    private fun usableServer(server: ProxyEntity) =
        server.type != "chain" && server.type != "autoselector" && !server.outbound.isExtraCore() && !server.outbound.isXrayFullConfig()

    private fun showRows() {
        val category = pref<PreferenceCategory>(KEY_PROFILES)
        for (index in category.preferenceCount - 1 downTo 0) {
            val row = category.getPreference(index)
            if (row.key != KEY_PROFILE_CREATE && row.key != KEY_FIND_ENDPOINT) category.removePreference(row)
        }
        val savedIds = rows.filter { it.id > 0L }.map { it.id }
        if (savedIds.isNotEmpty()) {
            category.addPreference(WarpVirtualGroupPreference(requireContext(), savedIds).apply {
                key = "warpVirtualGroup"
                isPersistent = false
                title = ru("WARP (${savedIds.size})")
                summary = ru("Все профили WARP")
                icon = null
            })
        }
        for (row in rows) category.addPreference(WarpRowPreference(requireContext(), row).apply {
            key = "warpProfile" + row.id
            isPersistent = false
            title = row.name
            summary = listOfNotNull(row.mode + " · " + row.address, model.results[row.id]).joinToString("\n")
            setIcon(R.drawable.ic_warp_cloud)
            setOnPreferenceClickListener {
                edit(row)
                true
            }
        })
        pref<Preference>(KEY_CHOSEN).summary = rows.firstOrNull { it.id == chosen }?.let { it.name + " · " + it.mode }
            ?: ru(if (rows.isEmpty()) "Сначала добавьте WARP" else "Не выбран")
    }

    private fun runGroupTest(kind: Int, ids: List<Long>) {
        if (ids.isEmpty()) return
        val started = app.rawline.mobile.ui.test.TestSessionClient.startProfiles(kind, ids, 0L)
        val msg = if (started) ru("Тест запущен (${ids.size})") else getString(R.string.profiles_test_busy)
        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun graySelectedShape(): android.graphics.drawable.Drawable =
        android.graphics.drawable.GradientDrawable().apply {
            val d = resources.displayMetrics.density
            cornerRadius = MobilePalette.rowDp * d
            setColor(android.graphics.Color.argb(if (MobilePalette.light) 68 else 88, 142, 142, 150))
            setStroke((1.5f * d).toInt().coerceAtLeast(1), android.graphics.Color.argb(190, 142, 142, 150))
        }

    private fun clearWarpSelection() {
        selectedWarpIds.clear()
        warpBackCallback?.isEnabled = false
        listView?.adapter?.notifyDataSetChanged()
    }

    private fun toggleWarpSelection(id: Long) {
        if (id <= 0L) return
        if (!selectedWarpIds.add(id)) selectedWarpIds.remove(id)
        warpBackCallback?.isEnabled = selectedWarpIds.isNotEmpty()
        listView?.adapter?.notifyDataSetChanged()
    }

    private fun selectAllWarps() {
        val ids = rows.filter { it.id > 0L }.map { it.id }
        if (ids.isEmpty()) return
        selectedWarpIds.clear()
        selectedWarpIds.addAll(ids)
        warpBackCallback?.isEnabled = true
        listView?.adapter?.notifyDataSetChanged()
    }

    private fun showCompactPopup(anchor: View, header: String, items: List<Triple<String, Int, () -> Unit>?>, dangerIndex: Int = -1) {
        val context = requireContext()
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val menuRows = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val scroller = ScrollView(MobilePalette.scrollContext(context)).apply {
            isVerticalScrollBarEnabled = false
            addView(menuRows, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        val window = android.widget.PopupWindow(
            scroller,
            minOf(resources.displayMetrics.widthPixels - dp(28), dp(264)),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            setBackgroundDrawable(MobilePalette.frostedShape(context))
            isOutsideTouchable = true
            isFocusable = true
            animationStyle = R.style.PopupMenuAnimation
            elevation = dp(8).toFloat()
        }
        menuRows.addView(TextView(context).apply {
            text = header
            textSize = 12.5f
            setTextColor(MobilePalette.muted)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(12), dp(4), dp(12), dp(3))
        })
        fun divider() {
            menuRows.addView(View(context).apply { setBackgroundColor(MobilePalette.outline) },
                LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply { setMargins(dp(10), dp(2), dp(10), dp(2)) })
        }
        divider()
        items.forEachIndexed { idx, entry ->
            if (entry == null) { divider(); return@forEachIndexed }
            val (label, icon, action) = entry
            val danger = idx == dangerIndex
            val tint = if (danger) android.graphics.Color.rgb(220, 66, 61) else MobilePalette.accent(context)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(33)
                setPadding(dp(12), dp(3), dp(12), dp(3))
                isClickable = true
                isFocusable = true
                MobileFeedback.apply(this)
                setOnClickListener { window.dismiss(); action() }
            }
            row.addView(android.widget.ImageView(context).apply {
                setImageResource(icon)
                imageTintList = android.content.res.ColorStateList.valueOf(tint)
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) })
            row.addView(TextView(context).apply {
                text = label
                textSize = 13.5f
                setTextColor(if (danger) tint else MobilePalette.text)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            menuRows.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.78f).toInt()
        menuRows.measure(
            View.MeasureSpec.makeMeasureSpec(window.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val popupH = minOf(menuRows.measuredHeight, maxH)
        window.height = popupH
        val loc = IntArray(2).also { anchor.getLocationInWindow(it) }
        val showAbove = loc[1] + anchor.height + popupH > resources.displayMetrics.heightPixels - dp(24)
        val yOff = if (showAbove) -(anchor.height + popupH + dp(4)) else dp(4)
        window.showAsDropDown(anchor, dp(12), yOff, Gravity.END)
    }

    private fun confirmWarpSpeed(ids: List<Long>) {
        if (ids.isEmpty()) return
        if (ids.size <= 1) {
            runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_SPEED, ids)
            return
        }
        MobileAlertDialogBuilder(requireContext())
            .setTitle(R.string.speed_test_confirm_title)
            .setMessage(R.string.speed_test_confirm_message)
            .setPositiveButton(R.string.profiles_test_start) { _, _ ->
                runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_SPEED, ids)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private inner class WarpVirtualGroupPreference(context: Context, val ids: List<Long>) : Preference(context) {
        override fun onBindViewHolder(holder: androidx.preference.PreferenceViewHolder) {
            super.onBindViewHolder(holder)
            holder.itemView.tag = null
            holder.itemView.foreground = null
            val widgetFrame = holder.findViewById(android.R.id.widget_frame) as? android.view.ViewGroup ?: return
            widgetFrame.visibility = View.VISIBLE
            widgetFrame.removeAllViews()
            val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
            val bar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fun subActionBtn(res: Int, desc: String, onClick: (View) -> Unit) =
                android.widget.ImageButton(context).apply {
                    setImageResource(res)
                    contentDescription = desc
                    background = MobilePalette.subscriptionActionShape(context)
                    imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.text)
                    setPadding(dp(9), dp(13), dp(9), dp(13))
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(48))
                    setOnClickListener { onClick(this) }
                }
            bar.addView(subActionBtn(R.drawable.ic_mobile_test, ru("Пинг тест всех WARP")) {
                runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_URL, ids)
            })
            bar.addView(subActionBtn(R.drawable.ic_mobile_more, ru("Действия с группой WARP")) { btn ->
                val groupActions = mutableListOf<Triple<String, Int, () -> Unit>?>()
                if (app.rawline.mobile.ui.test.TestSessionClient.state.value.running) {
                    groupActions += Triple(ru("Остановить тестирование"), R.drawable.ic_notification_stop) {
                        app.rawline.mobile.ui.test.TestSessionClient.stop()
                    }
                    groupActions += null
                }
                groupActions += Triple(ru("Выбрать все"), R.drawable.ic_baseline_check_circle_24) { selectAllWarps() }
                groupActions += null
                groupActions += Triple(ru("Тест задержки"), R.drawable.ic_mobile_test) {
                    runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_URL, ids)
                }
                groupActions += Triple(ru("Тест скорости"), R.drawable.ic_baseline_speed_24) {
                    confirmWarpSpeed(ids)
                }
                groupActions += Triple(ru("Определить выходной IP выбранных"), R.drawable.ic_mobile_globe) {
                    runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_IP, ids)
                }
                groupActions += Triple(getString(R.string.service_check), R.drawable.ic_baseline_check_circle_24) {
                    app.rawline.mobile.ui.profiles.ProfileTests.confirmService(requireContext(), ids.size) {
                        runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_SERVICE, ids)
                    }
                }
                groupActions += Triple(getString(R.string.compound_test), R.drawable.ic_baseline_layers_24) {
                    app.rawline.mobile.ui.test.CompoundTestDialog.start(requireContext(), ids, 0L) {
                        android.widget.Toast.makeText(context, R.string.profiles_test_busy, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                groupActions += Triple(ru("Найти рабочий адрес"), R.drawable.ic_baseline_manage_search_24) {
                    openEndpointFinder()
                }
                showCompactPopup(
                    btn,
                    ru("WARP (${ids.size})"),
                    groupActions,
                    dangerIndex = if (app.rawline.mobile.ui.test.TestSessionClient.state.value.running) 0 else -1,
                )
            })
            widgetFrame.addView(bar)
        }
    }

    private inner class WarpRowPreference(context: Context, val row: Row) : Preference(context) {
        override fun onBindViewHolder(holder: androidx.preference.PreferenceViewHolder) {
            super.onBindViewHolder(holder)
            holder.itemView.tag = row
            holder.itemView.foreground = if (row.id > 0L && row.id in selectedWarpIds) graySelectedShape() else null
            setOnPreferenceClickListener {
                if (selectedWarpIds.isNotEmpty() && row.id > 0L) {
                    toggleWarpSelection(row.id)
                } else {
                    edit(row)
                }
                true
            }
            holder.itemView.setOnLongClickListener {
                val targetIds = if (row.id > 0L && row.id in selectedWarpIds && selectedWarpIds.size > 1) selectedWarpIds.toList() else listOf(row.id)
                val savedIds = targetIds.filter { it > 0L }
                val multi = savedIds.size > 1
                val actions = mutableListOf<Triple<String, Int, () -> Unit>?>()
                var dangerIdx = -1
                if (savedIds.isNotEmpty()) {
                    val pins = app.rawline.mobile.ui.PinnedServers.ids()
                    val allPinned = savedIds.all { it in pins }
                    actions += Triple(getString(if (allPinned) R.string.qmobile_unpin else R.string.qmobile_pin),
                        if (allPinned) R.drawable.ic_mobile_pin_off else R.drawable.ic_mobile_pin) {
                        savedIds.forEach { id -> if (allPinned || id !in app.rawline.mobile.ui.PinnedServers.ids()) app.rawline.mobile.ui.PinnedServers.toggle(id) }
                    }
                    actions += null
                }
                if (!multi && row.id > 0L) {
                    val runningThis = DataStore.serviceState.canStop && DataStore.currentProfile == row.id
                    actions += Triple(ru(if (runningThis) "Остановить" else "Запустить"),
                        if (runningThis) R.drawable.ic_notification_stop else R.drawable.ic_mobile_play) {
                        if (runningThis) {
                            SagerNet.stopService()
                        } else {
                            DataStore.selectedProxy = row.id
                            if (DataStore.serviceState.canStop) {
                                requireContext().sendBroadcast(Intent(app.rawline.mobile.Action.SWITCH_PROFILE).setPackage(requireContext().packageName).putExtra(app.rawline.mobile.Action.EXTRA_PROFILE_ID, row.id))
                            } else {
                                SagerNet.startService()
                            }
                        }
                    }
                }
                if (!multi) {
                    actions += Triple(ru("Поделиться"), R.drawable.ic_mobile_share) { copyRow(row) }
                    actions += Triple(ru("Изменить"), R.drawable.ic_mobile_settings) { edit(row) }
                }
                dangerIdx = actions.size
                actions += Triple(ru("Удалить"), R.drawable.ic_mobile_delete) {
                    if (multi) {
                        clearWarpSelection()
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) { ProfileManager.batchDeleteProfiles(savedIds, stopRunning = true) }
                            if (isAdded) reload()
                        }
                    } else remove(row)
                }
                if (savedIds.isNotEmpty()) {
                    actions += null
                    actions += Triple(ru("Выбрать все"), R.drawable.ic_baseline_check_circle_24) { selectAllWarps() }
                    if (selectedWarpIds.isNotEmpty()) {
                        actions += Triple(ru("Снять выделение"), R.drawable.ic_mobile_clear_test) { clearWarpSelection() }
                    }
                    actions += Triple(ru("Дублировать"), R.drawable.ic_mobile_copy_outline) {
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                savedIds.mapNotNull { ProfileManager.getProfile(it) }.forEach { ent ->
                                    ProfileManager.createProfile(ent.groupId, ent.outbound)
                                }
                            }
                            if (isAdded) { clearWarpSelection(); reload() }
                        }
                    }
                    actions += Triple(ru("Переместить в группу"), R.drawable.ic_baseline_rule_folder_24) {
                        lifecycleScope.launch {
                            val groups = withContext(Dispatchers.IO) { app.rawline.mobile.database.GroupRepo.all() }
                            if (!isAdded || groups.isEmpty()) return@launch
                            MobileAlertDialogBuilder(requireContext())
                                .setTitle(ru(if (multi) "Переместить (${savedIds.size})" else "Переместить в группу"))
                                .setItems(groups.map { it.displayName() }.toTypedArray()) { _, which ->
                                    val target = groups[which]
                                    clearWarpSelection()
                                    lifecycleScope.launch {
                                        withContext(Dispatchers.IO) { ProfileManager.moveToGroup(savedIds, target.id, null) }
                                        if (isAdded) android.widget.Toast.makeText(requireContext(), ru("Перемещено в «${target.displayName()}»"), android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        }
                    }
                }
                actions += null
                if (app.rawline.mobile.ui.test.TestSessionClient.state.value.running) {
                    actions += Triple(ru("Остановить тестирование"), R.drawable.ic_notification_stop) {
                        app.rawline.mobile.ui.test.TestSessionClient.stop()
                    }
                    actions += null
                }
                actions += Triple(ru("Тест задержки"), R.drawable.ic_mobile_test) {
                    if (savedIds.isNotEmpty()) runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_URL, savedIds)
                    else model.check(row.id, serverId, serverName)
                }
                if (savedIds.isNotEmpty()) {
                    actions += Triple(ru("Тест скорости"), R.drawable.ic_baseline_speed_24) { confirmWarpSpeed(savedIds) }
                    actions += Triple(ru(if (multi) "Определить выходной IP выбранных" else "Определить выходной IP"), R.drawable.ic_mobile_globe) {
                        runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_IP, savedIds)
                    }
                    actions += Triple(getString(R.string.service_check), R.drawable.ic_baseline_check_circle_24) {
                        app.rawline.mobile.ui.profiles.ProfileTests.confirmService(requireContext(), savedIds.size) {
                            runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_SERVICE, savedIds)
                        }
                    }
                    actions += Triple(getString(R.string.compound_test), R.drawable.ic_baseline_layers_24) {
                        app.rawline.mobile.ui.test.CompoundTestDialog.start(requireContext(), savedIds, 0L) {
                            android.widget.Toast.makeText(context, R.string.profiles_test_busy, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                if (!multi) {
                    actions += Triple(ru("Найти рабочий адрес"), R.drawable.ic_baseline_manage_search_24) { find(row) }
                }
                if (savedIds.isNotEmpty()) {
                    val domainRows = rows.filter { it.id in savedIds }.filter {
                        val h = it.address.substringBeforeLast(':').removeSurrounding("[", "]").trim()
                        h.isNotEmpty() && !app.rawline.mobile.outbound.link.Hosts.isIpAddress(h)
                    }.map { it.id }
                    if (domainRows.isNotEmpty()) {
                        actions += Triple(ru(if (multi) "Преобразовать выбранные домены в IP" else "Преобразовать домен в IP"), R.drawable.ic_baseline_domain_24) {
                            lifecycleScope.launch {
                                val report = withContext(Dispatchers.IO) {
                                    domainRows.mapNotNull { id ->
                                        val ent = ProfileManager.getProfile(id) ?: return@mapNotNull null
                                        app.rawline.mobile.group.SubscriptionClient.resolveProfiles(ent.groupId, listOf(id))
                                    }.filter { it.isNotBlank() }.joinToString("\n")
                                }
                                if (isAdded && report.isNotBlank()) {
                                    android.widget.Toast.makeText(requireContext(), report, android.widget.Toast.LENGTH_SHORT).show()
                                    load()
                                }
                            }
                        }
                    }
                    actions += Triple(getString(R.string.connection_test_clear_results), R.drawable.ic_mobile_clear_test) {
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) { ProfileManager.clearTestResults(savedIds) }
                            savedIds.forEach { model.results.remove(it) }
                            if (isAdded) showRows()
                        }
                    }
                    actions += Triple(getString(R.string.clear_traffic_statistics), R.drawable.ic_mobile_clear_stats) {
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                val arr = savedIds.toLongArray()
                                runCatching { (activity as? app.rawline.mobile.ui.MainActivity)?.connection?.service?.resetTraffic(arr) }
                                ProfileManager.resetTraffic(arr)
                            }
                            if (isAdded) android.widget.Toast.makeText(requireContext(), ru("Трафик сброшен"), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                showCompactPopup(holder.itemView, if (multi) ru("Выбрано: ${savedIds.size}") else row.name, actions, dangerIndex = dangerIdx)
                true
            }
            val widgetFrame = holder.findViewById(android.R.id.widget_frame) as? android.view.ViewGroup ?: return
            widgetFrame.visibility = View.VISIBLE
            widgetFrame.removeAllViews()
            val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
            val bar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val testState = app.rawline.mobile.ui.test.TestSessionClient.state.value
            val tRow = if (row.id > 0L) testState.rows[row.id] else null
            val tBusy = row.id > 0L && (row.id in app.rawline.mobile.ui.test.TestSessionClient.queuedProfiles.value ||
                (testState.running && tRow != null && tRow.phase != app.rawline.mobile.ui.test.RowPhase.DONE))
            val localBusy = model.results[row.id] == ru("Проверяю…")
            val accent = MobilePalette.accent(context)
            when {
                tBusy && testState.kind == app.rawline.mobile.bg.test.TestSpec.KIND_SPEED -> {
                    bar.addView(android.widget.ImageView(context).apply {
                        setImageResource(R.drawable.ic_test_speed_24)
                        imageTintList = android.content.res.ColorStateList.valueOf(accent)
                    }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(4) })
                    val live = if (testState.speed?.profileId == row.id) testState.speed else null
                    val liveText = live?.let { s ->
                        buildList {
                            if (s.dlBps > 0) add("↓${app.rawline.mobile.ui.test.TestFormat.rate(s.dlBps)}")
                            if (s.ulBps > 0) add("↑${app.rawline.mobile.ui.test.TestFormat.rate(s.ulBps)}")
                        }.joinToString(" ")
                    }.orEmpty()
                    if (liveText.isNotEmpty()) {
                        bar.addView(TextView(context).apply {
                            text = liveText
                            textSize = 11.5f
                            setTextColor(accent)
                            maxLines = 1
                        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
                    } else {
                        bar.addView(android.widget.ProgressBar(context).apply {
                            indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
                        }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(4) })
                    }
                }
                tBusy || localBusy -> {
                    bar.addView(android.widget.ProgressBar(context).apply {
                        indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
                    }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
                }
                tRow?.ok == true && testState.kind == app.rawline.mobile.bg.test.TestSpec.KIND_SPEED -> {
                    val spd = listOfNotNull(
                        tRow.dlSpeed.takeIf { it.isNotEmpty() }?.let { "↓$it" },
                        tRow.ulSpeed.takeIf { it.isNotEmpty() }?.let { "↑$it" },
                    ).joinToString(" ")
                    if (spd.isNotEmpty()) bar.addView(TextView(context).apply {
                        text = spd
                        textSize = 12f
                        setTextColor(ProxyEntity.latencyColor(50))
                        maxLines = 1
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
                }
                tRow?.ok == true && testState.kind == app.rawline.mobile.bg.test.TestSpec.KIND_IP -> {
                    val ip = listOf(app.rawline.mobile.ui.test.TestFormat.flag(tRow.country), tRow.ip)
                        .filter { it.isNotEmpty() }.joinToString(" ")
                    if (ip.isNotEmpty()) bar.addView(TextView(context).apply {
                        text = ip
                        textSize = 12f
                        setTextColor(ProxyEntity.latencyColor(50))
                        maxLines = 1
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
                }
                tRow?.ok == true && tRow.latency > 0 -> {
                    bar.addView(TextView(context).apply {
                        text = "${tRow.latency} ms"
                        textSize = 12f
                        setTextColor(ProxyEntity.latencyColor(tRow.latency))
                        maxLines = 1
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
                }
                tRow?.failed == true -> {
                    bar.addView(TextView(context).apply {
                        text = getString(R.string.qmobile_unavailable)
                        textSize = 12f
                        setTextColor(MobilePalette.muted)
                        maxLines = 1
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
                }
            }
            bar.addView(android.widget.ImageView(context).apply {
                setImageResource(R.drawable.ic_mobile_chevron)
                imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.muted)
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            widgetFrame.addView(bar)
        }
    }

    private fun copyRow(row: Row) {
        lifecycleScope.launch {
            val link = withContext(Dispatchers.IO) {
                WarpProfiles.byId(row.id)?.let { outbound ->
                    runCatching { outbound.exportToLink() }.getOrNull()
                }
            }
            if (!isAdded) return@launch
            if (!link.isNullOrEmpty()) {
                val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText(row.name, link))
                android.widget.Toast.makeText(requireContext(), ru("Ссылка скопирована"), android.widget.Toast.LENGTH_SHORT).show()
            } else {
                android.widget.Toast.makeText(requireContext(), ru("Не удалось скопировать"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun attachWarpSwipe() {
        val rv = listView ?: return
        val density = resources.displayMetrics.density
        val iconSize = (22 * density).toInt()
        val margin = (20 * density).toInt()
        val pingBg = MobilePalette.actionShape(requireContext(), android.graphics.Color.rgb(36, 171, 85))
        val deleteBg = MobilePalette.actionShape(requireContext(), android.graphics.Color.rgb(220, 66, 61))
        val pingIcon = androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.ic_mobile_test)?.mutate()?.apply {
            setTint(android.graphics.Color.WHITE)
        }
        val deleteIcon = androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.ic_mobile_delete)?.mutate()?.apply {
            setTint(android.graphics.Color.WHITE)
        }
        androidx.recyclerview.widget.ItemTouchHelper(object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
            0, androidx.recyclerview.widget.ItemTouchHelper.LEFT or androidx.recyclerview.widget.ItemTouchHelper.RIGHT,
        ) {
            override fun getSwipeDirs(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
            ): Int {
                val t = viewHolder.itemView.tag as? Row ?: return 0
                val shownTitle = viewHolder.itemView.findViewById<TextView>(android.R.id.title)?.text?.toString()
                return if (shownTitle == t.name && rows.any { it.id == t.id }) {
                    androidx.recyclerview.widget.ItemTouchHelper.LEFT or androidx.recyclerview.widget.ItemTouchHelper.RIGHT
                } else 0
            }

            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                target: androidx.recyclerview.widget.RecyclerView.ViewHolder,
            ) = false

            override fun onChildDraw(
                c: android.graphics.Canvas,
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean,
            ) {
                val item = viewHolder.itemView
                if (actionState == androidx.recyclerview.widget.ItemTouchHelper.ACTION_STATE_SWIPE && dX != 0f) {
                    val top = item.top
                    val bottom = item.bottom
                    val iconTop = top + (item.height - iconSize) / 2
                    val iconBottom = iconTop + iconSize
                    if (dX > 0f) {
                        val right = minOf(item.left + dX.toInt(), item.right)
                        pingBg.setBounds(item.left, top, right, bottom)
                        pingBg.draw(c)
                        if (pingIcon != null && dX > margin + iconSize) {
                            pingIcon.setBounds(item.left + margin, iconTop, item.left + margin + iconSize, iconBottom)
                            pingIcon.draw(c)
                        }
                    } else {
                        val left = maxOf(item.right + dX.toInt(), item.left)
                        deleteBg.setBounds(left, top, item.right, bottom)
                        deleteBg.draw(c)
                        if (deleteIcon != null && -dX > margin + iconSize) {
                            deleteIcon.setBounds(item.right - margin - iconSize, iconTop, item.right - margin, iconBottom)
                            deleteIcon.draw(c)
                        }
                    }
                }
                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            }

            override fun onSwiped(viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder, direction: Int) {
                val target = viewHolder.itemView.tag as? Row ?: return
                val pos = viewHolder.bindingAdapterPosition
                if (pos >= 0) rv.adapter?.notifyItemChanged(pos)
                if (direction == androidx.recyclerview.widget.ItemTouchHelper.RIGHT) {
                    if (target.id > 0L) runGroupTest(app.rawline.mobile.bg.test.TestSpec.KIND_URL, listOf(target.id))
                    else model.check(target.id, serverId, serverName)
                } else {
                    remove(target)
                }
            }
        }).attachToRecyclerView(rv)
    }

    private fun showPath() {
        val server = if (serverName.isEmpty()) ru("сервер") else "«$serverName»"
        val used = rows.firstOrNull { it.id == chosen }
        val name = used?.name
        pref<SwitchPreference>(SettingsRegistry.ENABLE_WARP.key).summary = ru(
            when {
                !DataStore.enableWarp -> "Сейчас: вы → $server → сайт. WARP не участвует."
                name == null -> "Включено, но WARP не выбран: подключение не запустится. Выберите WARP ниже или добавьте новый."
                used.handshakeOnly && used.region.isNotEmpty() ->
                    "Сейчас: вы → WARP «$name» → сайт. Регион даёт Psiphon (${used.region}), трафик через него не идёт."
                used.handshakeOnly -> "Сейчас: вы → WARP «$name» → сайт. Регион даёт $server, трафик через него не идёт."
                else -> "Сейчас: вы → $server → WARP «$name» → сайт"
            }
        )
    }

    private fun askChosen() {
        MobileAlertDialogBuilder(requireContext()).setTitle(ru("Какой WARP использовать"))
            .setSingleChoiceItems(rows.map { it.name + " · " + it.mode }.toTypedArray(), rows.indexOfFirst { it.id == chosen }) { dialog, index ->
                dialog.dismiss()
                val id = rows[index].id
                if (id == chosen) return@setSingleChoiceItems
                WarpProfiles.choose(id)
                chosen = id
                showRows()
                showPath()
                if (DataStore.enableWarp && DataStore.serviceState.started) SagerNet.reloadService()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun edit(row: Row) {
        lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) { ProfileManager.getProfile(WarpProfiles.materialize(row.id)) }
            model.results.remove(row.id)
            if (!isAdded) return@launch
            if (profile == null) load() else startActivity(profile.profileSettingsIntent(requireContext(), false))
        }
    }

    private fun remove(row: Row) {
        val carriesAll = row.id == chosen && DataStore.enableWarp
        MobileAlertDialogBuilder(requireContext()).setTitle(row.name)
            .setMessage(
                ru(
                    if (carriesAll) "Через этот WARP сейчас идёт весь трафик. Удалить его и выключить WARP?"
                    else "Удалить этот WARP? Цепочки и правила, где он используется, перестанут работать."
                )
            )
            .setPositiveButton(ru("Удалить")) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { WarpProfiles.delete(row.id) }
                    model.results.remove(row.id)
                    if (carriesAll && DataStore.serviceState.started) SagerNet.reloadService()
                    if (isAdded) load()
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    // ------------------------------------------------------------------------------------------------ address search

    private val warpFinder = registerForActivityResult(WarpFinderActivity.Contract()) { choice ->
        if (choice == null) return@registerForActivityResult
        if (choice.profileId <= 0) return@registerForActivityResult applyToDraft(choice)
        lifecycleScope.launch {
            val error = ScanClient.applyWarpEndpoint(choice.profileId, choice.entry, choice.junk, choice.http2)
            if (!isAdded) return@launch
            if (error.isEmpty()) {
                model.results.remove(choice.profileId)
                load()
                if (ProfileManager.runningUses(choice.profileId) || (DataStore.enableWarp && choice.profileId == chosen)) needReload()
            } else MobileAlertDialogBuilder(requireContext()).setTitle(R.string.scan_finder_title).setMessage(error)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun find(row: Row) {
        lifecycleScope.launch {
            val id = withContext(Dispatchers.IO) { WarpProfiles.materialize(row.id) }
            if (isAdded && id > 0) warpFinder.launch(WarpFinderActivity.Request(id))
        }
    }

    // ------------------------------------------------------------------------------------------------ a new WARP

    internal class NewWarp(
        val name: String, val mode: String, val groupId: Long, val serverId: Long, val serverName: String, val chain: Boolean,
        val handshakeOnly: Boolean, val handshakeRegion: String = "",
        val masqueSni: String = "", val masquePort: Int = 0, val masqueHttpVersion: Int = 0,
    ) {
        var draft: Outbound? = null
    }

    private var onServerPicked: ((Long) -> Unit)? = null

    private val pickServer = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == android.app.Activity.RESULT_OK && id > 0) onServerPicked?.invoke(id) ?: run { model.pickedServer = id }
    }

    private fun askNewWarp(form: NewWarp? = null) {
        lifecycleScope.launch {
            if (form == null) load()
            val targets = withContext(Dispatchers.IO) { WarpProfiles.targets().map { it.id to it.displayName() } }
            if (isAdded) showNewWarpDialog(targets, form)
        }
    }

    private fun showNewWarpDialog(existing: List<Pair<Long, String>>, form: NewWarp?) {
        if (formDialog?.isShowing == true) return
        val context = requireContext()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val targets = if (existing.any { it.second == WarpProfiles.GROUP }) existing else listOf(0L to ru("Новая группа WARP")) + existing
        var target = (targets.firstOrNull { it.first == form?.groupId } ?: targets.first()).first
        var server = form?.serverId ?: serverId
        var serverTitle = form?.serverName ?: serverName
        var routeMode = when {
            form?.handshakeRegion?.isNotEmpty() == true && (form?.serverId ?: 0L) <= 0L -> "direct_psiphon"
            (form?.serverId ?: serverId) > 0L -> "server"
            else -> "direct"
        }
        var psiphonRegion = form?.handshakeRegion?.takeIf { it.isNotEmpty() } ?: "DE"
        val routeModes = listOf(
            "direct" to "User → WARP",
            "direct_psiphon" to "User → Psiphon → WARP",
            "server" to "User → Server → WARP",
        )
        val psiphonRegions = listOf(
            "DE" to "🇩🇪 Германия (DE)",
            "NL" to "🇳🇱 Нидерланды (NL)",
            "US" to "🇺🇸 США (US)",
            "GB" to "🇬🇧 Великобритания (GB)",
            "FR" to "🇫🇷 Франция (FR)",
            "FI" to "🇫🇮 Финляндия (FI)",
            "SE" to "🇸🇪 Швеция (SE)",
            "CH" to "🇨🇭 Швейцария (CH)",
            "PL" to "🇵🇱 Польша (PL)",
            "AT" to "🇦🇹 Австрия (AT)",
            "CA" to "🇨🇦 Канада (CA)",
            "JP" to "🇯🇵 Япония (JP)",
            "SG" to "🇸🇬 Сингапур (SG)",
            "CZ" to "🇨🇿 Чехия (CZ)",
            "ES" to "🇪🇸 Испания (ES)",
            "IT" to "🇮🇹 Италия (IT)",
            "NO" to "🇳🇴 Норвегия (NO)",
            "RO" to "🇷🇴 Румыния (RO)",
            "EE" to "🇪🇪 Эстония (EE)",
            "LV" to "🇱🇻 Латвия (LV)",
            "LT" to "🇱🇹 Литва (LT)",
            "BG" to "🇧🇬 Болгария (BG)",
            "IE" to "🇮🇪 Ирландия (IE)",
            "AU" to "🇦🇺 Австралия (AU)",
        )

        fun note(text: String, indent: Int = 0) = TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(MobilePalette.muted)
            setPadding(dp(indent), 0, 0, dp(4))
        }
        fun link(onClick: () -> Unit) = TextView(context).apply {
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(MobilePalette.text)
            textSize = 15f
            background = MobilePalette.rowShape(context)
            setPadding(dp(14), dp(10), dp(12), dp(10))
            val arrow = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_baseline_expand_more_24)?.mutate()?.apply {
                setTint(MobilePalette.accent(context))
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, arrow, null)
            compoundDrawablePadding = dp(8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(4)
            }
            MobileFeedback.apply(this, radius = MobilePalette.rowDp.toFloat())
            setOnClickListener { onClick() }
        }

        val kinds = RadioGroup(context)
        for ((mode, title, about) in listOf(
            Triple(WarpClient.MODE_AUTO, ru("Подобрать автоматически"), ru("Попробует все три вида и добавит первый, который подключился.")),
            Triple(WarpClient.TUNNEL_WIREGUARD, "WireGuard", ru("Самый быстрый, но в некоторых сетях его блокируют.")),
            Triple(WarpClient.MODE_AMNEZIA, "AmneziaWG", ru("Тот же WireGuard с маскировкой: помогает, когда обычный блокируют.")),
            Triple(WarpClient.TUNNEL_MASQUE, "MASQUE", ru("Похож на обычный HTTPS. Только он может сменить регион через сервер и при этом пускать трафик напрямую.")),
        )) {
            kinds.addView(RadioButton(context).apply {
                id = View.generateViewId()
                text = title
                minHeight = dp(44)
                tag = mode
            })
            kinds.addView(note(about, 34))
        }
        kinds.check((kinds.findViewWithTag<View>(form?.mode ?: WarpClient.MODE_AUTO) ?: kinds.getChildAt(0)).id)

        var useServerPsiphon = form?.handshakeRegion?.isNotEmpty() == true && (form?.serverId ?: 0L) > 0L
        var userChainChoice = form?.chain ?: false
        var syncingChain = false
        val chain = CheckBox(context).apply {
            text = ru("Также создать готовую цепочку «Сервер → WARP»")
            minHeight = dp(44)
            isChecked = userChainChoice
        }
        val usePsiphonBox = CheckBox(context).apply {
            text = ru("Использовать Psiphon для смены страны")
            minHeight = dp(44)
            isChecked = useServerPsiphon
        }
        val handshakeOnly = CheckBox(context).apply {
            text = ru("Только смена региона (трафик напрямую)")
            minHeight = dp(44)
            isChecked = form?.handshakeOnly ?: false
        }
        val handshakeNote = note("")
        var masqueHttpVersion = form?.masqueHttpVersion ?: 0
        val masqueHttpOptions = listOf(
            0 to ru("Авто (HTTP/3 → HTTP/2)"),
            3 to "HTTP/3 (UDP)",
            2 to "HTTP/2 (TCP)",
        )
        fun mode() = kinds.findViewById<View>(kinds.checkedRadioButtonId)?.tag as? String ?: WarpClient.MODE_AUTO
        fun fieldLabel(text: String) = TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(MobilePalette.muted)
            setPadding(0, dp(8), 0, dp(2))
        }
        lateinit var routeModeRow: TextView
        lateinit var serverRow: TextView
        lateinit var regionRow: TextView
        lateinit var masqueBox: LinearLayout
        lateinit var masqueHttpRow: TextView
        fun supportsPsiphon() = mode() == WarpClient.MODE_AUTO || mode() == WarpClient.TUNNEL_MASQUE
        fun showServer() {
            val allowPsiphon = supportsPsiphon()
            if (!allowPsiphon) {
                if (routeMode == "direct_psiphon") routeMode = "direct"
                if (useServerPsiphon) { useServerPsiphon = false; usePsiphonBox.isChecked = false }
            }
            val usesServer = routeMode == "server"
            val usesPsiphon = routeMode == "direct_psiphon" || (usesServer && usePsiphonBox.isChecked && allowPsiphon)
            val isMasqueMode = usesPsiphon || mode() == WarpClient.TUNNEL_MASQUE
            val canHandshakeOnly = usesServer && isMasqueMode
            if (usesPsiphon && psiphonRegion.isEmpty()) psiphonRegion = "DE"
            val requiresH3 = usesPsiphon || (canHandshakeOnly && handshakeOnly.isChecked)
            if (requiresH3 && masqueHttpVersion == 2) masqueHttpVersion = 0

            routeModeRow.text = ru("Режим") + ": " + (routeModes.firstOrNull { it.first == routeMode }?.second ?: routeModes.first().second)
            serverRow.visibility = if (usesServer) View.VISIBLE else View.GONE
            serverRow.text = ru("Сервер") + ": " + if (server > 0) "«$serverTitle»" else ru("Выберите сервер…")
            usePsiphonBox.visibility = if (usesServer && allowPsiphon) View.VISIBLE else View.GONE
            regionRow.visibility = if (usesPsiphon) View.VISIBLE else View.GONE
            regionRow.text = ru("Страна Psiphon") + ": " + (psiphonRegions.firstOrNull { it.first == psiphonRegion }?.second ?: psiphonRegion)
            chain.visibility = if (usesServer) View.VISIBLE else View.GONE
            handshakeOnly.visibility = if (canHandshakeOnly) View.VISIBLE else View.GONE
            val direct = canHandshakeOnly && handshakeOnly.isChecked
            syncingChain = true
            chain.isChecked = if (direct) true else userChainChoice
            syncingChain = false
            chain.isEnabled = !direct
            val willChain = direct || userChainChoice
            masqueBox.visibility = if (isMasqueMode) View.VISIBLE else View.GONE
            masqueHttpRow.text = ru("Версия HTTP") + ": " + (masqueHttpOptions.firstOrNull { it.first == masqueHttpVersion }?.second ?: masqueHttpOptions.first().second)
            val savedNote = if (usesServer && !willChain) "\nСохранится 1 профиль WARP (для цепочки или «Весь трафик через WARP»)." else ""
            handshakeNote.text = ru(
                when {
                    routeMode == "direct_psiphon" ->
                        "Рукопожатие: вы → Psiphon ($psiphonRegion) → Cloudflare WARP\nТрафик: вы → Cloudflare WARP (регион $psiphonRegion, напрямую на вашей скорости)"
                    usesServer && usesPsiphon && direct ->
                        "Рукопожатие: вы → сервер → Psiphon ($psiphonRegion) → Cloudflare WARP\nТрафик: вы → Cloudflare WARP (регион $psiphonRegion, напрямую на вашей скорости)"
                    usesServer && usesPsiphon ->
                        "Рукопожатие и трафик: вы → сервер → Psiphon ($psiphonRegion) → Cloudflare WARP\nМедленнее, но скрывает ваш IP даже от Cloudflare$savedNote"
                    usesServer && direct ->
                        "Рукопожатие: вы → сервер → Cloudflare WARP\nТрафик: вы → Cloudflare WARP (регион как у сервера, напрямую). Нужен сервер с UDP."
                    usesServer && isMasqueMode ->
                        "Рукопожатие и трафик: вы → сервер → Cloudflare WARP\nРегион как у сервера, весь трафик идёт через него.$savedNote"
                    usesServer ->
                        "Рукопожатие и трафик: вы → сервер → Cloudflare WARP\nРегион как у сервера. Psiphon и «трафик напрямую» доступны только в MASQUE.$savedNote"
                    allowPsiphon ->
                        "Рукопожатие и трафик: вы → Cloudflare WARP\nРегион останется вашим. Для смены страны выберите режим с Psiphon или сервером."
                    else ->
                        "Рукопожатие и трафик: вы → Cloudflare WARP\nРегион останется вашим. Режимы с Psiphon доступны только для MASQUE."
                }
            )
        }
        usePsiphonBox.setOnCheckedChangeListener { _, checked ->
            useServerPsiphon = checked
            if (checked && mode() == WarpClient.MODE_AUTO) {
                kinds.findViewWithTag<View>(WarpClient.TUNNEL_MASQUE)?.let { kinds.check(it.id) }
            }
            showServer()
        }
        chain.setOnCheckedChangeListener { _, checked ->
            if (!syncingChain) {
                userChainChoice = checked
                showServer()
            }
        }
        handshakeOnly.setOnCheckedChangeListener { _, _ -> showServer() }
        kinds.setOnCheckedChangeListener { _, _ -> showServer() }
        routeModeRow = link {
            val allowPsiphon = supportsPsiphon()
            val shownModes = if (allowPsiphon) routeModes else routeModes.filter { it.first == "direct" || it.first == "server" }
            MobileSelector.show(
                context,
                ru("Режим подключения"),
                shownModes.map { it.second },
                shownModes.indexOfFirst { it.first == routeMode }.coerceAtLeast(0),
            ) { idx ->
                routeMode = shownModes[idx].first
                if (routeMode == "direct_psiphon" && mode() == WarpClient.MODE_AUTO) {
                    kinds.findViewWithTag<View>(WarpClient.TUNNEL_MASQUE)?.let { kinds.check(it.id) }
                }
                showServer()
            }
        }
        serverRow = link {
            val choices = arrayListOf<String>()
            if (serverId > 0) choices.add(serverName)
            choices.add(ru("Выбрать другой сервер"))
            if (choices.size == 1) {
                pickServer.launch(Intent(context, ProfileSelectActivity::class.java))
            } else {
                MobileAlertDialogBuilder(context).setTitle(ru("Сервер"))
                    .setItems(choices.toTypedArray()) { _, index ->
                        if (index == choices.lastIndex) {
                            pickServer.launch(Intent(context, ProfileSelectActivity::class.java))
                        } else {
                            server = serverId
                            serverTitle = serverName
                            showServer()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }
        }
        regionRow = link {
            MobileSelector.show(
                context,
                ru("Страна Psiphon"),
                psiphonRegions.map { it.second },
                psiphonRegions.indexOfFirst { it.first == psiphonRegion }.coerceAtLeast(0),
            ) { idx ->
                psiphonRegion = psiphonRegions[idx].first
                showServer()
            }
        }
        val masqueSniInput = EditText(context).apply {
            setSingleLine()
            setText(form?.masqueSni.orEmpty())
            hint = ru("Пусто – без SNI")
        }
        val masquePortInput = EditText(context).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(form?.masquePort?.takeIf { it in 1..65535 }?.toString().orEmpty())
            hint = ru("443")
        }
        masqueHttpRow = link {
            val usesPsiphon = routeMode == "direct_psiphon" || (routeMode == "server" && usePsiphonBox.isChecked && supportsPsiphon())
            val requiresH3 = usesPsiphon || ((routeMode == "server") && mode() == WarpClient.TUNNEL_MASQUE && handshakeOnly.isChecked)
            val allowed = if (requiresH3) masqueHttpOptions.filter { it.first != 2 } else masqueHttpOptions
            MobileSelector.show(
                context,
                ru("Версия HTTP (MASQUE)"),
                allowed.map { it.second },
                allowed.indexOfFirst { it.first == masqueHttpVersion }.coerceAtLeast(0),
            ) { idx ->
                masqueHttpVersion = allowed[idx].first
                showServer()
            }
        }
        masqueBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldLabel(ru("SNI MASQUE (пусто – без SNI; например masque.cloudflareclient.com)")))
            addView(masqueSniInput)
            addView(fieldLabel(ru("Порт MASQUE (по умолчанию 443)")))
            addView(masquePortInput)
            addView(masqueHttpRow)
            addView(note(ru("Для Psiphon и режима «только смена региона» нужен HTTP/3.")))
        }
        showServer()

        lateinit var placeRow: TextView
        fun showPlace() {
            placeRow.text = ru("Группа") + ": " + targets.first { it.first == target }.second
        }
        placeRow = link {
            MobileAlertDialogBuilder(context).setTitle(ru("Группа"))
                .setSingleChoiceItems(targets.map { it.second }.toTypedArray(), targets.indexOfFirst { it.first == target }) { dialog, index ->
                    target = targets[index].first
                    showPlace()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
        showPlace()

        val name = EditText(context).apply {
            setSingleLine()
            setText(form?.name ?: WarpProfiles.nextName(rows.map { it.name }))
            hint = ru("Название")
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(kinds)
            addView(routeModeRow)
            addView(serverRow)
            addView(usePsiphonBox)
            addView(regionRow)
            addView(handshakeOnly)
            addView(chain)
            addView(handshakeNote)
            addView(masqueBox)
            addView(fieldLabel(ru("Название")))
            addView(name)
            addView(placeRow)
            addView(note(ru("Можно выбрать и подписку: при её обновлении WARP останется в группе.")))
        }
        fun read(): NewWarp {
            val usesServer = routeMode == "server"
            val usesPsiphon = routeMode == "direct_psiphon" || (usesServer && usePsiphonBox.isChecked && supportsPsiphon())
            val chosenMode = if (usesPsiphon) WarpClient.TUNNEL_MASQUE else mode()
            val chosenServer = if (usesServer) server else 0L
            val chosenRegion = if (usesPsiphon) psiphonRegion.ifEmpty { "DE" } else ""
            val parsedPort = masquePortInput.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
            return NewWarp(
                name.text.toString().trim(),
                chosenMode,
                target,
                chosenServer,
                serverTitle,
                usesServer && chosenServer > 0 && chain.isChecked,
                usesServer && chosenServer > 0 && chosenMode == WarpClient.TUNNEL_MASQUE && handshakeOnly.isChecked,
                chosenRegion,
                if (chosenMode == WarpClient.TUNNEL_MASQUE) masqueSniInput.text.toString().trim() else "",
                if (chosenMode == WarpClient.TUNNEL_MASQUE) parsedPort else 0,
                if (chosenMode == WarpClient.TUNNEL_MASQUE) masqueHttpVersion else 0,
            )
        }
        readForm = ::read
        onServerPicked = { id ->
            lifecycleScope.launch {
                val picked = withContext(Dispatchers.IO) { ProfileManager.getProfile(id) }
                if (picked == null || picked.type == "chain" || picked.type == "autoselector") {
                    problem(ru("Для цепочки выберите обычный сервер, а не цепочку или автовыбор."))
                } else {
                    server = id
                    serverTitle = picked.displayName()
                    showServer()
                }
            }
        }
        model.pickedServer.takeIf { it > 0 }?.let {
            model.pickedServer = 0L
            onServerPicked?.invoke(it)
        }
        val maxScrollHeight = (resources.displayMetrics.heightPixels * 0.56f).toInt()
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxScrollHeight, MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(box)
        }
        formDialog = MobileAlertDialogBuilder(context)
            .setTitle(ru("Добавить WARP"))
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(ru("Проверить и добавить")) { _, _ ->
                val filled = read()
                if (routeMode == "server" && filled.serverId <= 0L) {
                    problem(ru("Выберите сервер в поле «Сервер» или переключите режим на «User → WARP»."))
                    return@setPositiveButton
                }
                val title = filled.name.ifEmpty { WarpProfiles.nextName(rows.map { it.name }) }
                val effectiveMode = if (filled.handshakeRegion.isNotEmpty()) WarpClient.TUNNEL_MASQUE else filled.mode
                val effectiveServer = filled.serverId
                val effectiveHandshakeOnly = effectiveServer > 0 && effectiveMode == WarpClient.TUNNEL_MASQUE && filled.handshakeOnly
                val request = NewWarp(
                    title,
                    effectiveMode,
                    filled.groupId,
                    effectiveServer,
                    filled.serverName,
                    effectiveServer > 0 && (filled.chain || effectiveHandshakeOnly),
                    effectiveHandshakeOnly,
                    filled.handshakeRegion,
                    filled.masqueSni,
                    filled.masquePort,
                    if ((filled.handshakeRegion.isNotEmpty() || effectiveHandshakeOnly) && filled.masqueHttpVersion == 2) 0 else filled.masqueHttpVersion,
                )
                WarpGenerate.confirmTerms(context) { model.prepare(request) }
            }
            .setOnDismissListener {
                readForm = null
                onServerPicked = null
            }
            .show()
    }

    private fun problem(text: String) {
        if (isAdded) MobileAlertDialogBuilder(requireContext()).setTitle(ru("WARP не добавлен")).setMessage(text)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun showProgress(text: String?) {
        if (text == null) {
            progressDialog?.dismiss()
            progressDialog = null
            progress = null
            return
        }
        progress?.let {
            it.text = text
            return
        }
        val context = requireContext()
        val status = TextView(context).apply {
            val side = (24 * resources.displayMetrics.density).toInt()
            setPadding(side, side / 2, side, 0)
            textSize = 15f
            this.text = text
        }
        progress = status
        progressDialog = MobileAlertDialogBuilder(context).setTitle(ru("Добавить WARP")).setView(status).setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> model.cancel() }.show()
    }

    private fun showOutcome(request: NewWarp, draft: WarpClient.Draft) {
        val outbound = draft.outbound
        val builder = MobileAlertDialogBuilder(requireContext()).setOnCancelListener { model.outcome.value = null }
        if (outbound != null && draft.ready) {
            builder.setTitle(ru("Добавить WARP"))
                .setMessage(ru("Этот сервер работает через отдельную программу, поэтому проверить WARP через него заранее нельзя. Добавить без проверки?"))
                .setPositiveButton(R.string.yes) { _, _ -> model.save(request, outbound) }
                .setNegativeButton(R.string.no) { _, _ -> model.outcome.value = null }
        } else {
            builder.setTitle(ru("WARP не добавлен")).setMessage(draft.reason)
                .setPositiveButton(ru("Повторить")) { _, _ -> model.prepare(request) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> model.outcome.value = null }
            // The address search dials directly, so it helps direct WARP and handover-only WARP.
            if (outbound != null && (request.serverId <= 0 || request.handshakeOnly)) builder.setNeutralButton(ru("Найти рабочий адрес")) { _, _ ->
                model.outcome.value = null
                request.draft = outbound
                model.pending = request
                warpFinder.launch(WarpFinderActivity.Request(0L, ProxyEntity(id = 0L).putOutbound(outbound)))
            }
        }
        outcomeDialog = builder.show()
    }

    private fun openEndpointFinder() {
        val savedRows = rows.filter { it.id > 0L }
        val target = savedRows.firstOrNull { it.id == chosen } ?: savedRows.firstOrNull()
        if (target == null) {
            (activity as? app.rawline.mobile.ui.ThemedActivity)?.snackbar(ru("Сначала добавьте WARP, затем подберите рабочий адрес."))?.show()
            return
        }
        if (savedRows.size == 1) {
            model.pending = null
            warpFinder.launch(WarpFinderActivity.Request(target.id))
            return
        }
        val labels = savedRows.map { "${it.name} (${it.mode})" }
        app.rawline.mobile.ui.MobileSelector.show(
            requireContext(),
            ru("Выберите WARP"),
            labels,
            savedRows.indexOfFirst { it.id == target.id }.coerceAtLeast(0),
        ) { idx ->
            model.pending = null
            warpFinder.launch(WarpFinderActivity.Request(savedRows[idx].id))
        }
    }

    /** Only addresses that already opened a page are offered, so the chosen one needs no second check. */
    private fun applyToDraft(choice: WarpFinderActivity.Choice) {
        val request = model.pending
        if (request == null) {
            if (choice.profileId > 0L) {
                lifecycleScope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        val entity = ProfileManager.getProfile(choice.profileId) ?: return@withContext false
                        if (!ScanProfiles.applyWarpEndpoint(entity, choice.entry, choice.junk, choice.http2)) return@withContext false
                        ProfileManager.updateProfile(entity)
                        true
                    }
                    if (updated && isAdded) {
                        reload()
                        (activity as? app.rawline.mobile.ui.ThemedActivity)?.snackbar(ru("Адрес WARP обновлён"))?.show()
                    }
                }
            }
            return
        }
        model.pending = null
        val entity = ProxyEntity(id = 0L).putOutbound(request.draft ?: return)
        if (ScanProfiles.applyWarpEndpoint(entity, choice.entry, choice.junk, choice.http2)) model.save(request, entity.outbound)
    }

    private companion object {
        const val KEY_ALL = "warpAll"
        const val KEY_CHOSEN = "warpChosen"
        const val KEY_ABOUT = "warpAbout"
        const val KEY_PROFILES = "warpProfiles"
        const val KEY_PROFILE_CREATE = "warpCreate"
        const val KEY_FIND_ENDPOINT = "warpFindEndpoint"
        const val KEY_EXTRA = "warpExtra"
    }
}

/**
 * The Settings › Routing row of the WARP screen, summarised as "On · WireGuard" or "Off"; the summary follows
 * changes made elsewhere on the screen (the route quick switch toggles WARP).
 */
class WarpEntryPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : Preference(context, attrs), OnPreferenceDataStoreChangeListener {

    /** Read off the main thread: the chosen WARP is a profile in the database. */
    private var mode: String? = null

    private fun loadMode() {
        runOnIoDispatcher {
            val used = WarpClient.modeInUse()
            runOnMainDispatcher {
                mode = used
                notifyChanged()
            }
        }
    }

    override fun getSummary(): CharSequence = if (DataStore.enableWarp) {
        mode?.let { context.getString(R.string.warp_state_on, WarpClient.modeName(it)) } ?: " "
    } else {
        context.getString(R.string.warp_state_off)
    }

    override fun onAttached() {
        super.onAttached()
        DataStore.configurationStore.registerChangeListener(this)
        loadMode()
    }

    override fun onDetached() {
        DataStore.configurationStore.unregisterChangeListener(this)
        super.onDetached()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key == SettingsRegistry.ENABLE_WARP.key || key == SettingsRegistry.WARP_MODE.key || key == SettingsRegistry.WARP_PROFILE.key) {
            loadMode()
        }
    }
}

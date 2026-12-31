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

    private class Row(val id: Long, val name: String, val mode: String, val address: String, val handshakeOnly: Boolean)

    private var rows = emptyList<Row>()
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
                    masque != null && masque.handshake_region.isNotEmpty() -> ru("MASQUE · ${masque.handshake_region} (напрямую)")
                    masque?.detour_handshake_only == true -> ru("MASQUE, смена региона")
                    else -> WarpProfiles.modeName(outbound)
                }
                Row(id, outbound.displayName(), modeLabel, outbound.displayAddress(),
                    masque?.detour_handshake_only == true || (masque?.handshake_region?.isNotEmpty() == true))
            }
            Triple(list, WarpProfiles.chosenId(), ProfileManager.getProfile(DataStore.selectedProxy))
        }
        if (!isAdded) return
        rows = list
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
        for (row in rows) category.addPreference(Preference(requireContext()).apply {
            key = "warpProfile" + row.id
            isPersistent = false
            title = row.name
            summary = listOfNotNull(row.mode + " · " + row.address, model.results[row.id]).joinToString("\n")
            setIcon(R.drawable.ic_warp_cloud)
            setOnPreferenceClickListener {
                showActions(row)
                true
            }
        })
        pref<Preference>(KEY_CHOSEN).summary = rows.firstOrNull { it.id == chosen }?.let { it.name + " · " + it.mode }
            ?: ru(if (rows.isEmpty()) "Сначала добавьте WARP" else "Не выбран")
    }

    private fun showPath() {
        val server = if (serverName.isEmpty()) ru("сервер") else "«$serverName»"
        val used = rows.firstOrNull { it.id == chosen }
        val name = used?.name
        pref<SwitchPreference>(SettingsRegistry.ENABLE_WARP.key).summary = ru(
            when {
                !DataStore.enableWarp -> "Сейчас: вы → $server → сайт. WARP не участвует."
                name == null -> "Включено, но WARP не выбран: подключение не запустится. Выберите WARP ниже или добавьте новый."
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

    private fun showActions(row: Row) {
        val actions = listOf<Pair<String, () -> Unit>>(
            ru("Проверить") to { model.check(row.id, serverId, serverName) },
            ru("Найти рабочий адрес") to { find(row) },
            ru("Изменить") to { edit(row) },
            ru("Удалить") to { remove(row) },
        )
        MobileAlertDialogBuilder(requireContext()).setTitle(row.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }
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
        var usePsiphon = form?.handshakeRegion?.isNotEmpty() == true && (form?.serverId ?: 0L) <= 0L
        var psiphonRegion = form?.handshakeRegion.orEmpty()
        var masqueHttpVersion = form?.masqueHttpVersion ?: 0
        val masqueHttpOptions = listOf(
            0 to ru("Авто (HTTP/3 → HTTP/2)"),
            3 to "HTTP/3 (UDP)",
            2 to "HTTP/2 (TCP)",
        )
        val psiphonRegions = listOf(
            "" to "Как у сервера (без Psiphon)",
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

        val chain = CheckBox(context).apply {
            text = ru("Добавить и готовую цепочку «сервер → WARP»")
            minHeight = dp(48)
            isChecked = form?.chain ?: true
        }
        val handshakeOnly = CheckBox(context).apply {
            text = ru("Сменить регион через сервер, а трафик пускать напрямую")
            minHeight = dp(48)
            isChecked = form?.handshakeOnly ?: false
        }
        val handshakeNote = note("")
        fun mode() = kinds.findViewById<View>(kinds.checkedRadioButtonId)?.tag as? String ?: WarpClient.MODE_AUTO
        lateinit var serverRow: TextView
        lateinit var regionRow: TextView
        lateinit var masqueBox: LinearLayout
        lateinit var masqueHttpRow: TextView
        fun supportsPsiphon() = mode() == WarpClient.MODE_AUTO || mode() == WarpClient.TUNNEL_MASQUE
        fun showServer() {
            if (usePsiphon && !supportsPsiphon()) {
                usePsiphon = false
            }
            val isMasqueMode = usePsiphon || mode() == WarpClient.TUNNEL_MASQUE
            val masque = if (!usePsiphon && server > 0 && mode() == WarpClient.TUNNEL_MASQUE) View.VISIBLE else View.GONE
            val wantsHandover = usePsiphon || (masque == View.VISIBLE && (handshakeOnly.isChecked || psiphonRegion.isNotEmpty()))
            if (wantsHandover && masqueHttpVersion == 2) masqueHttpVersion = 0
            serverRow.text = ru("Подключать") + ": " + when {
                usePsiphon -> ru("Смена региона через Psiphon (напрямую)")
                server > 0 -> ru("через «$serverTitle»")
                else -> ru("Напрямую, без сервера")
            }
            regionRow.visibility = if (usePsiphon || masque == View.VISIBLE) View.VISIBLE else View.GONE
            if (usePsiphon && psiphonRegion.isEmpty()) psiphonRegion = "DE"
            regionRow.text = ru("Страна Psiphon") + ": " + (psiphonRegions.firstOrNull { it.first == psiphonRegion }?.second ?: psiphonRegion)
            chain.visibility = if (!usePsiphon && server > 0) View.VISIBLE else View.GONE
            handshakeOnly.visibility = masque
            val direct = masque == View.VISIBLE && handshakeOnly.isChecked
            // Only a connection that starts at the server changes the region.
            if (direct) chain.isChecked = true
            chain.isEnabled = !direct
            masqueBox.visibility = if (isMasqueMode) View.VISIBLE else View.GONE
            masqueHttpRow.text = ru("Версия HTTP") + ": " + (masqueHttpOptions.firstOrNull { it.first == masqueHttpVersion }?.second ?: masqueHttpOptions.first().second)
            handshakeNote.text = ru(
                when {
                    usePsiphon -> "Psiphon откроет туннель в выбранной стране, а весь трафик пойдёт напрямую через Cloudflare WARP. Свой сервер не нужен."
                    server <= 0 -> if (supportsPsiphon()) "Регион останется вашим. Чтобы сменить его, выберите Psiphon или сервер в нужной стране."
                        else "Регион останется вашим. Смена региона через Psiphon доступна только для MASQUE."
                    direct && psiphonRegion.isNotEmpty() -> "Сначала через сервер откроется Psiphon ($psiphonRegion), затем трафик пойдёт напрямую через WARP."
                    direct -> "Регион станет как у сервера, а трафик пойдёт напрямую, на скорости вашего интернета. Сервер нужен только на время подключения. Подключайтесь к готовой цепочке."
                    masque == View.VISIBLE && psiphonRegion.isNotEmpty() -> "Через сервер откроется Psiphon ($psiphonRegion) и WARP, весь трафик пойдёт через эту цепочку."
                    masque == View.VISIBLE -> "Регион станет как у сервера, но весь трафик пойдёт через него. Включите галку выше, чтобы трафик шёл напрямую."
                    else -> "Регион станет как у сервера, но весь трафик пойдёт через него. Менять регион и пускать трафик напрямую умеет только MASQUE."
                }
            )
        }
        handshakeOnly.setOnCheckedChangeListener { _, _ -> showServer() }
        kinds.setOnCheckedChangeListener { _, _ -> showServer() }
        serverRow = link {
            val allowPsiphon = supportsPsiphon()
            val choices = arrayListOf(ru("Напрямую, без сервера"))
            val psiphonIndex = if (allowPsiphon) {
                choices.add(ru("Смена региона через Psiphon (напрямую)"))
                choices.lastIndex
            } else -1
            if (serverId > 0) choices.add(serverName)
            choices.add(ru("Выбрать другой сервер"))
            MobileAlertDialogBuilder(context).setTitle(ru("Подключать"))
                .setItems(choices.toTypedArray()) { _, index ->
                    when {
                        index == 0 -> {
                            usePsiphon = false
                            server = 0L
                        }
                        index == psiphonIndex -> {
                            usePsiphon = true
                            server = 0L
                            if (mode() == WarpClient.MODE_AUTO) {
                                kinds.findViewWithTag<View>(WarpClient.TUNNEL_MASQUE)?.let { kinds.check(it.id) }
                            }
                        }
                        index == choices.lastIndex -> {
                            usePsiphon = false
                            pickServer.launch(Intent(context, ProfileSelectActivity::class.java))
                        }
                        else -> {
                            usePsiphon = false
                            server = serverId
                            serverTitle = serverName
                        }
                    }
                    val masqueSniInput = EditText(context).apply {
            setSingleLine()
            setText(form?.masqueSni.orEmpty())
            hint = ru("SNI MASQUE (пусто – без SNI)")
        }
        val masquePortInput = EditText(context).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(form?.masquePort?.takeIf { it in 1..65535 }?.toString().orEmpty())
            hint = ru("Порт MASQUE (по умолч. 443)")
        }
        masqueHttpRow = link {
            val requiresH3 = usePsiphon || (!usePsiphon && server > 0 && mode() == WarpClient.TUNNEL_MASQUE && (handshakeOnly.isChecked || psiphonRegion.isNotEmpty()))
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
            addView(masqueSniInput)
            addView(masquePortInput)
            addView(masqueHttpRow)
            addView(note(ru("Параметры применяются при проверке. Для Psiphon и прямой передачи трафика нужен HTTP/3.")))
        }
        showServer()
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
        regionRow = link {
            val shown = if (usePsiphon) psiphonRegions.filter { it.first.isNotEmpty() } else psiphonRegions
            MobileSelector.show(
                context,
                ru("Страна Psiphon"),
                shown.map { it.second },
                shown.indexOfFirst { it.first == psiphonRegion }.coerceAtLeast(0),
            ) { idx ->
                psiphonRegion = shown[idx].first
                val masqueSniInput = EditText(context).apply {
            setSingleLine()
            setText(form?.masqueSni.orEmpty())
            hint = ru("SNI MASQUE (пусто – без SNI)")
        }
        val masquePortInput = EditText(context).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(form?.masquePort?.takeIf { it in 1..65535 }?.toString().orEmpty())
            hint = ru("Порт MASQUE (по умолч. 443)")
        }
        masqueHttpRow = link {
            val requiresH3 = usePsiphon || (!usePsiphon && server > 0 && mode() == WarpClient.TUNNEL_MASQUE && (handshakeOnly.isChecked || psiphonRegion.isNotEmpty()))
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
            addView(masqueSniInput)
            addView(masquePortInput)
            addView(masqueHttpRow)
            addView(note(ru("Параметры применяются при проверке. Для Psiphon и прямой передачи трафика нужен HTTP/3.")))
        }
        showServer()
            }
        }
        val masqueSniInput = EditText(context).apply {
            setSingleLine()
            setText(form?.masqueSni.orEmpty())
            hint = ru("SNI MASQUE (пусто – без SNI)")
        }
        val masquePortInput = EditText(context).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(form?.masquePort?.takeIf { it in 1..65535 }?.toString().orEmpty())
            hint = ru("Порт MASQUE (по умолч. 443)")
        }
        masqueHttpRow = link {
            val requiresH3 = usePsiphon || (!usePsiphon && server > 0 && mode() == WarpClient.TUNNEL_MASQUE && (handshakeOnly.isChecked || psiphonRegion.isNotEmpty()))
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
            addView(masqueSniInput)
            addView(masquePortInput)
            addView(masqueHttpRow)
            addView(note(ru("Параметры применяются при проверке. Для Psiphon и прямой передачи трафика нужен HTTP/3.")))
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
            addView(serverRow)
            addView(regionRow)
            addView(chain)
            addView(handshakeOnly)
            addView(handshakeNote)
            addView(masqueBox)
            addView(name)
            addView(placeRow)
            addView(note(ru("Можно выбрать и подписку: при её обновлении WARP останется в группе.")))
        }
        fun read(): NewWarp {
            val chosenMode = if (usePsiphon) WarpClient.TUNNEL_MASQUE else mode()
            val chosenServer = if (usePsiphon) 0L else server
            val chosenRegion = if (usePsiphon || (chosenServer > 0 && chosenMode == WarpClient.TUNNEL_MASQUE)) psiphonRegion else ""
            val parsedPort = masquePortInput.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
            return NewWarp(
                name.text.toString().trim(),
                chosenMode,
                target,
                chosenServer,
                serverTitle,
                !usePsiphon && chosenServer > 0 && chain.isChecked,
                !usePsiphon && chosenServer > 0 && chosenMode == WarpClient.TUNNEL_MASQUE && handshakeOnly.isChecked,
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
                    val masqueSniInput = EditText(context).apply {
            setSingleLine()
            setText(form?.masqueSni.orEmpty())
            hint = ru("SNI MASQUE (пусто – без SNI)")
        }
        val masquePortInput = EditText(context).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(form?.masquePort?.takeIf { it in 1..65535 }?.toString().orEmpty())
            hint = ru("Порт MASQUE (по умолч. 443)")
        }
        masqueHttpRow = link {
            val requiresH3 = usePsiphon || (!usePsiphon && server > 0 && mode() == WarpClient.TUNNEL_MASQUE && (handshakeOnly.isChecked || psiphonRegion.isNotEmpty()))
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
            addView(masqueSniInput)
            addView(masquePortInput)
            addView(masqueHttpRow)
            addView(note(ru("Параметры применяются при проверке. Для Psiphon и прямой передачи трафика нужен HTTP/3.")))
        }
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

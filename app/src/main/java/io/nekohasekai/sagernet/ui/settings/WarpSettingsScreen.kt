package app.rawline.mobile.ui.settings

import android.content.Context
import android.content.Intent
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
import androidx.lifecycle.lifecycleScope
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
import app.rawline.mobile.ktx.runOnMainDispatcher
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.scan.ScanProfiles
import app.rawline.mobile.ui.MobileAlertDialogBuilder
import app.rawline.mobile.ui.MobileFeedback
import app.rawline.mobile.ui.MobilePalette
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Routing Settings › WARP, laid out like the desktop's WARP tab: the switch for all traffic with the WARP it uses, the
 * user's WARPs, and what only matters when Cloudflare does not answer. A WARP is saved only after a page opened through it.
 */
class WarpSettingsFragment : SettingsScreenFragment(R.xml.settings_warp) {

    private class Row(val id: Long, val name: String, val mode: String, val address: String)

    private var rows = emptyList<Row>()
    private var chosen = 0L
    /** The selected server when a WARP can go behind it; 0 otherwise. */
    private var serverId = 0L
    private var serverName = ""
    private val results = HashMap<Long, String>()
    private var checking = false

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
            if (enabled && !WarpClient.isGenerated()) {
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
        lifecycleScope.launch { load() }
    }

    private suspend fun load() {
        val (list, used, server) = withContext(Dispatchers.IO) {
            val saved = WarpProfiles.all().map { it.id to it.outbound }
            val builtin = listOf(WarpProfiles.BUILTIN_WIREGUARD, WarpProfiles.BUILTIN_MASQUE).mapNotNull { id ->
                WarpProfiles.byId(id)?.let { id to it.apply { name = ru("Общий WARP") } }
            }
            val list = (saved + builtin).map { (id, outbound) ->
                Row(id, outbound.displayName(), WarpProfiles.modeName(outbound), outbound.displayAddress())
            }
            Triple(list, WarpProfiles.chosenId(), ProfileManager.getProfile(DataStore.selectedProxy))
        }
        if (!isAdded) return
        rows = list
        chosen = used
        serverName = server?.displayName().orEmpty()
        serverId = server?.takeIf { usableServer(it) && !WarpProfiles.isWarp(it.outbound) }?.id ?: 0L
        pref<SwitchPreference>(SettingsRegistry.ENABLE_WARP.key).isChecked = DataStore.enableWarp
        showRows()
        showPath()
    }

    private fun usableServer(server: ProxyEntity) =
        server.type != "chain" && server.type != "autoselector" && !server.outbound.isExtraCore() && !server.outbound.isXrayFullConfig()

    private fun showRows() {
        val category = pref<PreferenceCategory>(KEY_PROFILES)
        for (index in category.preferenceCount - 1 downTo 0) {
            val row = category.getPreference(index)
            if (row.key != KEY_PROFILE_CREATE) category.removePreference(row)
        }
        for (row in rows) category.addPreference(Preference(requireContext()).apply {
            key = "warpProfile" + row.id
            isPersistent = false
            title = row.name
            summary = listOfNotNull(row.mode + " · " + row.address, results[row.id]).joinToString("\n")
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
        val name = rows.firstOrNull { it.id == chosen }?.name
        pref<SwitchPreference>(SettingsRegistry.ENABLE_WARP.key).summary = ru(
            when {
                !DataStore.enableWarp -> "Сейчас: вы → $server → сайт. WARP не участвует."
                name == null -> "Включено, но WARP не выбран: подключение не запустится. Выберите WARP ниже или добавьте новый."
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
            ru("Проверить") to { check(row) },
            ru("Найти рабочий адрес") to { find(row) },
            ru("Изменить") to { edit(row) },
            ru("Удалить") to { remove(row) },
        )
        MobileAlertDialogBuilder(requireContext()).setTitle(row.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun checkText(check: WarpClient.Check): String = when {
        check.unsupported -> ru("заранее не проверить")
        !check.connected -> ru("не подключается")
        else -> ru("${check.latency} мс") + if (check.node.isEmpty()) "" else ", " + check.node
    }

    /** Opens a page through the WARP: directly, and behind the selected server when there is one. */
    private fun check(row: Row) {
        if (checking) return
        checking = true
        results[row.id] = ru("Проверяю…")
        showRows()
        val behind = serverId
        val behindName = serverName
        lifecycleScope.launch {
            try {
                val outbound = withContext(Dispatchers.IO) { WarpProfiles.byId(row.id) }
                if (outbound == null) {
                    results.remove(row.id)
                    load()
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
                results[row.id] = text
            } finally {
                checking = false
            }
            if (isAdded) showRows()
        }
    }

    private fun edit(row: Row) {
        lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) { ProfileManager.getProfile(WarpProfiles.materialize(row.id)) }
            results.remove(row.id)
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
                    results.remove(row.id)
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
                results.remove(choice.profileId)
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

    private class NewWarp(val name: String, val mode: String, val groupId: Long, val serverId: Long, val chain: Boolean) {
        /** Kept between tries, so a repeat does not register another device. */
        val identities = HashMap<String, WarpClient.Identity>()
        var draft: Outbound? = null
    }

    private var pending: NewWarp? = null
    private var onServerPicked: ((Long) -> Unit)? = null

    private val pickServer = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == android.app.Activity.RESULT_OK && id > 0) onServerPicked?.invoke(id)
    }

    private fun askNewWarp() {
        lifecycleScope.launch {
            load()
            val targets = withContext(Dispatchers.IO) { WarpProfiles.targets().map { it.id to it.displayName() } }
            if (isAdded) showNewWarpDialog(targets)
        }
    }

    private fun showNewWarpDialog(existing: List<Pair<Long, String>>) {
        val context = requireContext()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val targets = if (existing.any { it.second == WarpProfiles.GROUP }) existing else listOf(0L to ru("Новая группа WARP")) + existing
        var target = targets.first().first
        var server = serverId
        var serverTitle = serverName

        fun note(text: String, indent: Int = 0) = TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(MobilePalette.muted)
            setPadding(dp(indent), 0, 0, dp(4))
        }
        fun link(onClick: () -> Unit) = TextView(context).apply {
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(MobilePalette.accent(context))
            textSize = 15f
            MobileFeedback.apply(this, radius = 12f)
            setOnClickListener { onClick() }
        }

        val kinds = RadioGroup(context)
        for ((mode, title, about) in listOf(
            Triple(WarpClient.MODE_AUTO, ru("Подобрать автоматически"), ru("Попробует все три вида и добавит первый, который подключился.")),
            Triple(WarpClient.TUNNEL_WIREGUARD, "WireGuard", ru("Самый быстрый, но в некоторых сетях его блокируют.")),
            Triple(WarpClient.MODE_AMNEZIA, "AmneziaWG", ru("Тот же WireGuard с маскировкой: помогает, когда обычный блокируют.")),
            Triple(WarpClient.TUNNEL_MASQUE, "MASQUE", ru("Похож на обычный HTTPS, работает и там, где не проходит UDP.")),
        )) {
            kinds.addView(RadioButton(context).apply {
                id = View.generateViewId()
                text = title
                minHeight = dp(44)
                tag = mode
            })
            kinds.addView(note(about, 32))
        }
        kinds.check(kinds.getChildAt(0).id)

        val chain = CheckBox(context).apply {
            text = ru("Добавить и готовую цепочку «сервер → WARP»")
            minHeight = dp(48)
            isChecked = true
        }
        lateinit var serverRow: TextView
        fun showServer() {
            serverRow.text = ru("Подключать") + ": " + if (server > 0) ru("через «$serverTitle»") else ru("Напрямую, без сервера")
            chain.visibility = if (server > 0) View.VISIBLE else View.GONE
        }
        serverRow = link {
            val choices = arrayListOf(ru("Напрямую, без сервера"))
            if (serverId > 0) choices.add(serverName)
            choices.add(ru("Выбрать другой сервер"))
            MobileAlertDialogBuilder(context).setTitle(ru("Подключать"))
                .setItems(choices.toTypedArray()) { _, index ->
                    when {
                        index == 0 -> server = 0L
                        index == choices.lastIndex -> {
                            onServerPicked = { id ->
                                val picked = ProfileManager.getProfile(id)
                                if (picked == null || picked.type == "chain" || picked.type == "autoselector") {
                                    problem(ru("Для цепочки выберите обычный сервер, а не цепочку или автовыбор."))
                                } else {
                                    server = id
                                    serverTitle = picked.displayName()
                                    showServer()
                                }
                            }
                            pickServer.launch(Intent(context, ProfileSelectActivity::class.java))
                        }
                        else -> {
                            server = serverId
                            serverTitle = serverName
                        }
                    }
                    showServer()
                }
                .setNegativeButton(android.R.string.cancel, null).show()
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
            setText(WarpProfiles.nextName(rows.map { it.name }))
            hint = ru("Название")
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(kinds)
            addView(serverRow)
            addView(chain)
            addView(name)
            addView(placeRow)
            addView(note(ru("Можно выбрать и подписку: при её обновлении WARP останется в группе.")))
        }
        MobileAlertDialogBuilder(context)
            .setTitle(ru("Добавить WARP"))
            .setView(ScrollView(context).apply { addView(box) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(ru("Проверить и добавить")) { _, _ ->
                val mode = kinds.findViewById<View>(kinds.checkedRadioButtonId)?.tag as? String ?: WarpClient.MODE_AUTO
                val title = name.text.toString().trim().ifEmpty { WarpProfiles.nextName(rows.map { it.name }) }
                val request = NewWarp(title, mode, target, server, server > 0 && chain.isChecked)
                WarpGenerate.confirmTerms(context) { prepare(request) }
            }
            .show()
    }

    private fun problem(text: String) {
        if (isAdded) MobileAlertDialogBuilder(requireContext()).setTitle(ru("WARP не добавлен")).setMessage(text)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    /** Registers and checks; nothing is saved unless a page opened through the new WARP. */
    private fun prepare(request: NewWarp) {
        val context = context ?: return
        val status = TextView(context).apply {
            val side = (24 * resources.displayMetrics.density).toInt()
            setPadding(side, side / 2, side, 0)
            textSize = 15f
            text = ru("Регистрирую WARP в Cloudflare…")
        }
        var job: Job? = null
        val dialog = MobileAlertDialogBuilder(context).setTitle(ru("Добавить WARP")).setView(status).setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> job?.cancel() }.show()
        job = lifecycleScope.launch {
            val draft = try {
                WarpClient.prepare(request.mode, request.name, request.serverId, request.identities) { status.text = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                WarpClient.Draft(null, null, e.readableMessage, "")
            } finally {
                if (dialog.isShowing) dialog.dismiss()
            }
            if (!isAdded) return@launch
            if (draft.details.isNotEmpty()) Logs.w("[WARP] ${draft.details}")
            val outbound = draft.outbound
            when {
                outbound == null || !draft.ready -> failed(request, draft)
                draft.check?.unsupported == true -> MobileAlertDialogBuilder(context).setTitle(ru("Добавить WARP"))
                    .setMessage(ru("Этот сервер работает через отдельную программу, поэтому проверить WARP через него заранее нельзя. Добавить без проверки?"))
                    .setPositiveButton(R.string.yes) { _, _ -> save(request, outbound) }
                    .setNegativeButton(R.string.no, null).show()
                else -> save(request, outbound)
            }
        }
    }

    private fun failed(request: NewWarp, draft: WarpClient.Draft) {
        val builder = MobileAlertDialogBuilder(requireContext()).setTitle(ru("WARP не добавлен")).setMessage(draft.reason)
            .setPositiveButton(ru("Повторить")) { _, _ -> prepare(request) }
            .setNegativeButton(android.R.string.cancel, null)
        // The address search dials directly, so it only helps a WARP used without a server.
        val outbound = draft.outbound
        if (outbound != null && request.serverId <= 0) builder.setNeutralButton(ru("Найти рабочий адрес")) { _, _ ->
            request.draft = outbound
            pending = request
            warpFinder.launch(WarpFinderActivity.Request(0L, ProxyEntity(id = 0L).putOutbound(outbound)))
        }
        builder.show()
    }

    /** Only addresses that already opened a page are offered, so the chosen one needs no second check. */
    private fun applyToDraft(choice: WarpFinderActivity.Choice) {
        val request = pending ?: return
        pending = null
        val entity = ProxyEntity(id = 0L).putOutbound(request.draft ?: return)
        if (ScanProfiles.applyWarpEndpoint(entity, choice.entry, choice.junk, choice.http2)) save(request, entity.outbound)
    }

    private fun save(request: NewWarp, outbound: Outbound) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val server = if (request.chain) ProfileManager.getProfile(request.serverId) else null
                val saved = WarpProfiles.save(outbound, server, request.groupId)
                // The first one is ready for the switch right away; the switch itself stays the user's.
                if (!WarpClient.isGenerated()) WarpProfiles.choose(saved.id)
            }
            if (isAdded) load()
        }
    }

    private companion object {
        const val KEY_ALL = "warpAll"
        const val KEY_CHOSEN = "warpChosen"
        const val KEY_ABOUT = "warpAbout"
        const val KEY_PROFILES = "warpProfiles"
        const val KEY_PROFILE_CREATE = "warpProfileCreate"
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

    override fun getSummary(): CharSequence = if (DataStore.enableWarp) {
        context.getString(R.string.warp_state_on, WarpClient.modeName(WarpClient.modeInUse()))
    } else {
        context.getString(R.string.warp_state_off)
    }

    override fun onAttached() {
        super.onAttached()
        DataStore.configurationStore.registerChangeListener(this)
    }

    override fun onDetached() {
        DataStore.configurationStore.unregisterChangeListener(this)
        super.onDetached()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key == SettingsRegistry.ENABLE_WARP.key || key == SettingsRegistry.WARP_MODE.key || key == SettingsRegistry.WARP_PROFILE.key) {
            runOnMainDispatcher { notifyChanged() }
        }
    }
}

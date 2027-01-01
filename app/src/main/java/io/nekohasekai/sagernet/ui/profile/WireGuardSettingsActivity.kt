package app.rawline.mobile.ui.profile

import app.rawline.mobile.utils.ru
import android.text.InputType
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.TwoStatePreference
import app.rawline.mobile.ui.MobileAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import app.rawline.mobile.R
import app.rawline.mobile.bg.CoreServiceClient
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.dp2px
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.types.WireGuard
import app.rawline.mobile.outbound.types.WireGuardChecks
import app.rawline.mobile.scan.ScanProfiles
import app.rawline.mobile.ui.ValidationForm
import app.rawline.mobile.ui.scan.ScannerUi
import app.rawline.mobile.ui.scan.WarpFinderActivity
import app.rawline.mobile.ui.warp.WarpClient
import app.rawline.mobile.ui.warp.WarpGenerate
import app.rawline.mobile.ui.warp.setFieldText
import app.rawline.mobile.validation.Validation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** WireGuard / AmneziaWG: the endpoint lives in `peer.*`, the interface in the top-level fields. */
class WireGuardSettingsActivity : BindingSettingsActivity<WireGuard>() {

    override fun createEntity() = WireGuard()
    override val preferencesResource = R.xml.wireguard_preferences

    init {
        pbm.text("name")
        pbm.text("peer.address")
        pbm.int("peer.port")
        pbm.text("address")
        pbm.text("dns")
        pbm.text("private_key")
        pbm.text("peer.public_key")
        pbm.text("peer.pre_shared_key")
        pbm.text("peer.reserved")
        pbm.text("peer.persistent_keepalive")
        pbm.int("mtu")
        pbm.bool("system")
        pbm.int("worker_count")
        pbm.text("udp_timeout")
        pbm.bool("enable_amnezia")
        for (field in listOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4")) pbm.int(field)
        for (field in listOf(
            "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5", "header_protection_key", "content_padding_addition",
            "rekey_after_time", "rekey_timeout", "reject_after_time", "keepalive_timeout", "max_handshake_attempts",
        )) pbm.text(field)
        pbm.bool("random_trailers")
        pbm.bool("disable_cookies")
        pbm.text("obfs_type")
        pbm.text("obfs_key")
        pbm.text("obfs_masking")
        pbm.int("obfs_obfuscate_bytes")
        pbm.text("obfs_media_ssrc")
    }

    /** edit_wireguard.cpp onEnd: reserved and addresses take commas as well as lines, bare addresses get /32 or /128. */
    override fun WireGuard.serialize() {
        pbm.fromCacheAll(this)
        WireGuardChecks.wireguardReserved(reservedText(DataStore.profileCacheStore.getString("peer.reserved").orEmpty()), peer.reserved)
        dns = dns.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        address = address.flatMapTo(ArrayList()) { it.split(',') }
        fixAddress()
    }

    private fun reservedText(text: String) = text.replace('\n', ',')

    override fun issueKey(field: String): String? = when (field) {
        "server" -> "peer.address"
        "server_port" -> "peer.port"
        "public_key", "pre_shared_key", "reserved" -> "peer.$field"
        "persistent_keepalive_interval" -> "peer.persistent_keepalive"
        else -> null
    }

    /**
     * edit_wireguard.cpp / edit_wireguard_amnezia.cpp bindValidation, for the text the bindings lose: reserved bytes
     * and integers they would turn into 0. WireGuard.validate covers the rest, Amnezia rows included.
     */
    override fun ValidationForm.bindValidation() {
        val intMax = Int.MAX_VALUE.toLong()
        bind("peer.reserved") { WireGuardChecks.wireguardReserved(reservedText(it)) }
        for (key in listOf("mtu", "worker_count", "jc", "jmin", "jmax")) bind(key, Validation.Rules.int(0, intMax))
        for (key in listOf("s1", "s2", "s3", "s4")) bind(key, Validation.Rules.int(0, 65535))
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("peer.port")
        numberInput("mtu", "worker_count", "jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "obfs_obfuscate_bytes")
        passwordSummary("private_key", "peer.pre_shared_key")
        multilineInput("address", "peer.reserved")
        // stored one per line, shown on one
        findPreference<EditTextPreference>("peer.reserved")?.summaryProvider =
            Preference.SummaryProvider<EditTextPreference> { pref ->
                pref.text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
                    .ifEmpty { getString(androidx.preference.R.string.not_set) }
            }

        onSwitch("enable_amnezia") { on -> showAmnezia(this, on) }

        // wg-obfuscator has masking options; wgobfs only a key.
        onMenu("obfs_type") { type ->
            setVisible(type == "wg-obfuscator" || type == "wgobfs", "obfs_key")
            setVisible(type == "wg-obfuscator", "obfs_masking", "obfs_obfuscate_bytes", "obfs_media_ssrc")
        }

        // edit_wireguard.cpp:39-51
        WarpGenerate.bindEditorRow(
            this@WireGuardSettingsActivity, this, WarpClient.TUNNEL_WIREGUARD, R.string.warp_wireguard_profile_name,
        ) { identity ->
            setFieldText("private_key", identity.privateKey)
            setFieldText("peer.public_key", identity.peerPublicKey)
            setFieldText("address", identity.addresses.joinToString("\n"))
            setFieldText("mtu", "1280")
            setFieldText("peer.persistent_keepalive", "30")
            identity.endpointHostPort()?.let { (host, port) ->
                setFieldText("peer.address", host)
                setFieldText("peer.port", port)
            }
            setFieldText("peer.reserved", identity.reserved.joinToString("\n"))
        }

        findPreference<Preference>(KEY_QUIC_SIGNATURE)?.setOnPreferenceClickListener { button ->
            askSignatureDomain(this, button)
            true
        }

        findPreference<Preference>(KEY_AUTO_TUNE)?.setOnPreferenceClickListener { button ->
            autoTuneMasking(this, button)
            true
        }

        findPreference<Preference>(KEY_AWG_TEMPLATES)?.setOnPreferenceClickListener {
            showAwgTemplates(this)
            true
        }

        findPreference<Preference>(KEY_DNS_PRESETS)?.setOnPreferenceClickListener {
            showDnsPresets(this)
            true
        }

        findPreference<Preference>(KEY_WARP_FIND)?.setOnPreferenceClickListener {
            ScannerUi.findWarpEndpoint(this@WireGuardSettingsActivity, warpFinder) { validationOutbound() }
            true
        }
        updateWarpFind(this)
    }

    private fun showAmnezia(screen: PreferenceFragmentCompat, on: Boolean) {
        val amnezia = screen.findPreference<PreferenceCategory>("amneziaCategory") ?: return
        for (i in 0 until amnezia.preferenceCount) {
            val child = amnezia.getPreference(i)
            if (child.key != "enable_amnezia") child.isVisible = on
        }
    }

    private fun currentScreen() = supportFragmentManager.findFragmentById(R.id.settings) as? PreferenceFragmentCompat

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        super.onPreferenceDataStoreChanged(store, key)
        if (key == "peer.public_key" || key == "peer.address") runOnUiThread { currentScreen()?.let { updateWarpFind(it) } }
    }

    // edit_wireguard.cpp updateWarpFind
    private fun updateWarpFind(screen: PreferenceFragmentCompat) {
        val row = screen.findPreference<Preference>(KEY_WARP_FIND) ?: return
        fun text(key: String) = screen.findPreference<EditTextPreference>(key)?.text.orEmpty().trim()
        val warp = ScanProfiles.isWarpPeerKey(text("peer.public_key")) || text("peer.address").endsWith(WARP_HOST_SUFFIX, ignoreCase = true)
        row.isEnabled = warp
        row.setSummary(if (warp) R.string.scan_finder_sum else R.string.scan_finder_sum_not_warp)
    }

    private val warpFinder = registerForActivityResult(WarpFinderActivity.Contract()) { choice ->
        val screen = currentScreen()
        if (choice != null && screen != null) applyWarpEndpoint(screen, choice)
    }

    // edit_wireguard.cpp applyWarpEndpoint
    private fun applyWarpEndpoint(screen: PreferenceFragmentCompat, choice: WarpFinderActivity.Choice) {
        screen.setFieldText("peer.address", choice.entry.cidr)
        if (choice.entry.port > 0) screen.setFieldText("peer.port", choice.entry.port.toString())
        val amnezia = screen.findPreference<TwoStatePreference>("enable_amnezia")
        if (choice.junk && amnezia != null && !amnezia.isChecked) {
            // The rows take the junk as Amnezia Options writes it; the rest of the AmneziaWG set is cleared.
            val junk = WireGuard().also { ScanProfiles.applyWarpJunk(it) }
            for ((key, value) in listOf(
                "jc" to junk.jc, "jmin" to junk.jmin, "jmax" to junk.jmax, "s1" to junk.s1, "s2" to junk.s2, "s3" to junk.s3,
                "s4" to junk.s4,
            )) screen.setFieldText(key, value.toString())
            for ((key, value) in listOf(
                "h1" to junk.h1, "h2" to junk.h2, "h3" to junk.h3, "h4" to junk.h4, "i1" to junk.i1, "i2" to junk.i2,
                "i3" to junk.i3, "i4" to junk.i4, "i5" to junk.i5, "header_protection_key" to junk.header_protection_key,
                "content_padding_addition" to junk.content_padding_addition, "rekey_after_time" to junk.rekey_after_time,
                "rekey_timeout" to junk.rekey_timeout, "reject_after_time" to junk.reject_after_time,
                "keepalive_timeout" to junk.keepalive_timeout, "max_handshake_attempts" to junk.max_handshake_attempts,
            )) screen.setFieldText(key, value)
            screen.findPreference<TwoStatePreference>("random_trailers")?.isChecked = junk.random_trailers
            screen.findPreference<TwoStatePreference>("disable_cookies")?.isChecked = junk.disable_cookies
            amnezia.isChecked = true
            showAmnezia(screen, true)
            form?.refresh()
        }
        if (choice.ownAddress) useOwnEndpoint()
    }

    // edit_wireguard_amnezia.cpp generateSignature
    private fun askSignatureDomain(screen: PreferenceFragmentCompat, button: Preference) {
        val layout = TextInputLayout(this).apply { hint = getString(R.string.amnezia_quic_signature_domain) }
        val input = TextInputEditText(layout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(lastSignatureDomain)
        }
        layout.addView(input)
        val container = FrameLayout(this).apply {
            setPadding(dp2px(20), dp2px(12), dp2px(20), 0)
            addView(layout)
        }
        MobileAlertDialogBuilder(this)
            .setTitle(R.string.amnezia_quic_signature_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val domain = input.text?.toString()?.trim().orEmpty()
                if (domain.isNotEmpty()) {
                    lastSignatureDomain = domain
                    generateSignature(screen, button, domain)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun generateSignature(screen: PreferenceFragmentCompat, button: Preference, domain: String) {
        val idle = button.summary
        button.isEnabled = false
        button.summary = getString(R.string.generating)
        lifecycleScope.launch {
            val raw = try {
                withContext(Dispatchers.IO) { CoreServiceClient.call { it.genQuicSignature(domain) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                null
            }
            button.summary = idle
            button.isEnabled = true
            val result = raw?.let { JsonInput.parseObjectOrNull(it) }
            val packets = result?.array("packets")?.strings().orEmpty()
            val error = if (result == null) getString(R.string.warp_core_unreachable) else result.string("error")
            if (error.isNotEmpty() || packets.isEmpty()) {
                MobileAlertDialogBuilder(this@WireGuardSettingsActivity)
                    .setTitle(R.string.amnezia_quic_signature_failed)
                    .apply { if (error.isNotEmpty()) setMessage(error) }
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return@launch
            }
            // An "Edit as JSON" round trip may have rebuilt the screen meanwhile.
            val target = supportFragmentManager.findFragmentById(R.id.settings) as? PreferenceFragmentCompat ?: screen
            SIGNATURE_FIELDS.forEachIndexed { i, key -> target.setFieldText(key, packets.getOrElse(i) { "" }) }
        }
    }

    private data class AwgPreset(val name: String, val jc: Int, val jmin: Int, val jmax: Int, val packets: List<String>)

    private fun autoTuneMasking(screen: PreferenceFragmentCompat, button: Preference) {
        val base = validationOutbound() as? WireGuard ?: return
        if (base.private_key.isBlank() || base.peer.public_key.isBlank() || base.peer.address.isBlank() || base.peer.port <= 0) {
            MobileAlertDialogBuilder(this)
                .setTitle(ru("Подобрать маскировку AWG"))
                .setMessage(ru("Сначала заполните ключи и адрес сервера в основных настройках WireGuard."))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val idle = button.summary
        button.isEnabled = false
        button.summary = ru("Подготовка пресетов…")
        lifecycleScope.launch {
            val quicPackets = WarpClient.generateCamouflage().getOrDefault(emptyList())
            val presets = buildList {
                if (quicPackets.isNotEmpty()) {
                    add(AwgPreset("QUIC", 4, 40, 70, quicPackets))
                    add(AwgPreset("QUIC+", 6, 50, 150, quicPackets))
                }
                add(AwgPreset("DNS", 4, 40, 80, listOf("<r 2><b 0x01000001000000000000037777770a636c6f7564666c61726503636f6d0000010001>")))
                add(AwgPreset("STUN", 5, 40, 100, listOf("<b 0x000100002112a442><r 12>")))
                add(AwgPreset("Random", 8, 64, 256, emptyList()))
            }
            var winner: Pair<AwgPreset, Int>? = null
            for (preset in presets) {
                button.summary = ru("Проверяю ${preset.name}…")
                val candidate = WireGuard().apply {
                    parseFromJson(base.exportToJson())
                    enable_amnezia = true
                    jc = preset.jc
                    jmin = preset.jmin
                    jmax = preset.jmax
                    i1 = preset.packets.getOrElse(0) { "" }
                    i2 = preset.packets.getOrElse(1) { "" }
                    i3 = preset.packets.getOrElse(2) { "" }
                    i4 = preset.packets.getOrElse(3) { "" }
                    i5 = preset.packets.getOrElse(4) { "" }
                }
                val result = WarpClient.check(candidate, 0L)
                if (result.connected) {
                    winner = preset to result.latency
                    break
                }
            }
            button.summary = idle
            button.isEnabled = true
            val target = supportFragmentManager.findFragmentById(R.id.settings) as? PreferenceFragmentCompat ?: screen
            if (winner != null) {
                val (preset, latency) = winner
                target.setFieldText("jc", preset.jc.toString())
                target.setFieldText("jmin", preset.jmin.toString())
                target.setFieldText("jmax", preset.jmax.toString())
                SIGNATURE_FIELDS.forEachIndexed { i, key -> target.setFieldText(key, preset.packets.getOrElse(i) { "" }) }
                target.findPreference<TwoStatePreference>("enable_amnezia")?.let {
                    it.isChecked = true
                    showAmnezia(target, true)
                }
                form?.refresh()
                MobileAlertDialogBuilder(this@WireGuardSettingsActivity)
                    .setTitle(ru("Подбор маскировки AWG"))
                    .setMessage(ru("Подошёл вариант ${preset.name} ($latency мс). Параметры Jc/Jmin/Jmax и I1–I5 заполнены."))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else {
                MobileAlertDialogBuilder(this@WireGuardSettingsActivity)
                    .setTitle(ru("Подбор маскировки AWG"))
                    .setMessage(ru("Ни один клиентский пресет (QUIC, QUIC+, DNS, STUN, Random) не подключился. Возможно, в сети полностью закрыт UDP – попробуйте WARP MASQUE или другой адрес."))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private data class AwgTemplate(
        val name: String, val jc: Int, val jmin: Int, val jmax: Int, val packets: List<String>,
    )

    private fun loadAwgTemplates(): MutableList<AwgTemplate> = try {
        val raw = DataStore.awgTemplates.trim()
        if (raw.isEmpty()) mutableListOf() else {
            val arr = org.json.JSONArray(raw)
            MutableList(arr.length()) { idx ->
                val obj = arr.getJSONObject(idx)
                val pkts = obj.optJSONArray("packets")?.let { pa -> List(pa.length()) { pa.optString(it) } }.orEmpty()
                AwgTemplate(obj.optString("name"), obj.optInt("jc"), obj.optInt("jmin"), obj.optInt("jmax"), pkts)
            }.filter { it.name.isNotEmpty() }.toMutableList()
        }
    } catch (_: Exception) {
        mutableListOf()
    }

    private fun saveAwgTemplates(list: List<AwgTemplate>) {
        val arr = org.json.JSONArray()
        for (t in list) {
            arr.put(org.json.JSONObject().apply {
                put("name", t.name)
                put("jc", t.jc)
                put("jmin", t.jmin)
                put("jmax", t.jmax)
                put("packets", org.json.JSONArray(t.packets))
            })
        }
        DataStore.awgTemplates = arr.toString()
    }

    private fun showAwgTemplates(screen: PreferenceFragmentCompat) {
        val templates = loadAwgTemplates()
        val items = ArrayList<String>()
        items.add(ru("＋ Сохранить текущие как шаблон…"))
        for (t in templates) items.add("${t.name} (Jc=${t.jc}, ${t.jmin}–${t.jmax})")
        if (templates.isNotEmpty()) items.add(ru("Удалить шаблон…"))
        MobileAlertDialogBuilder(this)
            .setTitle(ru("Шаблоны AWG"))
            .setItems(items.toTypedArray()) { _, idx ->
                when {
                    idx == 0 -> {
                        val input = TextInputEditText(this).apply {
                            setSingleLine()
                            hint = ru("Название шаблона")
                        }
                        val layout = TextInputLayout(this).apply { addView(input) }
                        val pad = dp2px(20)
                        val wrap = FrameLayout(this).apply {
                            setPadding(pad, dp2px(8), pad, 0)
                            addView(layout)
                        }
                        MobileAlertDialogBuilder(this)
                            .setTitle(ru("Сохранить шаблон AWG"))
                            .setView(wrap)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                val title = input.text?.toString()?.trim().orEmpty()
                                if (title.isEmpty()) return@setPositiveButton
                                val cur = currentScreen() ?: screen
                                fun num(k: String) = cur.findPreference<EditTextPreference>(k)?.text?.trim()?.toIntOrNull() ?: 0
                                val pkts = SIGNATURE_FIELDS.map { cur.findPreference<EditTextPreference>(it)?.text?.trim().orEmpty() }
                                val updated = loadAwgTemplates().filterNot { it.name == title }.toMutableList()
                                updated.add(AwgTemplate(title, num("jc"), num("jmin"), num("jmax"), pkts))
                                saveAwgTemplates(updated)
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    templates.isNotEmpty() && idx == items.lastIndex -> {
                        MobileAlertDialogBuilder(this)
                            .setTitle(ru("Удалить шаблон"))
                            .setItems(templates.map { it.name }.toTypedArray()) { _, delIdx ->
                                val updated = loadAwgTemplates().apply { removeAt(delIdx) }
                                saveAwgTemplates(updated)
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    else -> {
                        val t = templates[idx - 1]
                        val cur = currentScreen() ?: screen
                        cur.setFieldText("jc", t.jc.toString())
                        cur.setFieldText("jmin", t.jmin.toString())
                        cur.setFieldText("jmax", t.jmax.toString())
                        SIGNATURE_FIELDS.forEachIndexed { i, key -> cur.setFieldText(key, t.packets.getOrElse(i) { "" }) }
                        cur.findPreference<TwoStatePreference>("enable_amnezia")?.let {
                            it.isChecked = true
                            showAmnezia(cur, true)
                        }
                        form?.refresh()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDnsPresets(screen: PreferenceFragmentCompat) {
        val presets = listOf(
            "Cloudflare (IP)" to "1.1.1.1\n1.0.0.1",
            "Cloudflare (DoH)" to "https://cloudflare-dns.com/dns-query",
            "Google (IP)" to "8.8.8.8\n8.8.4.4",
            "Google (DoH)" to "https://dns.google/dns-query",
            "Quad9 (IP)" to "9.9.9.9\n149.112.112.112",
            "Quad9 (DoH)" to "https://dns.quad9.net/dns-query",
            "AdGuard (IP)" to "94.140.14.14\n94.140.15.15",
            "AdGuard (DoH)" to "https://dns.adguard-dns.com/dns-query",
        )
        MobileAlertDialogBuilder(this)
            .setTitle(ru("Пресеты DNS"))
            .setItems(presets.map { "${it.first} – ${it.second.replace('\n', ' ')}" }.toTypedArray()) { _, idx ->
                (currentScreen() ?: screen).setFieldText("dns", presets[idx].second)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private companion object {
        const val KEY_QUIC_SIGNATURE = "amneziaQuicSignature"
        const val KEY_AUTO_TUNE = "amneziaAutoTune"
        const val KEY_AWG_TEMPLATES = "amneziaTemplates"
        const val KEY_DNS_PRESETS = "dnsPresets"
        const val KEY_WARP_FIND = "warpFind"
        const val WARP_HOST_SUFFIX = ".cloudflareclient.com"
        val SIGNATURE_FIELDS = listOf("i1", "i2", "i3", "i4", "i5")

        // Offered again next time, like the desktop's lastSignatureDomain.
        var lastSignatureDomain = ""
    }

}

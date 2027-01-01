package app.rawline.mobile.ui.profile

import app.rawline.mobile.utils.ru
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.TwoStatePreference
import app.rawline.mobile.R
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.types.Masque
import app.rawline.mobile.ui.ValidationForm
import app.rawline.mobile.ui.scan.ScannerUi
import app.rawline.mobile.ui.scan.WarpFinderActivity
import app.rawline.mobile.ui.warp.WarpClient
import app.rawline.mobile.ui.warp.WarpGenerate
import app.rawline.mobile.ui.warp.setFieldText
import app.rawline.mobile.validation.Validation

/** MASQUE endpoint: the TLS camouflage (no Reality, masque.cpp strips it) and QUIC blocks; the rest through Raw JSON. */
class MasqueSettingsActivity : BindingSettingsActivity<Masque>() {

    override fun createEntity() = Masque()
    override val preferencesResource = R.xml.masque_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("private_key")
        pbm.text("peer_public_key")
        pbm.text("address")
        pbm.int("mtu")
        pbm.int("http_version")
        pbm.bool("disable_version_fallback")
        pbm.bool("detour_handshake_only")
        pbm.text("handshake_region")
        TlsBlock.bind(pbm)
        QuicBlock.bind(pbm)
        DialBlock.bindQuicOpener(pbm)
    }

    // edit_masque.cpp: comma-separated addresses are accepted too, and bare ones are saved with /32 or /128
    override fun Masque.serialize() {
        pbm.fromCacheAll(this)
        address = Masque.hostPrefixed(address.flatMap { it.replace(" ", "").split(',') })
    }

    override fun ValidationForm.bindValidation() {
        bind("mtu", Validation.Rules.int(0, Int.MAX_VALUE.toLong()))
    }

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        numberInput("mtu")
        passwordSummary("private_key")
        multilineInput("address")
        findPreference<ListPreference>("handshake_region")?.apply {
            val regions = listOf(
                "" to "Выкл.",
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
            entries = regions.map { ru(it.second) }.toTypedArray()
            entryValues = regions.map { it.first }.toTypedArray()
        }
        TlsBlock.setup(this, mustTls = true)
        QuicBlock.setup(this)

        // EditMasque::applyWarpIdentity (edit_masque.cpp:92-111)
        WarpGenerate.bindEditorRow(
            this@MasqueSettingsActivity, this, WarpClient.TUNNEL_MASQUE, R.string.warp_masque_profile_name,
        ) { identity ->
            setFieldText("private_key", identity.privateKey)
            setFieldText("peer_public_key", identity.peerPublicKey)
            setFieldText("address", identity.addresses.joinToString("\n"))
            setFieldText("mtu", "1280")
            identity.endpointHostPort()?.let { (host, port) ->
                setFieldText("server", host)
                setFieldText("serverPort", port)
            }
        }

        findPreference<Preference>("warpFind")?.setOnPreferenceClickListener {
            ScannerUi.findWarpEndpoint(this@MasqueSettingsActivity, warpFinder) { validationOutbound() }
            true
        }
    }

    private val warpFinder = registerForActivityResult(WarpFinderActivity.Contract()) { choice ->
        val screen = supportFragmentManager.findFragmentById(R.id.settings) as? PreferenceFragmentCompat
        if (choice != null && screen != null) applyWarpEndpoint(screen, choice)
    }

    // edit_masque.cpp applyWarpEndpoint
    private fun applyWarpEndpoint(screen: PreferenceFragmentCompat, choice: WarpFinderActivity.Choice) {
        fun text(key: String) = screen.findPreference<EditTextPreference>(key)?.text.orEmpty().trim()
        val previous = text("server").removeSurrounding("[", "]")
        // The search kept the old host name as SNI; an empty SNI would become the new address.
        if (previous.isNotEmpty() && !Hosts.isIpAddress(previous) && text("tls.server_name").isEmpty()) {
            screen.setFieldText("tls.server_name", previous)
        }
        screen.setFieldText("server", choice.entry.cidr)
        screen.setFieldText("serverPort", (if (choice.entry.port > 0) choice.entry.port else DEFAULT_PORT).toString())
        val version = screen.findPreference<ListPreference>("http_version")
        val noFallback = screen.findPreference<TwoStatePreference>("disable_version_fallback")
        // HTTP/3 only becomes HTTP/3 with the HTTP/2 fallback the search needed.
        if (choice.http2 && version != null && noFallback != null && version.value != "2" && noFallback.isChecked) {
            version.value = "0"
            noFallback.isChecked = false
        }
        if (choice.ownAddress) useOwnEndpoint()
    }

    private companion object {
        const val DEFAULT_PORT = 443
    }

}

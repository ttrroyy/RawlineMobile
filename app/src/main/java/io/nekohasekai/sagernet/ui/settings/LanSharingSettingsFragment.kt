package app.rawline.mobile.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.utils.ru
import app.rawline.mobile.widget.QRCodeDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface

object LanSharingSettings {
    private var cachedAddresses: String? = null
    fun bind(fragment: androidx.preference.PreferenceFragmentCompat) {
        fragment.findPreference<Preference>("sharingAddresses")!!.summary =
            cachedAddresses ?: fragment.getString(R.string.lan_sharing_loading)
        fragment.findPreference<Preference>("sharingAddresses")!!.setOnPreferenceClickListener {
            SagerNet.trySetPrimaryClip(it.summary?.toString().orEmpty()); true
        }
        fragment.findPreference<Preference>("sharingQr")?.apply {
            title = ru("Поделиться VPN по QR-коду")
            summary = ru("Быстрое подключение другого устройства без ввода пароля")
            setOnPreferenceClickListener {
                showShareQr(fragment)
                true
            }
        }
        fragment.findPreference<SwitchPreference>(SettingsRegistry.LAN_SHARING_AUTO_OFF.key)?.apply {
            title = ru("Выключать без устройств")
            summary = ru("Раздача выключится сама через 10 минут, если никто не подключён")
        }
        fragment.findPreference<Preference>("sharingHotspot")!!.setOnPreferenceClickListener {
            runCatching { fragment.startActivity(Intent("android.settings.TETHER_SETTINGS")) }
                .onFailure { fragment.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
            true
        }
    }
    private fun showShareQr(fragment: androidx.preference.PreferenceFragmentCompat) {
        val ctx = fragment.requireContext()
        val switch = fragment.findPreference<SwitchPreference>(SettingsRegistry.LAN_SHARING_ENABLED.key)
        if (!DataStore.lanSharingEnabled) {
            switch?.isChecked = true
            // The switch's own listener opens the port in proxy mode as well and unlocks the login fields.
            switch?.onPreferenceChangeListener?.onPreferenceChange(switch, true)
            DataStore.lanSharingEnabled = true
            if (DataStore.serviceState.started) SagerNet.reloadService()
        }
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val networks = withContext(Dispatchers.IO) { addresses() }
            if (!fragment.isAdded) return@launch
            when (networks.size) {
                0 -> Toast.makeText(ctx, fragment.getString(R.string.lan_sharing_no_address), Toast.LENGTH_LONG).show()
                1 -> showQr(fragment, networks.single())
                // Wi-Fi and the phone's own hotspot are different networks: the other device is in one of them.
                else -> com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                    .setTitle(ru("К какой сети подключится другое устройство"))
                    .setItems(networks.toTypedArray()) { _, which -> showQr(fragment, networks[which]) }
                    .show()
            }
        }
    }
    private fun showQr(fragment: androidx.preference.PreferenceFragmentCompat, ip: String) {
        if (!DataStore.serviceState.started) {
            Toast.makeText(fragment.requireContext(), ru("Сейчас VPN выключен. Запустите сервер, иначе устройство не подключится."), Toast.LENGTH_LONG).show()
        }
        val port = DataStore.inboundSocksPort
        // As the generator sets it up: in VPN mode always with a login, in proxy mode by the switch.
        val creds = if (DataStore.captureMode || DataStore.inboundAuth) {
            "${Uri.encode(DataStore.inboundUser)}:${Uri.encode(DataStore.inboundPass)}@"
        } else ""
        val label = Uri.encode(Build.MODEL?.takeIf { it.isNotBlank() } ?: "Rawline")
        QRCodeDialog("socks5://$creds$ip:$port#$label", ru("Раздать VPN · $ip:$port")).show(fragment.parentFragmentManager, "lan-share-qr")
    }
    private fun addresses(): List<String> = runCatching { NetworkInterface.getNetworkInterfaces().toList().filter {
        it.isUp && !it.isLoopback && listOf("tun","wg","rmnet","ccmni","pdp").none { prefix -> it.name.startsWith(prefix) }
    }.flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
        .filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }.distinct() }.getOrDefault(emptyList())
    fun refresh(fragment: androidx.preference.PreferenceFragmentCompat) =
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            // Sharing may have turned itself off since this screen was drawn.
            fragment.findPreference<SwitchPreference>(SettingsRegistry.LAN_SHARING_ENABLED.key)?.let {
                if(it.isChecked!=DataStore.lanSharingEnabled) it.isChecked=DataStore.lanSharingEnabled
            }
            val addresses=withContext(Dispatchers.IO) { addresses() }
            val summary=addresses.joinToString("\n").ifEmpty { fragment.getString(R.string.lan_sharing_no_address) }
            cachedAddresses=summary
            fragment.findPreference<Preference>("sharingAddresses")?.let { preference ->
                if(preference.summary?.toString()!=summary) preference.summary=summary
            }
        }
}

/** Compatibility for a beta 1 screen restored by Android after an update. */
@androidx.annotation.Keep
class LanSharingSettingsFragment : TunSettingsFragment()

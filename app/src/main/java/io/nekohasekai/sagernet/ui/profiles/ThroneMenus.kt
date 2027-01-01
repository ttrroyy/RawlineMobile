package app.rawline.mobile.ui.profiles

import android.content.Intent
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.MenuCompat
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.BuildConfig
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.group.SubscriptionClient
import app.rawline.mobile.ktx.snackbar
import app.rawline.mobile.route.RouteSource
import app.rawline.mobile.ui.ConfigurationFragment
import app.rawline.mobile.ui.CurrentConnectionsFragment
import app.rawline.mobile.ui.MainActivity
import app.rawline.mobile.ui.ProviderRoutingActivity
import app.rawline.mobile.ui.SubscriptionEditorActivity
import app.rawline.mobile.ui.route.RouteQuickSwitch
import app.rawline.mobile.ui.settings.RoutingSettingsFragment
import app.rawline.mobile.ui.settings.ServiceModes
import app.rawline.mobile.ui.settings.XrayGeoSettingsFragment
import app.rawline.mobile.update.UpdateActivity
import app.rawline.mobile.update.UpdateDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What Rawline's home screen offers beside the servers, reached from the Throne theme's menus. */
internal class ThroneMenus(private val host: ConfigurationFragment) {

    private val main get() = host.activity as? MainActivity

    fun prepare(menu: Menu) {
        val offered = UpdateDiscovery.available.value?.takeIf { DataStore.updateCheckAuto }
        menu.findItem(R.id.action_rawline_updates)?.title = if (offered == null) host.getString(R.string.qmobile_updates)
        else host.getString(R.string.update_home_banner, offered.versionName)
    }

    fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_add_group -> host.startActivity(Intent(host.requireContext(), SubscriptionEditorActivity::class.java))
            R.id.action_rawline_mode -> modes()
            R.id.action_rawline_route -> routing()
            R.id.action_rawline_connections -> main?.displayFragment(CurrentConnectionsFragment())
            R.id.action_rawline_update_all -> host.launchIo {
                GroupRepo.all().filter { it.isSubscription }.forEach { SubscriptionClient.refreshGroup(it.id, false) }
            }
            R.id.action_rawline_updates -> updates()
            R.id.action_rawline_copy_json -> copyJson()
            else -> return false
        }
        return true
    }

    private fun popup(): PopupMenu? = host.toolbar?.let { PopupMenu(host.requireContext(), it, Gravity.END) }

    private fun modes() {
        val popup = popup() ?: return
        for ((mode, label) in ServiceModes.offered()) popup.menu.add(label).apply {
            isCheckable = true
            isChecked = DataStore.serviceMode == mode
            setOnMenuItemClickListener {
                val context = host.requireContext()
                host.viewLifecycleOwner.lifecycleScope.launch { ServiceModes.change(context, mode) }
                true
            }
        }
        popup.show()
    }

    /** The provider's routing, the client's profiles, WARP and the ad blocking, as on the home screen. */
    private fun routing() {
        val scope = host.viewLifecycleOwner.lifecycleScope
        scope.launch {
            val gid = host.currentGroupId
            val (routes, source) = withContext(Dispatchers.IO) {
                RouteManager.usable() to runCatching { RouteSource.of(GroupRepo.get(gid)) }.getOrNull()
            }
            if (!host.isAdded) return@launch
            val popup = popup() ?: return@launch
            val locked = source?.providerLocked == true
            source?.provider?.let { provider ->
                popup.menu.add(0, Menu.NONE, Menu.NONE, provider).apply {
                    isCheckable = true
                    isChecked = locked
                    setOnMenuItemClickListener {
                        if (locked) {
                            host.startActivity(Intent(host.requireContext(), ProviderRoutingActivity::class.java).putExtra("groupId", gid))
                        } else scope.launch {
                            RouteQuickSwitch.useProvider(gid)
                            host.snackbar(host.getString(R.string.qmobile_route_label_provider, provider)).show()
                        }
                        true
                    }
                }
            }
            for (route in routes) popup.menu.add(1, Menu.NONE, Menu.NONE, route.name).apply {
                isCheckable = true
                isChecked = !locked && route.id == DataStore.currentRouteId
                setOnMenuItemClickListener {
                    scope.launch {
                        val kept = if (locked) RouteQuickSwitch.leaveProvider(gid, route.id) else RouteQuickSwitch.switchTo(route.id)
                        host.snackbar(RouteQuickSwitch.switchedMessage(host, route.name, kept)).show()
                    }
                    true
                }
            }
            MenuCompat.setGroupDividerEnabled(popup.menu, true)
            popup.menu.add(2, Menu.NONE, Menu.NONE, R.string.warp_enable).apply {
                isCheckable = true
                isChecked = DataStore.enableWarp
                setOnMenuItemClickListener {
                    RouteQuickSwitch.setWarpEnabled(host, !isChecked)
                    true
                }
            }
            popup.menu.add(2, Menu.NONE, Menu.NONE, R.string.qmobile_enable_adblock).apply {
                isCheckable = true
                isChecked = DataStore.adblockEnable
                setOnMenuItemClickListener {
                    DataStore.adblockEnable = !isChecked
                    if (DataStore.serviceState.started) SagerNet.reloadService()
                    true
                }
            }
            popup.menu.add(3, Menu.NONE, Menu.NONE, R.string.settings).setOnMenuItemClickListener {
                main?.openSettingsScreen(RoutingSettingsFragment::class.java.name, host.getString(R.string.settings_routing))
                true
            }
            popup.menu.add(3, Menu.NONE, Menu.NONE, R.string.xray_geo_download_title).setOnMenuItemClickListener {
                main?.openSettingsScreen(XrayGeoSettingsFragment::class.java.name, host.getString(R.string.xray_geo_download_title))
                true
            }
            popup.show()
        }
    }

    private fun updates() {
        val popup = popup() ?: return
        popup.menu.add(R.string.allow_beta_update).apply {
            isCheckable = true
            isChecked = DataStore.allowBetaUpdate
            setOnMenuItemClickListener { DataStore.allowBetaUpdate = !isChecked; UpdateDiscovery.refresh(); true }
        }
        popup.menu.add(R.string.update_home_auto).apply {
            isCheckable = true
            isChecked = DataStore.updateCheckAuto
            setOnMenuItemClickListener { DataStore.updateCheckAuto = !isChecked; UpdateDiscovery.refresh(); true }
        }
        val offered = UpdateDiscovery.available.value?.takeIf { DataStore.updateCheckAuto }
        popup.menu.add(if (offered == null) host.getString(R.string.update_check) else host.getString(R.string.update_home_banner, offered.versionName))
            .setOnMenuItemClickListener { UpdateActivity.start(host.requireContext(), offered); true }
        popup.menu.add(host.getString(R.string.update_current_version, BuildConfig.VERSION_NAME)).isEnabled = false
        popup.show()
    }

    private fun copyJson() {
        host.viewLifecycleOwner.lifecycleScope.launch {
            val json = withContext(Dispatchers.IO) {
                org.json.JSONArray().apply {
                    SagerDatabase.proxyDao.getAll().forEach { put(org.json.JSONObject(it.outbound.exportToJson().toCompact())) }
                }.toString(2)
            }
            SagerNet.trySetPrimaryClip(json)
        }
    }
}

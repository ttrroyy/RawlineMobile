package app.rawline.mobile.ui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.RemoteException
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.activity.addCallback
import androidx.annotation.IdRes
import androidx.core.view.ViewCompat
import androidx.core.view.updatePaddingRelative
import androidx.core.view.WindowCompat
import androidx.preference.PreferenceDataStore
import app.rawline.mobile.ui.MobileAlertDialogBuilder as MobileAlertDialogBuilder
import com.google.android.material.navigation.NavigationView
import com.google.android.material.snackbar.Snackbar
import app.rawline.mobile.BuildConfig
import app.rawline.mobile.Key
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.aidl.ISagerNetService
import app.rawline.mobile.aidl.SpeedDisplayData
import app.rawline.mobile.aidl.TrafficDataBatch
import app.rawline.mobile.bg.BaseService
import app.rawline.mobile.bg.SagerConnection
import app.rawline.mobile.bg.test.TestSpec
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.preference.OnPreferenceDataStoreChangeListener
import app.rawline.mobile.database.backup.BackupEntry
import app.rawline.mobile.databinding.LayoutMainBinding
import app.rawline.mobile.databinding.LayoutThroneConnectionBinding
import app.rawline.mobile.ktx.alert
import app.rawline.mobile.ktx.closeNavigation
import app.rawline.mobile.ktx.openNavigation
import app.rawline.mobile.ktx.isPreview
import app.rawline.mobile.ktx.launchCustomTab
import app.rawline.mobile.ktx.onMainDispatcher
import app.rawline.mobile.database.SettingsMapper
import app.rawline.mobile.outbound.`import`.ProfileImport
import app.rawline.mobile.ui.route.RouteImports
import app.rawline.mobile.ui.settings.DnsSettingsFragment
import app.rawline.mobile.ui.settings.XrayGeoSettingsFragment
import app.rawline.mobile.ui.test.TestSessionClient
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.ktx.runOnDefaultDispatcher
import app.rawline.mobile.ui.MessageStore
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.utils.AppShortcuts
import app.rawline.mobile.utils.PlatformNotifications
import app.rawline.mobile.utils.Theme
import app.rawline.mobile.utils.WifiStateAccess
import app.rawline.mobile.widget.applyInsetMargin
import app.rawline.mobile.widget.bars
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.drawerlayout.widget.DrawerLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ThemedActivity(),
    SagerConnection.Callback,
    OnPreferenceDataStoreChangeListener,
    NavigationView.OnNavigationItemSelectedListener {

    companion object {
        /** Texts to import (the QR scanner): URLs and deep links one by one, the rest as one import. */
        const val EXTRA_IMPORT_TEXTS = "importTexts"
    }

    lateinit var binding: LayoutMainBinding
    lateinit var navigation: NavigationView

    /** The Throne theme this screen was built with; a switch recreates it. */
    private val throne = MobileStyle.throne
    private var throneBar: LayoutThroneConnectionBinding? = null
    private var connectionPanel: ConnectionPanel? = null

    /** The Throne theme's connection bar, null in the other themes. */
    val connectionBar get() = throneBar?.connection
    private var currentMainFragment: ToolbarFragment? = null
    internal var modeSwitch = MobileModeSwitch()
        private set
    private var modeSwitchForeground = false

    private fun finishModeSwitch(state: BaseService.State) {
        if (!modeSwitchForeground) return
        val mode = modeSwitch.takeAfterStop(state) ?: return
        app.rawline.mobile.ui.settings.ServiceModes.store(this, mode)
        app.rawline.mobile.ui.test.TestSessionClient.stop()
        startFromUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingServiceMode", modeSwitch.pendingMode)
        outState.putLong("wireGuardExportProfile", wireGuardExportProfile)
    }

    private var wireGuardExportProfile = 0L
    private val wireGuardDocument = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val id = wireGuardExportProfile
        wireGuardExportProfile = 0L
        if (uri == null || id == 0L) return@registerForActivityResult
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val profile = app.rawline.mobile.database.SagerDatabase.proxyDao.getById(id)
                    val config = (profile?.outbound as? app.rawline.mobile.outbound.types.WireGuard)?.exportWireGuardConf()
                    checkNotNull(config)
                    checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(config) }
                }.isSuccess
            }
            snackbar(if (saved) R.string.action_export_msg else R.string.wireguard_export_failed).show()
        }
    }

    fun exportWireGuard(profileId: Long, isAmnezia: Boolean = false) {
        if (wireGuardExportProfile != 0L) return
        wireGuardExportProfile = profileId
        try {
            wireGuardDocument.launch(if (isAmnezia) "amneziawg.conf" else "wireguard.conf")
        } catch (_: ActivityNotFoundException) {
            wireGuardExportProfile = 0L
            snackbar(R.string.wireguard_export_failed).show()
        }
    }

    override fun onPause() {
        modeSwitchForeground = false
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LauncherIcon.sync(this)
        wireGuardExportProfile = savedInstanceState?.getLong("wireGuardExportProfile") ?: 0L
        modeSwitch = MobileModeSwitch(savedInstanceState?.getString("pendingServiceMode"))
        captchaController=MobileCaptchaController(this)
        MessageStore.setCurrentActivity(this)
        // Update discovery while the app is on screen; the 15-minute interval decides when a request is sent.
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                app.rawline.mobile.update.UpdateDiscovery.refresh(opened = true)
                while (true) {
                    kotlinx.coroutines.delay(60_000)
                    app.rawline.mobile.update.UpdateDiscovery.refresh()
                }
            }
        }
        val animateInitialControls = savedInstanceState == null

        binding = LayoutMainBinding.inflate(layoutInflater)
        navigation = binding.navView
        navigation.itemIconTintList = null
        navigation.setNavigationItemSelectedListener(this)
        if (throne) {
            setUpThroneBar()
        } else {
            // The home screen has its own menus: the side menu stays closed.
            binding.drawerLayout.closeDrawers()
            binding.drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)
            navigation.visibility = View.GONE
        }
        supportFragmentManager.addOnBackStackChangedListener {
            currentMainFragment = supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment
        }
        // NavigationView pads its header and menu itself (top/bottom); its side follows side bars and cutouts.
        ViewCompat.setOnApplyWindowInsetsListener(binding.drawerLayout) { _, insets ->
            val bars = insets.bars()
            val rtl = navigation.layoutDirection == View.LAYOUT_DIRECTION_RTL
            navigation.updatePaddingRelative(start = if (rtl) bars.right else bars.left)
            insets
        }
        // The drawer's surface runs under the status bar: the icons follow it while the drawer is mostly open.
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            private var overDrawer = false
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                if ((slideOffset > 0.5f) == overDrawer) return
                overDrawer = !overDrawer
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars =
                    if (overDrawer) !Theme.usingNightMode() else lightStatusBar
            }
        })

        if (!throne) FirstFrame.animate(supportFragmentManager)
        val restored = supportFragmentManager.findFragmentById(R.id.fragment_holder)
        // Each theme has a home of its own: the other one's must not come back from the saved state.
        val foreignHome = if (throne) restored is MobileHomeFragment || supportFragmentManager.backStackEntryCount > 0 else restored is ConfigurationFragment
        if (foreignHome) supportFragmentManager.popBackStackImmediate(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
        if (throne && foreignHome && restored is SettingsFragment) {
            displayFragmentWithId(R.id.nav_settings)
        } else if (savedInstanceState == null || restored == null || foreignHome) {
            displayFragmentWithId(homeId)
        } else {
            currentMainFragment = restored as? ToolbarFragment
        }
        onBackPressedDispatcher.addCallback {
            val settings = supportFragmentManager.findFragmentById(R.id.fragment_holder) as? SettingsFragment
            if (throne && binding.drawerLayout.isDrawerOpen(androidx.core.view.GravityCompat.START)) {
                binding.drawerLayout.closeNavigation()
            } else if (settings != null && settings.childFragmentManager.backStackEntryCount > 0) {
                settings.childFragmentManager.popBackStack()
            } else if(supportFragmentManager.backStackEntryCount>0) {
                supportFragmentManager.popBackStack()
            } else if (binding.drawerLayout.isDrawerOpen(androidx.core.view.GravityCompat.START)) {
                binding.drawerLayout.closeDrawers()
            } else if (isHome(supportFragmentManager.findFragmentById(R.id.fragment_holder))) {
                moveTaskToBack(true)
            } else {
                displayFragmentWithId(homeId)
            }
        }

        setContentView(binding.root)
        currentMainFragment =
            supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment
                ?: currentMainFragment
        if (!animateInitialControls) {
            syncMainControls(animate = false)
        }
        changeState(
            BaseService.State.Idle,
            animate = false,
            animateControls = animateInitialControls,
        )
        connection.connect(this, this)
        OpenConnectAuthDialog(this).start()
        DataStore.configurationStore.registerChangeListener(this)

        if (savedInstanceState == null) intent?.let(::handleImportIntent)
        SubscriptionReportDialog.observe(this)
        SubscriptionStartup.run(this)

        refreshNavMenu(DataStore.apiDashboardEnabled)

        if (savedInstanceState == null) {
            firstStart.start()
            if (intent?.getBooleanExtra(PlatformNotifications.EXTRA_WIFI_PERMISSION, false) == true) wifiFlow.run()
        }
        runOnDefaultDispatcher { AppShortcuts.publish(applicationContext) }

        if (isPreview && DataStore.previewHintDismissedVersion != BuildConfig.VERSION_NAME) {
            MobileAlertDialogBuilder(this)
                .setTitle(BuildConfig.VERSION_NAME)
                .setMessage(R.string.preview_version_hint)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.preview_hint_dont_show_again) { _, _ ->
                    DataStore.previewHintDismissedVersion = BuildConfig.VERSION_NAME
                }
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        modeSwitchForeground = true
        // Some launchers pause the activity while the notification shade is open.
        // Reconcile missed callbacks before acting on a pending mode change.
        val current = try {
            connection.service?.let { BaseService.State.values().getOrNull(it.state) }
        } catch (_: RemoteException) { null }
        if (current != null && current != BaseService.State.Idle && current != DataStore.serviceState) {
            changeState(current)
        } else {
            finishModeSwitch(DataStore.serviceState)
        }
        MessageStore.setCurrentActivity(this)
        DataStore.serviceError.takeIf { it.isNotEmpty() }?.let(::showServiceError)

        if (DataStore.hideFromRecentApps) {
            applyHideFromRecentApps(DataStore.hideFromRecentApps)
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        val restoredFragment =
            supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment
        if (restoredFragment != null && restoredFragment !== currentMainFragment) {
            currentMainFragment = restoredFragment
            syncMainControls(
                fragment = restoredFragment,
                animate = false,
            )
        }
    }

    fun applyHideFromRecentApps(hide: Boolean) {
        try {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val tasks = activityManager.appTasks
            if (tasks.isNotEmpty()) {
                val task = tasks[0]
                task.setExcludeFromRecents(hide)
            }
        } catch (e: Exception) {
            Logs.w("Failed to set excludeFromRecents: ${e.message}")
        }
    }

    /** The dashboard item follows the sing-box API (core_box_api_port), which serves the dashboard. */
    fun refreshNavMenu(dashboard: Boolean) {
        if (::navigation.isInitialized) {
            navigation.menu.findItem(R.id.nav_traffic)?.isVisible = dashboard
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        if (intent.getBooleanExtra(PlatformNotifications.EXTRA_WIFI_PERMISSION, false)) {
            wifiFlow.run()
            return
        }

        handleImportIntent(intent)
    }

    /** VIEW links and files, SEND streams and texts, and the texts of the QR scanner ([EXTRA_IMPORT_TEXTS]). */
    private fun handleImportIntent(intent: Intent) {
        intent.getStringArrayListExtra(EXTRA_IMPORT_TEXTS)?.let {
            SubscribeFlows.importTexts(this, it)
            return
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> openLink(intent.data ?: return)
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (stream != null) {
                    openFile(stream)
                } else {
                    intent.getStringExtra(Intent.EXTRA_TEXT)?.let { SubscribeFlows.importText(this, it) }
                }
            }
        }
    }

    /**
     * Files go to the backup restore or the text import; subscription links show the Groups screen and ask; route and
     * other rawline:// commands follow the desktop's deep links; profile links are confirmed before the import.
     */
    private fun openLink(uri: Uri) {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "content" || scheme == "file") return openFile(uri)
        val link = uri.toString()
        if (SubscribeFlows.subscribeLink(link) != null) displayFragmentWithId(homeId)
        if (scheme == "mrttsub" || scheme == "happ" || scheme == "incy" || scheme == "http" || scheme == "https" || scheme == "clash" || (scheme == "rawline" || scheme == "throne") && !uri.host.equals("add", ignoreCase = true)) {
            SubscribeFlows.importText(this, link)
        } else {
            runOnDefaultDispatcher { importProfile(uri) }
        }
    }

    private fun openFile(uri: Uri) {
        // Sniffing the backup magic may read a cloud file over the network.
        runOnDefaultDispatcher {
            if (!BackupEntry.open(this@MainActivity, uri)) SubscribeFlows.importUri(this@MainActivity, uri)
        }
    }

    /** rawline://route and rawline://remoteroute links (deep link, QR code, clipboard); the Routes screen shows the result. */
    fun importRouteLink(text: String) {
        RouteImports.importLink(this, text) { displayFragmentWithId(R.id.nav_route) }
    }

    /** Opens one settings sub-screen, e.g. Settings вЂє Routing, with the settings root below it. */
    fun openSettingsScreen(fragmentClass: String, title: CharSequence) {
        val settings = supportFragmentManager.findFragmentById(R.id.fragment_holder) as? SettingsFragment
        if (settings != null) settings.openScreen(fragmentClass, title)
        else displayFragment(SettingsFragment.forScreen(fragmentClass, title))
        navigation.menu.findItem(R.id.nav_settings).isChecked = true
    }

    fun urlTest(): Int {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.urlTest()
    }

    /** A profile link opened from outside: confirmed, then imported into the current group. */
    suspend fun importProfile(uri: Uri) {
        val link = uri.toString()
        val result = try {
            ProfileImport.parse(link, SettingsMapper.xrayVlessPreference(), SettingsMapper.buildContext(), DataStore.subSplitBalancers)
        } catch (e: Exception) {
            onMainDispatcher {
                alert(e.readableMessage).show()
            }
            return
        }
        for (message in result.messages) Logs.w(message)
        val profile = result.outbounds.firstOrNull()
        if (profile == null) {
            val report = result.report()
            onMainDispatcher {
                if (report.hasProblems()) {
                    SubscriptionReportDialog.show(this@MainActivity, getString(R.string.validation_import_title), report.text())
                } else {
                    alert(getString(R.string.no_proxies_found)).show()
                }
            }
            return
        }

        onMainDispatcher {
            MobileAlertDialogBuilder(this@MainActivity).setTitle(R.string.profile_import)
                .setMessage(getString(R.string.profile_import_message, profile.displayName()))
                .setPositiveButton(R.string.yes) { _, _ ->
                    displayFragmentWithId(homeId)
                    SubscribeFlows.importText(this@MainActivity, link)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        if (item.isChecked && standsInDrawer(currentMainFragment)) binding.drawerLayout.closeNavigation() else {
            return displayFragmentWithId(item.itemId)
        }
        return true
    }


    val homeId get() = if (throne) R.id.nav_configuration else R.id.nav_mobile_home
    private fun isHome(fragment: Any?) = if (throne) fragment is ConfigurationFragment else fragment is MobileHomeFragment

    /** The Throne theme's drawer lists [fragment]: it gets the menu button, a screen opened from another one the back arrow. */
    fun standsInDrawer(fragment: Any?) = fragment is ConfigurationFragment || fragment is GroupFragment || fragment is RouteFragment ||
        fragment is SettingsFragment || fragment is LogcatFragment || fragment is LiveGraphsFragment || fragment is DashboardFragment ||
        fragment is ToolsFragment || fragment is AboutFragment

    private fun setUpThroneBar() {
        val views = LayoutThroneConnectionBinding.inflate(layoutInflater, binding.coordinator)
        throneBar = views
        views.connection.apply {
            applyInsetMargin(bottom = true, horizontal = true)
            urlTest = ::urlTest
            report = { snackbar(it).show() }
            button.setOnClickListener { toggleService() }
            body.setOnClickListener {
                if (DataStore.serviceState.connected) connectionPanel?.toggle() else profilesScreen()?.showActiveProfile()
            }
        }
        connectionPanel = ConnectionPanel(this, views, ::onPanelAction)
    }

    private fun profilesScreen() = supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ConfigurationFragment

    private fun onPanelAction(action: View) {
        when (action.id) {
            R.id.connection_go_to_running -> profilesScreen()?.showRunningProfile()
            R.id.connection_live_graphs -> displayFragmentWithId(R.id.nav_live_graphs)
            R.id.connection_test_speed ->
                if (!TestSessionClient.startCurrent(TestSpec.KIND_SPEED)) snackbar(R.string.profiles_test_busy).show()
            R.id.connection_test_services ->
                if (!TestSessionClient.startCurrent(TestSpec.KIND_SERVICE)) snackbar(R.string.profiles_test_busy).show()
        }
    }

    @SuppressLint("CommitTransaction")
    fun displayFragment(fragment: ToolbarFragment) {
        if (throne) {
            currentMainFragment = fragment
            supportFragmentManager.beginTransaction().replace(R.id.fragment_holder, fragment).commitAllowingStateLoss()
            binding.drawerLayout.closeNavigation()
            syncMainControls(fragment, animate = true)
            return
        }
        if (fragment is MobileHomeFragment) {
            supportFragmentManager.popBackStackImmediate(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
            val home = supportFragmentManager.findFragmentById(R.id.fragment_holder) as? MobileHomeFragment
            if (home != null && !home.isHidden) {
                // Replacing the same screen animates two copies of the live connection controls at once.
                currentMainFragment = home
                binding.drawerLayout.closeDrawers()
                syncMainControls(home, animate = false)
                home.refresh()
                return
            }
        }
        supportFragmentManager.findFragmentById(R.id.fragment_holder)?.let {
            if (FirstFrame.isOpening(it) && it.javaClass == fragment.javaClass) return binding.drawerLayout.closeDrawers()
        }
        currentMainFragment = fragment
        val transaction=supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .setCustomAnimations(R.anim.settings_enter, R.anim.settings_exit, R.anim.settings_pop_enter, R.anim.settings_pop_exit)
        val previous = supportFragmentManager.findFragmentById(R.id.fragment_holder)
        if (previous is MobileHomeFragment && fragment !is MobileHomeFragment) {
            transaction.hide(previous)
                .setMaxLifecycle(previous, androidx.lifecycle.Lifecycle.State.STARTED)
                .add(R.id.fragment_holder, fragment)
        } else {
            transaction.replace(R.id.fragment_holder, fragment)
        }
        if(fragment !is MobileHomeFragment && supportFragmentManager.findFragmentById(R.id.fragment_holder)!=null) transaction.addToBackStack(null)
        transaction.commitAllowingStateLoss()
        binding.drawerLayout.closeDrawers()
        syncMainControls(fragment, animate = true)
    }

    private fun syncMainControls(
        fragment: Any? = currentMainFragment
            ?: supportFragmentManager.findFragmentById(R.id.fragment_holder),
        animate: Boolean,
    ) {
        val bar = connectionBar ?: return
        val show = fragment is ConfigurationFragment
        bar.setShown(show, animate)
        // a start error shown on another screen sits at the bottom, where the bar now comes back
        if (show) errorBar?.takeIf { it.isShown && it.anchorView == null }?.anchorAbove(bar) else connectionPanel?.close()
    }

    private fun refreshConfigurationProfileState() {
        val fragment = currentMainFragment
            ?: supportFragmentManager.findFragmentById(R.id.fragment_holder)
        (fragment as? ConfigurationFragment)?.refreshProfileState()
    }

    fun displayFragmentWithId(@IdRes id: Int): Boolean {
        when (id) {
            R.id.nav_mobile_home, R.id.nav_configuration -> displayFragment(if (throne) ConfigurationFragment() else MobileHomeFragment())

            R.id.nav_group -> displayFragment(GroupFragment())
            R.id.nav_route -> displayFragment(RouteFragment())
            R.id.nav_settings -> displayFragment(SettingsFragment())
            R.id.nav_traffic -> displayFragment(DashboardFragment())
            R.id.nav_tools -> displayFragment(ToolsFragment())
            R.id.nav_logcat -> displayFragment(LogcatFragment())
            R.id.nav_live_graphs -> displayFragment(LiveGraphsFragment())
            R.id.nav_faq -> {
                launchCustomTab("https://throneproj.github.io")
                return false
            }

            R.id.nav_about -> displayFragment(AboutFragment())

            else -> return false
        }
        navigation.menu.findItem(if (throne && id == R.id.nav_mobile_home) R.id.nav_configuration else id)?.isChecked = true
        return true
    }

    private fun changeState(
        state: BaseService.State,
        msg: String? = null,
        animate: Boolean = false,
        animateControls: Boolean = animate,
    ) {
        DataStore.serviceState = state
        refreshConfigurationProfileState()
        when (val fragment = currentMainFragment ?: supportFragmentManager.findFragmentById(R.id.fragment_holder)) {
            is MobileHomeFragment -> fragment.updateState()
            is RouteFragment -> fragment.onServiceStateChanged()
            is DashboardFragment -> fragment.onServiceStateChanged()
            is CurrentConnectionsFragment -> fragment.onServiceStateChanged()
        }

        connectionBar?.changeState(state, animate)
        if (!state.connected) connectionPanel?.close()
        syncMainControls(animate = animateControls)
        finishModeSwitch(state)
        if (state == BaseService.State.Connecting) errorBar?.dismiss()
        if (msg == null) return
        if (msg == DataStore.serviceError) showServiceError(msg) else snackbar(getString(R.string.vpn_error, msg)).show()
    }

    private var errorBar: Snackbar? = null
    private var errorShown = ""

    /** Show a failed start briefly, with a direct action for known configuration errors. */
    private fun showServiceError(message: String) {
        if (errorBar?.isShownOrQueued == true && errorShown == message) return
        errorShown = message
        val warpTransportError = message.contains(app.rawline.mobile.outbound.config.WarpHop.TCP_ONLY_ERROR)
        val warpMissing = message.contains(app.rawline.mobile.outbound.config.WarpHop.MISSING_ERROR)
        val bar = snackbar(if (warpMissing) app.rawline.mobile.utils.ru(app.rawline.mobile.outbound.config.WarpHop.MISSING_ERROR) else if (warpTransportError) getString(R.string.warp_tcp_only_error) else app.rawline.mobile.utils.ru(message)).setDuration(Snackbar.LENGTH_LONG)
        if (warpTransportError || warpMissing) {
            bar.setAction(R.string.warp_settings) {
                openSettingsScreen(app.rawline.mobile.ui.settings.WarpSettingsFragment::class.java.name, getString(R.string.warp_settings))
            }
        } else if (DataStore.serviceErrorDns) {
            bar.setAction(R.string.settings_dns) {
                openSettingsScreen(DnsSettingsFragment::class.java.name, getString(R.string.settings_dns))
            }
        } else if (DataStore.serviceErrorGeo) {
            bar.setAction(R.string.xray_geo_assets_action) {
                openSettingsScreen(XrayGeoSettingsFragment::class.java.name, getString(R.string.xray_geo_assets))
            }
        } else if (DataStore.serviceErrorRuleSets) {
            bar.setAction(R.string.rule_set_deferred_action) { confirmStartWithoutRuleSets() }
        } else {
            bar.setAction(R.string.menu_log) { displayFragmentWithId(R.id.nav_logcat) }
        }
        errorBar = bar.addCallback(object : Snackbar.Callback() {
            override fun onDismissed(transientBottomBar: Snackbar, event: Int) {
                if (event == DISMISS_EVENT_SWIPE || event == DISMISS_EVENT_ACTION || event == DISMISS_EVENT_TIMEOUT) {
                    DataStore.serviceError = ""
                    DataStore.serviceErrorDns = false
                    DataStore.serviceErrorGeo = false
                    DataStore.serviceErrorRuleSets = false
                }
            }
        }).also { it.show() }
    }

    /** The next start, within a few minutes, goes without the rule-sets it could not download (DeferredRuleSets). */
    private fun confirmStartWithoutRuleSets() {
        MobileAlertDialogBuilder(this)
            .setTitle(R.string.rule_set_deferred_title)
            .setMessage(R.string.rule_set_deferred_message)
            .setPositiveButton(R.string.connect) { _, _ ->
                if (DataStore.serviceState.canStop) return@setPositiveButton
                DataStore.startWithoutRuleSets = System.currentTimeMillis()
                startFromUi()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Shows group [id] when the profiles screen is open; otherwise it opens there next, being the current group. */
    fun showGroup(id: Long) {
        (supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ConfigurationFragment)?.showGroup(id)
    }

    override fun snackbarInternal(text: CharSequence): Snackbar {
        connectionPanel?.close()
        return Snackbar.make(binding.coordinator, text, Snackbar.LENGTH_LONG).apply {
            connectionBar?.takeIf { it.wanted }?.let { anchorAbove(it) }
        }
    }

    // Visibility, not isShown: the saved start error is shown from the first onResume, before the window is attached.
    // The layout listener places the snackbar once the bar has been laid out.
    private fun Snackbar.anchorAbove(bar: View) {
        anchorView = bar
        isAnchorViewLayoutListenerEnabled = true
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        changeState(state, msg, true)
    }

    val connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true)
    override fun onServiceConnected(service: ISagerNetService) = changeState(
        try {
            BaseService.State.values()[service.state]
        } catch (_: RemoteException) {
            BaseService.State.Idle
        }
    )

    override fun onServiceDisconnected() = changeState(BaseService.State.Idle)
    override fun onBinderDied() {
        connection.disconnect(this)
        connection.connect(this, this)
    }

    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) snackbar(R.string.vpn_permission_denied).show()
    }

    private val firstStart = FirstStartPrompts(this)
    private val wifiFlow = WifiPermissionFlow(this)

    fun toggleService() {
        if (DataStore.serviceState == BaseService.State.Stopping || modeSwitch.pendingMode != null) return
        if (DataStore.serviceState.canStop) SagerNet.stopService() else {
            app.rawline.mobile.ui.test.TestSessionClient.stop()
            startFromUi()
        }
    }

    /** Wi-Fi rules of the routing profile the selected profile starts with ask for location access once before a start from here. */
    private fun startFromUi() {
        if (DataStore.wifiPermissionAsked || WifiStateAccess.status(this) == WifiStateAccess.Status.OK) {
            return launchConnect()
        }
        lifecycleScope.launch {
            val usesWifi = withContext(Dispatchers.IO) {
                runCatching {
                    val groupId = ProfileManager.getProfile(DataStore.selectedProxy)?.groupId ?: -1L
                    RouteManager.routeFor(groupId).rules.any { rule ->
                        !rule.disabled && (rule.wifi_ssid.any { it.isNotBlank() } || rule.wifi_bssid.any { it.isNotBlank() })
                    }
                }.getOrDefault(false)
            }
            if (usesWifi) {
                DataStore.wifiPermissionAsked = true
                wifiFlow.run { launchConnect() }
            } else {
                launchConnect()
            }
        }
    }

    private fun launchConnect() {
        try {
            connect.launch(null)
        } catch (_: ActivityNotFoundException) {
            VpnRequestActivity.showConsentUnavailable(this)
        } catch (_: SecurityException) {
            VpnRequestActivity.showConsentUnavailable(this)
        }
    }

    // may NOT called when app is in background
    // ONLY do UI update here, write DB in bg process
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        (currentMainFragment as? MobileHomeFragment)?.updateSpeed(stats.rxRateProxy+stats.rxRateDirect,stats.txRateProxy+stats.txRateDirect)
        connectionBar?.updateSpeed(stats.txRateProxy, stats.rxRateProxy)
    }

    override suspend fun cbTrafficUpdate(data: TrafficDataBatch) {
        ProfileManager.postUpdate(data.items)
    }

    override fun cbSelectorUpdate(id: Long) {
        val old = DataStore.selectedProxy
        DataStore.selectedProxy = id
        DataStore.currentProfile = id
        refreshConfigurationProfileState()
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(old, true)
            ProfileManager.postUpdate(id, true)
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        when (key) {
            Key.SERVICE_MODE -> onBinderDied()
            // The JSON editors of custom_inbound and dns_object write here from their own activity.
            Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL,
            SettingsRegistry.CUSTOM_INBOUND.key, SettingsRegistry.DNS_OBJECT.key, SettingsRegistry.DNS_RULES.key -> {
                if (DataStore.serviceState.canStop) {
                    snackbar(getString(R.string.need_reload)).setAction(R.string.apply) {
                        SagerNet.reloadService()
                    }.show()
                }
            }
        }
    }

    override fun onStart() {
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        super.onStart()
    }

    override fun onStop() {
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND)
        super.onStop()
    }

    private var captchaController: MobileCaptchaController?=null

    override fun onDestroy() {
        captchaController?.close();captchaController=null
        super.onDestroy()
        DataStore.configurationStore.unregisterChangeListener(this)
        connection.disconnect(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (throne) moveInThrone(keyCode, event)?.let { return it }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> if (!binding.drawerLayout.isOpen && focusMainControls()) return true

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (SagerNet.isTv) {
                toggleService()
                return true
            }
        }

        if (super.onKeyDown(keyCode, event)) return true
        if (binding.drawerLayout.isOpen) return false

        val fragment =
            supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment
        return fragment != null && fragment.onKeyDown(keyCode, event)
    }

    /** The Throne theme's D-pad: within the connection bar or its panel, and the drawer at the start edge; null goes on. */
    private fun moveInThrone(keyCode: Int, event: KeyEvent): Boolean? {
        val rtl = binding.root.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val towardsDrawer = if (rtl) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val awayFromDrawer = if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val views = throneBar ?: return null
        val direction = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            else -> return null
        }
        val panel = views.connectionPanelContent.root
        arrayOf<ViewGroup>(panel, views.connection).firstOrNull { it.hasFocus() }?.let { root ->
            FocusFinder.getInstance().findNextFocus(root, currentFocus, direction)?.let { return it.requestFocus() }
            // Off the bar: only up to the list, and to the drawer at the start edge.
            if (root === panel || direction == View.FOCUS_DOWN || keyCode == awayFromDrawer) return true
        }
        if (keyCode == towardsDrawer && !binding.drawerLayout.isOpen) {
            if (super.onKeyDown(keyCode, event)) return true
            if (screenFocusTarget(direction) != null) return null
            binding.drawerLayout.openNavigation()
            navigation.requestFocus()
            return true
        }
        if (keyCode == awayFromDrawer && binding.drawerLayout.isOpen) {
            binding.drawerLayout.closeNavigation()
            return true
        }
        return null
    }

    /** Where focus would move inside the current screen, when that view is on screen (other tabs' pages are not). */
    private fun screenFocusTarget(direction: Int): View? {
        val focused = currentFocus ?: return null
        val root = supportFragmentManager.findFragmentById(R.id.fragment_holder)?.view as? ViewGroup ?: return null
        if (!focused.isInside(root)) return null
        return FocusFinder.getInstance().findNextFocus(root, focused, direction)
            ?.takeIf { it.getGlobalVisibleRect(Rect()) }
    }

    /** D-pad down past the end of the screen's content reaches the FAB, then the stats bar (they float over it). */
    private fun focusMainControls(): Boolean {
        val focused = currentFocus ?: return false
        val root = supportFragmentManager.findFragmentById(R.id.fragment_holder)?.view ?: return false
        if (!focused.isInside(root)) return false
        var parent = focused.parent
        while (parent is View && parent !== root) {
            if (parent.canScrollVertically(1)) return false
            parent = parent.parent
        }
        // Other tabs' pages beside the pager are focusable too: go to what is visible below, if anything.
        screenFocusTarget(View.FOCUS_DOWN)?.let { return it.requestFocus() }
        return connectionBar?.let { it.wanted && it.button.requestFocus() } == true
    }

    private fun View.isInside(root: View): Boolean {
        var view: View? = this
        while (view != null) {
            if (view === root) return true
            view = view.parent as? View
        }
        return false
    }

}

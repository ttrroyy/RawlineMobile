package app.rawline.mobile.ui

import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.outbound.ServerVersions
import app.rawline.mobile.utils.ru
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Asked once, when a profile whose link does not say which version its server runs is first connected. */
class ServerVersionActivity : AppCompatActivity() {
    private var dialog: AlertDialog? = null
    private val profileId by lazy { intent.getLongExtra(EXTRA_PROFILE, DataStore.selectedProxy) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askNext()
    }

    private fun askNext() {
        lifecycleScope.launch {
            val next = withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getById(profileId)?.let { ServerVersions.missing(it).firstOrNull() } }
            if (next != null) ask(next) else {
                // Another server may have been selected behind the window.
                if (DataStore.selectedProxy == profileId) SagerNet.startService()
                finish()
            }
        }
    }

    private fun ask(profile: ProxyEntity) {
        val versions = profile.outbound.unknownVersion()
        var chosen = -1
        dialog = MobileAlertDialogBuilder(this)
            .setTitle(ru("Версия сервера") + ": " + profile.displayName())
            .setSingleChoiceItems(versions.map { it.second }.toTypedArray(), -1) { shown, which ->
                chosen = which
                (shown as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            }
            .setPositiveButton(ru("Подключить")) { _, _ -> if (chosen >= 0) store(profile.id, versions[chosen].first) else finish() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create().also {
                it.listView?.addHeaderView(note(it), null, false)
                it.show()
                it.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            }
    }

    private fun note(shown: AlertDialog) = android.widget.TextView(shown.context).apply {
        text = ru("По ссылке не видно, с какой версией работает сервер, а между собой они несовместимы. Выберите версию: она сохранится в профиле и останется после обновления подписки.")
        val side = (24 * resources.displayMetrics.density).toInt()
        setPadding(side, side / 3, side, side / 2)
    }

    private fun store(id: Long, version: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                // A subscription update may have rewritten the profile while the window was open.
                val current = SagerDatabase.proxyDao.getById(id) ?: return@withContext
                if (current.outbound.unknownVersion().isEmpty()) return@withContext
                current.putOutbound(current.outbound.also { it.chooseVersion(version) })
                ProfileManager.updateOutbound(current)
            }
            askNext()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PROFILE = "profile"
    }
}

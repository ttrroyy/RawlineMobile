package app.rawline.mobile.outbound

import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.utils.ru

/** Profiles whose link did not say which version of the protocol their server runs (CSQTT, old wdtt:// links). */
object ServerVersions {
    fun message(protocol: String) =
        ru("%1\$s: не выбрана версия сервера. Подключите этот профиль кнопкой и выберите её в окне или укажите в его настройках.").format(protocol)

    /** The profiles a start of [profile] needs the version of: itself, a chain's hops, the group's front and landing proxies. */
    fun missing(profile: ProxyEntity): List<ProxyEntity> {
        val ids = LinkedHashSet<Long>()
        (profile.outbound as? Chain)?.list?.let(ids::addAll)
        SagerDatabase.groupDao.getById(profile.groupId)?.let { group ->
            ids.addAll(listOf(group.frontProxyId, group.landingProxyId).filter { it > 0 })
        }
        ids.remove(profile.id)
        return (listOf(profile) + ids.mapNotNull { SagerDatabase.proxyDao.getById(it) }).filter { it.outbound.unknownVersion().isNotEmpty() }
    }
}

internal fun requireVersion(outbound: Outbound, protocol: String) =
    require(outbound.unknownVersion().isEmpty()) { ServerVersions.message(protocol) }

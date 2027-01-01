package app.rawline.mobile.ui.profiles

import app.rawline.mobile.Key
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.TestShowItems

/**
 * What the Throne theme's rows show of each group. The exit IP and the speeds follow the group's own "Show" choice, which
 * every theme reads; the rest is this theme's alone and kept as "group:hidden bits" in one setting, so the groups and
 * their backups stay as they are.
 */
object GroupView {
    const val LATENCY = 1
    const val TRAFFIC = 2
    const val SERVICES = 4
    const val CARD = 8
    const val EXIT_IP = 16
    const val SPEED = 32
    const val ALL = 63

    private fun hidden(): Map<Long, Int> = DataStore.configurationStore.getString(Key.THRONE_GROUP_VIEW).orEmpty().split(',')
        .mapNotNull { entry ->
            val id = entry.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
            id to (entry.substringAfter(':', "").toIntOrNull() ?: return@mapNotNull null)
        }.toMap()

    fun shows(groupId: Long, bit: Int): Boolean = (hidden()[groupId] ?: 0) and bit == 0

    @Synchronized
    fun show(groupId: Long, bit: Int, shown: Boolean) {
        val map = hidden().toMutableMap()
        val bits = map[groupId] ?: 0
        val next = if (shown) bits and bit.inv() else bits or bit
        if (next == 0) map.remove(groupId) else map[groupId] = next
        DataStore.configurationStore.putString(Key.THRONE_GROUP_VIEW, map.entries.joinToString(",") { "${it.key}:${it.value}" })
    }

    fun columns(groupId: Long, testItemsToShow: Int): Int {
        val shared = TestShowItems.of(testItemsToShow)
        var bits = (LATENCY or TRAFFIC or SERVICES or CARD) and (hidden()[groupId] ?: 0).inv()
        if (shared.showIp) bits = bits or EXIT_IP
        if (shared.showSpeed) bits = bits or SPEED
        return bits
    }
}

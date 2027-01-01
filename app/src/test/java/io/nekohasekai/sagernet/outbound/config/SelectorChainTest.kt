package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.types.AutoSelector
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.outbound.types.Custom
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.outbound.types.WireGuard
import app.rawline.mobile.outbound.types.WireGuardPeer
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.route.RouteRule
import app.rawline.mobile.route.RuleSetCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectorChainTest {
    private fun socks(id: Int) = Socks().apply {
        server = "192.0.2.$id"
        serverPort = 1080
    }

    private fun xrayFullConfig(tag: String, address: String) = Custom().apply {
        subtype = Custom.CUSTOM_XRAY_FULL_CONFIG
        config = """
            {
              "inbounds": [{"tag": "in", "protocol": "socks", "listen": "127.0.0.1", "port": 10808}],
              "outbounds": [
                {"tag": "$tag", "protocol": "vless", "settings": {"address": "$address", "port": 443, "id": "11111111-1111-1111-1111-111111111111"}},
                {"tag": "direct", "protocol": "freedom"}
              ],
              "routing": {
                "rules": [{"type": "field", "outboundTag": "$tag", "network": "tcp,udp"}]
              }
            }
        """.trimIndent()
    }

    @Test fun membersShareTheFixedEntryAndTheExitDialsTheSelector() {
        val entry = socks(1)
        val exit = socks(2)
        val member = socks(3)
        val selector = AutoSelector().apply { gids = mutableListOf(5) }
        val chain = Chain().apply { list.addAll(listOf(1L, 9L, 2L)) }
        val profiles = mapOf(1L to entry, 2L to exit, 3L to member, 9L to selector, 10L to chain)
        val routing = RoutingInput(
            RoutingInput.DEFAULT.profile, RoutingInput.DEFAULT.catalog,
            SelectorStore {
                if (it == 5L) SelectorGroup(5, "Tests", -1, -1, null, null, listOf(SelectorMember(3, member, 0, 0, "")))
                else null
            },
        )
        val result = ConfigGenerator(ProfileProvider(profiles::get), GeneratorSettings(), routing = routing).build(10L)
        assertEquals(result.error, true, result.ok)
        val build = result.autoSelector
        assertNotNull(build)
        assertTrue(requireNotNull(build).upstream)
        assertEquals(9L, build.selectorId)
        val outbounds = JsonInput.parseObject(result.coreConfig).array("outbounds").filterIsInstance<JsonObject>()
            .associateBy { it.string("tag") }
        assertEquals("auto-selector", outbounds.getValue("proxy").string("detour"))
        assertEquals("upstream-0", outbounds.getValue(build.members.keys.single()).string("detour"))
    }

    @Test fun chainSupportsMultipleAutoSelectors() {
        val m1 = socks(11)
        val m2 = socks(12)
        val m3 = socks(13)
        val m4 = socks(14)
        val sel1 = AutoSelector().apply { gids = mutableListOf(1) }
        val sel2 = AutoSelector().apply { gids = mutableListOf(2) }
        val chain = Chain().apply { list.addAll(listOf(101L, 102L)) }
        val profiles = mapOf(11L to m1, 12L to m2, 13L to m3, 14L to m4, 101L to sel1, 102L to sel2, 200L to chain)
        val routing = RoutingInput(
            RoutingInput.DEFAULT.profile, RoutingInput.DEFAULT.catalog,
            SelectorStore { gid ->
                when (gid) {
                    1L -> SelectorGroup(1, "G1", -1, -1, null, null, listOf(SelectorMember(11, m1, 0, 0, ""), SelectorMember(12, m2, 0, 0, "")))
                    2L -> SelectorGroup(2, "G2", -1, -1, null, null, listOf(SelectorMember(13, m3, 0, 0, ""), SelectorMember(14, m4, 0, 0, "")))
                    else -> null
                }
            },
        )
        val result = ConfigGenerator(ProfileProvider(profiles::get), GeneratorSettings(), routing = routing).build(200L)
        assertEquals(result.error, true, result.ok)
        val outbounds = JsonInput.parseObject(result.coreConfig).array("outbounds").filterIsInstance<JsonObject>()
            .associateBy { it.string("tag") }
        val firstSel = outbounds.getValue("auto-selector-0")
        val secondSel = outbounds.getValue("proxy")
        assertEquals("auto-selector", firstSel.string("type"))
        assertEquals("auto-selector", secondSel.string("type"))
        assertEquals("auto-selector-0", secondSel.string("upstream"))
        val firstMembers = firstSel.array("outbounds").strings()
        val secondMembers = secondSel.array("outbounds").strings()
        assertEquals(2, firstMembers.size)
        assertEquals(2, secondMembers.size)
        // Tags across both pools must be disjoint, and every member of the second selector detours into the first.
        assertTrue((firstMembers.toSet() intersect secondMembers.toSet()).isEmpty())
        for (tag in firstMembers) assertEquals("", outbounds.getValue(tag).string("detour"))
        for (tag in secondMembers) assertEquals("auto-selector-0", outbounds.getValue(tag).string("detour"))
        assertEquals(listOf(101L, 102L), result.autoSelectors.map { it.selectorId })
        // The status and the ranking follow the entry selector, the only one whose members dial out directly.
        assertEquals(101L, requireNotNull(result.autoSelector).selectorId)
        assertEquals(listOf(false, true), result.autoSelectors.map { it.upstream })
    }

    @Test fun oneWireGuardServerRunsInOneSelectorOnly() {
        val shared = WireGuard().apply {
            server = "198.51.100.9"
            serverPort = 51820
            private_key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
            address = mutableListOf("10.0.0.2/32")
            peer = WireGuardPeer().also {
                it.public_key = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
                it.address = "198.51.100.9"
                it.port = 51820
            }
        }
        val m1 = socks(11)
        val m2 = socks(12)
        val profiles = mapOf(
            11L to m1, 12L to m2, 13L to shared,
            101L to AutoSelector().apply { gids = mutableListOf(1) }, 102L to AutoSelector().apply { gids = mutableListOf(2) },
            200L to Chain().apply { list.addAll(listOf(101L, 102L)) },
        )
        val routing = RoutingInput(
            RoutingInput.DEFAULT.profile, RoutingInput.DEFAULT.catalog,
            SelectorStore { gid ->
                when (gid) {
                    1L -> SelectorGroup(1, "G1", -1, -1, null, null, listOf(SelectorMember(11, m1, 0, 0, ""), SelectorMember(13, shared, 0, 0, "")))
                    2L -> SelectorGroup(2, "G2", -1, -1, null, null, listOf(SelectorMember(12, m2, 0, 0, ""), SelectorMember(13, shared, 0, 0, "")))
                    else -> null
                }
            },
        )
        val result = ConfigGenerator(ProfileProvider(profiles::get), GeneratorSettings(), routing = routing).build(200L)
        assertEquals(result.error, true, result.ok)
        assertEquals(listOf(setOf(11L, 13L), setOf(12L)), result.autoSelectors.map { it.memberIds.toSet() })
    }

    @Test fun chainSupportsMultipleXrayFullConfigsAndSelectors() {
        val m1 = socks(21)
        val sel = AutoSelector().apply { gids = mutableListOf(3) }
        val x1 = xrayFullConfig("x1-out", "198.51.100.1")
        val x2 = xrayFullConfig("x2-out", "198.51.100.2")
        val chain = Chain().apply { list.addAll(listOf(301L, 302L, 303L)) } // x1 -> sel -> x2
        val profiles = mapOf(21L to m1, 301L to x1, 302L to sel, 303L to x2, 400L to chain)
        val routing = RoutingInput(
            RoutingInput.DEFAULT.profile, RoutingInput.DEFAULT.catalog,
            SelectorStore { gid ->
                if (gid == 3L) SelectorGroup(3, "G3", -1, -1, null, null, listOf(SelectorMember(21, m1, 0, 0, "")))
                else null
            },
        )
        val result = ConfigGenerator(ProfileProvider(profiles::get), GeneratorSettings(), routing = routing).build(400L)
        assertEquals(result.error, true, result.ok)
        assertEquals(2, result.xrayFullConfigs.size)
        val core = JsonInput.parseObject(result.coreConfig)
        val outbounds = core.array("outbounds").filterIsInstance<JsonObject>().associateBy { it.string("tag") }
        // x1 (seg-0) dials directly; sel (auto-selector) detours into seg-0; x2 (proxy) uses rawline-upstream bridge into auto-selector.
        assertEquals("socks", outbounds.getValue("seg-0").string("type"))
        assertEquals("", outbounds.getValue("seg-0").string("detour"))
        assertEquals("auto-selector", outbounds.getValue("auto-selector").string("type"))
        assertEquals("seg-0", outbounds.getValue("auto-selector").string("upstream"))
        val selMember = outbounds.getValue("auto-selector").array("outbounds").strings().single()
        assertEquals("seg-0", outbounds.getValue(selMember).string("detour"))
        assertEquals("socks", outbounds.getValue("proxy").string("type"))
        assertEquals("", outbounds.getValue("proxy").string("detour")) // loopback bridge is never detoured

        val x1Cfg = JsonInput.parseObject(result.xrayFullConfigs[0])
        val x2Cfg = JsonInput.parseObject(result.xrayFullConfigs[1])
        assertTrue(x1Cfg.array("outbounds").filterIsInstance<JsonObject>().none { it.string("tag") == "rawline-upstream" })
        val x2Outbounds = x2Cfg.array("outbounds").filterIsInstance<JsonObject>()
        assertTrue(x2Outbounds.any { it.string("tag") == "rawline-upstream" && it.string("protocol") == "socks" })
        val x2Main = x2Outbounds.first { it.string("tag") == "x2-out" }
        assertEquals("rawline-upstream", x2Main.obj("streamSettings").obj("sockopt").string("dialerProxy"))
        val routeRules = core.obj("route").array("rules").filterIsInstance<JsonObject>()
        assertTrue(routeRules.any { it.string("inbound").startsWith("bridge-auto-selector") && it.string("outbound") == "auto-selector" })
    }

    @Test fun chainSupportsTwoXrayFullConfigsBackToBack() {
        val x1 = xrayFullConfig("x1-out", "198.51.100.1")
        val x2 = xrayFullConfig("x2-out", "198.51.100.2")
        val chain = Chain().apply { list.addAll(listOf(501L, 502L)) }
        val profiles = mapOf(501L to x1, 502L to x2, 600L to chain)
        val result = ConfigGenerator(ProfileProvider(profiles::get), GeneratorSettings()).build(600L)
        assertEquals(result.error, true, result.ok)
        assertEquals(2, result.xrayFullConfigs.size)
        val core = JsonInput.parseObject(result.coreConfig)
        val routeRules = core.obj("route").array("rules").filterIsInstance<JsonObject>()
        assertTrue(routeRules.any { it.string("inbound").startsWith("bridge-seg-0") && it.string("outbound") == "seg-0" })
        val x2Outbounds = JsonInput.parseObject(result.xrayFullConfigs[1]).array("outbounds").filterIsInstance<JsonObject>()
        val x2Main = x2Outbounds.first { it.string("tag") == "x2-out" }
        assertEquals("rawline-upstream", x2Main.obj("streamSettings").obj("sockopt").string("dialerProxy"))
    }

    @Test fun aRuleToAServerOnXrayLeavesTheStartedFullConfigRunning() {
        val started = xrayFullConfig("main-out", "198.51.100.1")
        val other = Custom().apply {
            subtype = Custom.CUSTOM_XRAY_OUTBOUND
            config = """{"protocol": "vless", "settings": {"address": "198.51.100.2", "port": 443, "id": "11111111-1111-1111-1111-111111111111"}}"""
        }
        val rule = RouteRule().apply { domain.add("example.com"); action = "route"; outbound_id = 2L }
        val routing = RoutingInput(RouteProfile().apply { rules.add(rule) }, RuleSetCatalog(emptyList()))
        val result = ConfigGenerator(ProfileProvider(mapOf(1L to started, 2L to other)::get), GeneratorSettings(), routing = routing).build(1L)
        assertEquals(result.error, true, result.ok)
        val kept = JsonInput.parseObject(result.xrayFullConfigs.single())
        assertTrue(kept.array("outbounds").filterIsInstance<JsonObject>().any { it.string("tag") == "main-out" })
        val own = JsonInput.parseObject(requireNotNull(result.xrayConfig))
        assertTrue(own.array("outbounds").filterIsInstance<JsonObject>().none { it.string("tag") == "main-out" })
        // Every local way into an Xray that sing-box dials is one that one of the two listens on.
        val listening = (kept.array("inbounds") + own.array("inbounds")).filterIsInstance<JsonObject>().map { it.int("port") }.toSet()
        val dialed = JsonInput.parseObject(result.coreConfig).array("outbounds").filterIsInstance<JsonObject>()
            .filter { it.string("type") == "socks" }.map { it.int("server_port") }
        assertEquals(2, dialed.size)
        assertTrue(listening.containsAll(dialed))
    }
}

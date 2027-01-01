package app.rawline.mobile.outbound.import

import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.types.Custom
import app.rawline.mobile.outbound.types.Naive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThroneFixesImportTest {
    private fun single(text: String): Outbound {
        val result = ProfileImport.parse(text)
        assertEquals(result.messages.toString(), 1, result.outbounds.size)
        return result.outbounds.single()
    }

    @Test fun naiveComesFromClash() {
        val naive = single(
            """
            proxies:
              - name: N
                type: naive
                server: example.org
                port: 443
                username: user
                password: pass
                protocol: quic
                sni: cdn.example.com
                udp-over-tcp: true
                insecure-concurrency: 2
                extra-headers: "X-One: 1"
            """.trimIndent()
        ) as Naive
        assertEquals("user", naive.username)
        assertTrue(naive.quic && naive.uot)
        assertEquals(2, naive.insecure_concurrency)
        assertEquals(listOf("X-One", "1"), naive.extra_headers)
        assertEquals("cdn.example.com", naive.tls.server_name)
    }

    private val uuid = "00000000-0000-4000-8000-000000000001"

    private fun vmess(vararg more: Pair<String, String>): String {
        val node = linkedMapOf("v" to "2", "ps" to "N", "add" to "cdn.example.org", "port" to "443", "id" to uuid, "aid" to "0", "scy" to "auto") + more
        val json = node.entries.joinToString(",", "{", "}") { "\"${it.key}\":\"${it.value}\"" }
        return "vmess://" + java.util.Base64.getEncoder().encodeToString(json.toByteArray())
    }

    /** What sing-box has no transport for goes to Xray, whatever the protocol and the format it came in. */
    private fun onXray(text: String, protocol: String, network: String): JsonObject {
        val outbound = single(text)
        assertTrue(text, outbound.isXray())
        val built = if (outbound is Custom) outbound.configObject() else outbound.exportToJson()
        assertEquals(protocol, built.string("protocol"))
        assertEquals(network, built.obj("streamSettings").string("network"))
        return built
    }

    @Test fun transportsOnlyXrayHasRunOnXray() {
        val built = onXray(vmess("net" to "xhttp", "type" to "packet-up", "host" to "h.example.org", "path" to "/a b", "tls" to "tls", "fp" to "chrome"), "vmess", "xhttp")
        val stream = built.obj("streamSettings")
        assertEquals("/a b", stream.obj("xhttpSettings").string("path"))
        assertEquals("packet-up", stream.obj("xhttpSettings").string("mode"))
        assertEquals("h.example.org", stream.obj("tlsSettings").string("serverName"))
        assertEquals(uuid, built.obj("settings").string("id"))
        assertEquals("cdn.example.org", built.obj("settings").string("address"))
        assertEquals("N", single(vmess("net" to "xhttp")).name)
        onXray(vmess("net" to "splithttp", "tls" to "tls"), "vmess", "xhttp")
        onXray(vmess("net" to "kcp", "type" to "none", "path" to "seed"), "vmess", "kcp")
        onXray("vmess://$uuid@h.example.org:443?type=xhttp&security=tls&path=%2Fa#N", "vmess", "xhttp")
        val trojan = onXray("trojan://p%40ss%3Aword@h.example.org:443?type=xhttp&path=%2Fa&sni=s.example.org#N", "trojan", "xhttp")
        assertEquals("p@ss:word", trojan.obj("settings").string("password"))
        assertEquals("tls", trojan.obj("streamSettings").string("security"))
        onXray("ss://YWVzLTI1Ni1nY206cGFzcw@h.example.org:443?type=ws&security=tls&path=%2Fa#N", "shadowsocks", "ws")
        onXray("proxies:\n  - {name: N, type: vmess, server: h.example.org, port: 443, uuid: $uuid, alterId: 0, cipher: auto, tls: true, network: xhttp, xhttp-opts: {path: /a}}\n", "vmess", "xhttp")
        for (kind in listOf("vmess", "vless")) onXray(
            """{"outbounds":[{"type":"$kind","tag":"N","server":"h.example.org","server_port":443,"uuid":"$uuid","tls":{"enabled":true,"server_name":"s.example.org"},"transport":{"type":"xhttp","path":"/a","x_padding_bytes":"100-200"}}]}""",
            kind, "xhttp"
        )
    }

    @Test fun whatSingBoxCarriesStaysThere() {
        for (text in listOf(vmess("net" to "ws", "tls" to "tls"), vmess("net" to "h2", "tls" to "tls"), vmess("net" to "tcp"), "ss://YWVzLTI1Ni1nY206cGFzcw@h.example.org:443#N"))
            assertTrue(text, single(text) !is Custom)
    }

    @Test fun linkToAnAddressTakesItsTlsNameFromTheHost() {
        val query = "security=tls&type=ws&host=cdn.example.com&path=%2Fa"
        assertEquals("cdn.example.com", single("trojan://p@192.0.2.1:443?$query#T").getTls().server_name)
        assertEquals("", single("trojan://p@example.org:443?$query#T").getTls().server_name)
    }
}

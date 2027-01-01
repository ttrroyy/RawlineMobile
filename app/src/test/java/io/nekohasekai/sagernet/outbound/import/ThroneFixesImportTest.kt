package app.rawline.mobile.outbound.import

import app.rawline.mobile.outbound.Outbound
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

    @Test fun linkToAnAddressTakesItsTlsNameFromTheHost() {
        val query = "security=tls&type=ws&host=cdn.example.com&path=%2Fa"
        assertEquals("cdn.example.com", single("trojan://p@192.0.2.1:443?$query#T").getTls().server_name)
        assertEquals("", single("trojan://p@example.org:443?$query#T").getTls().server_name)
    }
}

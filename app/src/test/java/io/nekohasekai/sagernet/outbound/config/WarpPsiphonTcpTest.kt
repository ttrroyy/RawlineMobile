package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.types.Masque
import org.junit.Assert.assertEquals
import org.junit.Test

class WarpPsiphonTcpTest {
    /** Psiphon reaches Cloudflare over TCP itself; HTTP/2 set here would go past it and lose the region. */
    @Test fun aTcpOnlyServerKeepsPsiphonsRegion() {
        val psiphon = Masque().apply { handshake_region = "CH"; http_version = 3 }
        assertEquals("", WarpHop.adaptToTransport(psiphon, true))
        assertEquals(3, psiphon.http_version)
        val plain = Masque()
        assertEquals("", WarpHop.adaptToTransport(plain, true))
        assertEquals(2, plain.http_version)
    }
}

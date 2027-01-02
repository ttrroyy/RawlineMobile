package app.rawline.mobile

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rawline.mobile.bg.BaseService
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.group.SubscriptionClient
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * Every protocol through the VPN of the installed app against live servers (protocols-e2e.yml only: without their file it is
 * skipped). files/protocols.b64: base64 of a gzipped list of {"name", "profile" | "link" | "hops" [, "tcp"] [, "slow"]}.
 * Names and verdicts go to files/protocols.txt, never a server.
 */
@RunWith(AndroidJUnit4::class)
class ProtocolsLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val files = instrumentation.targetContext.filesDir
    private val report = File(files, "protocols.txt")

    /** As another app: its traffic goes into the TUN. */
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun wait(seconds: Int, check: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + seconds * 1000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun link(profile: JSONObject) =
        "rawline://add/" + Base64.getUrlEncoder().withoutPadding().encodeToString(profile.toString().toByteArray())

    private fun import(group: Long, text: String): Long {
        val had = SagerDatabase.proxyDao.getByGroup(group).map { it.id }.toSet()
        runBlocking { SubscriptionClient.importText(text, group) }
        val new = SagerDatabase.proxyDao.getByGroup(group).filter { it.id !in had }
        check(new.size == 1) { "${new.size} profiles imported" }
        return new.single().id
    }

    /** A time server asked through the app's SOCKS port. */
    private fun udp(port: Int): Boolean = Socket("127.0.0.1", port).use { control ->
        control.soTimeout = 20_000
        val input = DataInputStream(control.getInputStream())
        val output = control.getOutputStream()
        val user = DataStore.inboundUser.toByteArray()
        val password = DataStore.inboundPass.toByteArray()
        output.write(byteArrayOf(5, 1, 2))
        input.readFully(ByteArray(2))
        output.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(password.size.toByte()) + password)
        input.readFully(ByteArray(2))
        output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
        val answer = ByteArray(10).also(input::readFully)
        if (answer[1].toInt() != 0) return false
        val relay = (answer[8].toInt() and 255 shl 8) or (answer[9].toInt() and 255)
        val question = byteArrayOf(0, 0, 0, 1, 162.toByte(), 159.toByte(), 200.toByte(), 1, 0, 123, 0x1b) + ByteArray(47)
        DatagramSocket().use { socket ->
            socket.soTimeout = 3000
            repeat(4) {
                socket.send(DatagramPacket(question, question.size, InetAddress.getByName("127.0.0.1"), relay))
                val got = DatagramPacket(ByteArray(2048), 2048)
                if (runCatching { socket.receive(got) }.isSuccess && got.length >= 58 && got.data[10].toInt() and 7 == 4) return true
            }
        }
        false
    }

    private fun open(port: Int) = runCatching { Socket("127.0.0.1", port).close() }.isSuccess

    @Test fun everyProtocolCarriesAPageAFileAndUdp() {
        val source = File(files, "protocols.b64")
        assumeTrue(source.exists())
        val text = GZIPInputStream(Base64.getDecoder().decode(source.readText().trim()).inputStream()).readBytes().decodeToString()
        source.delete()
        val servers = JSONArray(text)
        report.writeText("")
        fun say(line: String) = report.appendText(line + "\n")
        val port = 21080
        DataStore.configurationStore.putAll(mapOf(
            Key.SERVICE_MODE to Key.MODE_VPN,
            SettingsRegistry.INBOUND_ADDRESS.key to "127.0.0.1",
            SettingsRegistry.INBOUND_SOCKS_PORT.key to port.toString(),
            SettingsRegistry.RANDOM_INBOUND_PORT.key to "false",
            SettingsRegistry.EXIT_COUNTRY_LOOKUP.key to "false",
        ))
        val group = ProxyGroup(name = "Protocols")
        val groupId = SagerDatabase.groupDao.insert(group)
        val failed = ArrayList<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (i in 0 until servers.length()) {
                val server = servers.getJSONObject(i)
                val name = server.getString("name")
                val slow = server.optBoolean("slow")
                var problem = ""
                var udp = false
                var file = ""
                try {
                    val id = when {
                        server.has("hops") -> {
                            val hops = server.getJSONArray("hops")
                            val chain = Chain().apply { this.name = name }
                            for (k in 0 until hops.length()) chain.list.add(import(groupId, link(hops.getJSONObject(k))))
                            SagerDatabase.proxyDao.insert(listOf(ProxyEntity(groupId = groupId).putOutbound(chain))).single()
                        }
                        server.has("link") -> import(groupId, server.getString("link"))
                        else -> import(groupId, link(server.getJSONObject("profile")))
                    }
                    DataStore.selectedProxy = id
                    scenario.onActivity { SagerNet.startService() }
                    if (!wait(60) { DataStore.serviceState == BaseService.State.Connected && open(port) }) problem = "not connected"
                    else {
                        var page = ""
                        for (attempt in 0 until 4) {
                            page = shell("curl -s -m 15 https://www.cloudflare.com/cdn-cgi/trace")
                            if ("ip=" in page) break
                            Thread.sleep(1000)
                        }
                        val exit = Regex("ip=(\\S+)").find(page)?.groupValues?.get(1)
                        problem = when {
                            exit == null -> "no page"
                            exit !in text -> "the page came past the server"
                            else -> ""
                        }
                        if (problem.isEmpty()) {
                            val size = if (slow) 200_000 else 5_000_000
                            file = shell("curl -s -m 60 -o /dev/null -w %{size_download} https://speed.cloudflare.com/__down?bytes=$size")
                            if (file.trim() != size.toString()) problem = "file: ${file.trim()} of $size"
                            udp = runCatching { udp(port) }.getOrDefault(false)
                            if (problem.isEmpty() && !udp && !server.optBoolean("tcp")) problem = "no udp"
                        }
                    }
                } catch (e: Throwable) {
                    problem = e.javaClass.simpleName + (if (e is IllegalStateException) ": " + e.message else "")
                }
                scenario.onActivity { SagerNet.stopService() }
                if (!wait(20) { !DataStore.serviceState.started && !open(port) }) problem += " does not stop"
                if (problem.isNotEmpty()) failed.add(name)
                say((if (problem.isEmpty()) "PASS " else "FAIL ") + name + " | udp " + udp + " | " + problem)
            }
        }
        say("${servers.length() - failed.size} of ${servers.length()} pass; failed: ${failed.joinToString()}")
        assertEquals(emptyList<String>(), failed)
    }
}

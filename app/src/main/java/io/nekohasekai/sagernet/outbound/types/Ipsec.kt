package app.rawline.mobile.outbound.types

import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.BuildResult
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.link.Hosts

class Ipsec(private val l2tp: Boolean) : Outbound(if (l2tp) "l2tp" else "ikev2") {
    private var username = ""
    private var password = ""
    private var psk = ""
    private var localId = ""
    private var remoteId = ""
    private var ca = ""

    // The core takes 1701 and 500 alike for L2TP: the key exchange of IPsec is always on 500, the plain protocol on 1701.
    private val defaultPort = if (l2tp) 1701 else 500

    init { serverPort = defaultPort }

    override fun displayType() = when {
        !l2tp -> "IKEv2"
        // Without a key it is the plain protocol of home routers and providers.
        psk.isEmpty() -> "L2TP"
        else -> "L2TP/IPsec"
    }

    override fun supportsCredentialStrip() = true

    override fun stripCredentials() {
        password = ""
        psk = ""
    }

    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.string("type") != type) return false
        super.parseFromJson(obj)
        name = obj.string("name").ifEmpty { obj.string("tag") }
        serverPort = if (obj.contains("server_port")) obj.int("server_port") else defaultPort
        username = obj.string("username").trim()
        password = obj.string("password")
        psk = obj.string("psk")
        localId = obj.string("local_id").trim()
        remoteId = obj.string("remote_id").trim()
        ca = obj.string("ca")
        return validationError().isEmpty()
    }

    private fun validationError(): String = when {
        server.isBlank() || Hosts.normalizeHost(server, false) == null || serverPort !in 1..65535 ->
            "Enter a valid server address and port."
        l2tp && (username.isEmpty() || password.isEmpty()) ->
            "L2TP requires a username and password."
        !l2tp && (if (psk.isEmpty()) username.isEmpty() || password.isEmpty()
            else localId.isEmpty() || username.isNotEmpty() || password.isNotEmpty()) ->
            "IKEv2 requires a username and password, or a pre-shared key with a local identity."
        else -> ""
    }

    override fun exportToJson(): JsonObject = super.exportToJson().also {
        it["type"] = type
        it["username"] = username
        it["password"] = password
        it["psk"] = psk
        if (!l2tp) {
            it["local_id"] = localId
            it["remote_id"] = remoteId
            it["ca"] = ca
        }
    }

    override fun build(ctx: BuildContext): BuildResult =
        BuildResult(exportToJson().also { it.remove("name"); it.remove("tag") }, validationError())
}

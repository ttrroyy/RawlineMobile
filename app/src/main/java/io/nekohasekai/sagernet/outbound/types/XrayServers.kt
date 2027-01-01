package app.rawline.mobile.outbound.types

import app.rawline.mobile.outbound.common.XrayChecks
import app.rawline.mobile.outbound.common.XrayStreamSetting
import app.rawline.mobile.outbound.common.normalizeXrayNetwork
import app.rawline.mobile.outbound.common.xrayNetworks
import app.rawline.mobile.outbound.import.ClashProxy
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.JsonWriter
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.link.Base64Strict
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.link.LinkParser
import app.rawline.mobile.outbound.link.LinkQuery
import app.rawline.mobile.outbound.link.ParsedLink
import app.rawline.mobile.validation.Validation
import java.net.URLEncoder

/**
 * VMess, Trojan and Shadowsocks servers whose transport or protection only Xray has (XHTTP, mKCP, finalmask and the
 * like), kept as Xray outbounds; the desktop's Custom::LinkNeedsXray and its neighbours. VLESS has a profile of its own.
 */
object XrayServers {

    private class Shared(val protocol: String, val node: JsonObject?, val url: ParsedLink)

    private fun encoded(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** The stream in the words of a VLESS link, which Xray's formats share. */
    private fun streamLink(items: Map<String, String>): ParsedLink = LinkParser.parse(
        "vless://x@127.0.0.1:1?" + items.filterValues { it.isNotBlank() }.map { (key, value) -> "$key=${encoded(value)}" }.joinToString("&")
    )

    private fun v2rayNObject(link: String): JsonObject? {
        val payload = link.substringAfter("://").substringBefore('#')
        val text = Base64Strict.decodeToString(payload).ifEmpty { Base64Strict.decodeToString(payload, urlSafe = true) }
        return if (text.isEmpty()) null else JsonInput.parseObject(text).takeIf { it.isNotEmpty() }
    }

    /** v2rayN's VMess object: "type" is the mode of XHTTP and gRPC and the disguise of TCP and mKCP, whose seed is in "path". */
    private fun v2rayNStream(node: JsonObject): ParsedLink {
        val extra = LinkParser.parseQuery(node.string("rawlineExtra").ifEmpty { node.string("throneExtra") })
        val items = LinkedHashMap<String, String>()
        for ((key, _) in extra.items) items.getOrPut(key) { extra.valueFully(key) }
        fun put(key: String, value: String) { if (value.isNotBlank()) items[key] = value.trim() }
        val network = normalizeXrayNetwork(node.string("net").trim())
        val kind = node.string("type").trim()
        items.remove("type")
        put("type", network)
        put(when (network) { "kcp" -> "seed"; "grpc" -> "serviceName"; else -> "path" }, node.string("path"))
        put("host", node.string("host"))
        if (network == "xhttp" || network == "grpc") { if (kind != "none") put("mode", kind) } else put("headerType", kind)
        put("extra", (node["extra"] as? JsonObject)?.toCompact() ?: node.string("extra"))

        items.remove("security")
        val security = node.string("tls").trim().lowercase()
        if (security != "tls" && security != "reality") return streamLink(items)
        put("security", security)
        for (key in listOf("sni", "alpn", "fp", "pcs", "vcn", "ech", "cs", "fm", "pbk", "sid", "spx", "pqv")) put(key, node.string(key))
        // v2rayN itself sends the Host as the name when the link gives none.
        val host = node.string("host").substringBefore(',').substringBefore(':').trim()
        if ("sni" !in items && host.isNotEmpty() && !Hosts.isIpAddress(host) && Validation.host(host).isEmpty()) put("sni", host)
        return streamLink(items)
    }

    private fun shared(link: String): Shared? {
        val protocol = when (link.substringBefore("://", "").lowercase()) {
            "vmess" -> "vmess"
            "trojan" -> "trojan"
            "ss" -> "shadowsocks"
            else -> return null
        }
        if (protocol == "vmess") v2rayNObject(link)?.let { return Shared(protocol, it, v2rayNStream(it)) }
        val url = LinkParser.parse(link)
        if (!url.isValid) return null
        // Trojan is TLS unless the link says otherwise.
        if (protocol != "trojan" || url.query.value("security").isNotBlank()) return Shared(protocol, null, url)
        val query = LinkQuery(url.query.items.filter { it.first != "security" } + ("security" to "tls"))
        return Shared(protocol, null, ParsedLink(url.scheme, url.userName, url.password, url.host, url.port, url.invalidPort,
            url.invalidHost, url.path, query, url.fragment))
    }

    @JvmStatic
    fun linkNeedsXray(link: String): Boolean {
        val server = shared(link) ?: return false
        val q = server.url.query
        val network = normalizeXrayNetwork(q.value("type").trim())
        if (network == "xhttp" || network == "kcp" || network == "xdrive") return true
        // HTTP/2 and QUIC are only in sing-box now.
        if (network.isNotEmpty() && network !in xrayNetworks) return false
        fun has(key: String) = q.value(key).isNotBlank()
        if (has("fm") || has("finalmask") || has("vcn")) return true
        val security = q.value("security").trim().lowercase()
        if (security == "reality" && (has("pqv") || server.protocol == "vmess")) return XrayChecks.xrayRealityNetwork(security, network).isEmpty()
        val raw = network.isEmpty() || network == "raw"
        // sing-box speaks the HTTP disguise of TCP only without TLS.
        val disguised = raw && q.value("headerType") == "http"
        if (disguised && security == "tls") return true
        // sing-box gives Shadowsocks no transport or TLS of its own.
        return server.protocol == "shadowsocks" && !has("plugin") && (!raw || disguised || security == "tls" || security == "reality")
    }

    private fun profile(protocol: String, name: String, address: String, port: Int, secret: String, method: String, stream: XrayStreamSetting): Custom? {
        if (address.isEmpty() || port <= 0 || secret.isEmpty()) return null
        val settings = jsonObjectOf("address" to Hosts.toAceHost(address), "port" to port)
        if (protocol == "vmess") {
            settings["id"] = secret
            settings["security"] = method.trim().lowercase().ifEmpty { "auto" }
        } else {
            settings["password"] = secret
            if (protocol == "shadowsocks") settings["method"] = method
        }
        return Custom().also {
            it.subtype = Custom.CUSTOM_XRAY_OUTBOUND
            it.name = name
            it.config = JsonWriter.writeIndented(jsonObjectOf("protocol" to protocol, "settings" to settings, "streamSettings" to stream.exportToJson()))
        }
    }

    @JvmStatic
    fun fromLink(link: String): Custom? {
        val server = shared(link) ?: return null
        val stream = XrayStreamSetting()
        if (!stream.parseFromLink(server.url)) return null
        val node = server.node
        if (node != null) return profile(server.protocol, node.string("ps"), node.string("add"), node.variantInt("port"), node.string("id"), node.string("scy"), stream)
        if (server.protocol == "shadowsocks") {
            val ss = Shadowsocks()
            if (!ss.parseFromLink(link)) return null
            return profile(server.protocol, ss.name, ss.server, ss.serverPort, ss.password, ss.method, stream)
        }
        val url = server.url
        val secret = if (server.protocol == "trojan" && url.password.isNotEmpty()) "${url.userName}:${url.password}" else url.userName
        return profile(server.protocol, url.fragment.orEmpty(), url.host, url.port(443), secret, url.query.value("encryption"), stream)
    }

    @JvmStatic
    fun clashNeedsXray(proxy: ClashProxy): Boolean =
        (proxy.type == "vmess" || proxy.type == "trojan") && normalizeXrayNetwork(proxy.string("network")) == "xhttp"

    /** Null when the entry names no server. */
    @JvmStatic
    fun fromClash(node: JsonObject): Custom? {
        // Trojan is always TLS in Clash.
        val proxy = ClashProxy(if (ClashProxy(node).type == "trojan") node.copy().also { it["tls"] = true } else node)
        val stream = XrayStreamSetting()
        if (!stream.parseFromClash(proxy)) return null
        return profile(proxy.type, proxy.string("name"), proxy.string("server"), proxy.int("port"),
            proxy.string(if (proxy.type == "vmess") "uuid" else "password"), proxy.string("cipher"), stream)
    }

    private val SCHEMES = mapOf("vless" to "vless", "vmess" to "vmess", "trojan" to "trojan", "shadowsocks" to "ss")
    private val TRANSPORT_KEYS = setOf("type", "host", "path", "mode", "seed", "header_type")

    /** The forks write Xray's own options in sing-box's spelling: x_padding_bytes is xPaddingBytes. */
    private fun camel(from: JsonObject, top: Boolean): JsonObject {
        val to = JsonObject()
        for (key in from.keys()) {
            if (top && key in TRANSPORT_KEYS) continue
            val parts = key.split('_').filter { it.isNotEmpty() }
            val name = parts.first() + parts.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
            val value = from[key]
            to[name] = if (value is JsonObject && key != "headers") camel(value, false) else value
        }
        return to
    }

    private fun first(value: Any?): String = when (value) {
        is JsonArray -> value.firstOrNull()?.toString().orEmpty()
        is String -> value
        else -> ""
    }

    /** The share link of a sing-box outbound of a fork that added XHTTP or mKCP; empty when sing-box itself carries it. */
    @JvmStatic
    fun singBoxXrayLink(out: JsonObject): String {
        val transport = out.obj("transport")
        val network = normalizeXrayNetwork(transport.string("type").trim())
        val scheme = SCHEMES[out.string("type")] ?: return ""
        if (network != "xhttp" && network != "kcp") return ""
        val tls = out.obj("tls")
        val reality = tls.obj("reality")
        val items = LinkedHashMap<String, String>()
        items["type"] = network
        items["host"] = first(transport["host"])
        items["path"] = transport.string("path")
        items["mode"] = transport.string("mode")
        items["seed"] = transport.string("seed")
        items["headerType"] = transport.string("header_type")
        if (network == "xhttp") camel(transport, true).let { if (it.isNotEmpty()) items["extra"] = it.toCompact() }
        if (reality.bool("enabled")) {
            items["security"] = "reality"
            items["pbk"] = reality.string("public_key")
            items["sid"] = first(reality["short_id"])
        } else {
            items["security"] = if (tls.bool("enabled")) "tls" else "none"
        }
        items["sni"] = tls.string("server_name")
        items["alpn"] = (tls["alpn"] as? JsonArray)?.joinToString(",") ?: tls.string("alpn")
        items["fp"] = tls.obj("utls").string("fingerprint")
        items["encryption"] = out.string(if (scheme == "vmess") "security" else "encryption")
        items["flow"] = out.string("flow")
        val secret = encoded(out.string(if (out.contains("uuid")) "uuid" else "password"))
        val user = if (scheme == "ss") encoded(out.string("method")) + ":" + secret else secret
        val host = out.string("server").let { if (it.contains(':')) "[$it]" else it }
        val query = items.filterValues { it.isNotBlank() }.map { (key, value) -> "$key=${encoded(value)}" }.joinToString("&")
        return "$scheme://$user@$host:${out.int("server_port")}?$query#${encoded(out.string("tag"))}"
    }
}

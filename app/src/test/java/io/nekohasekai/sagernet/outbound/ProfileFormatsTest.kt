package app.rawline.mobile.outbound

import app.rawline.mobile.outbound.import.ProfileImport
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.link.Base64Strict
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every protocol with its fields filled: read, built for the core, shared and read again.
 * Rawline and RawlineIOS run the same file of profiles; the editors run it on the emulator (UiTourTest, "profile-formats").
 */
class ProfileFormatsTest {
    private fun leaves(path: String, value: Any?, out: MutableMap<String, String>) {
        when (value) {
            is JsonObject -> for (key in value.keys()) leaves("$path.$key", value[key], out)
            is JsonArray -> out[path] = value.toCompact()
            else -> out[path] = value.toString()
        }
    }
    private fun lost(before: JsonObject, after: JsonObject, both: Boolean): List<String> {
        val a = sortedMapOf<String, String>().also { leaves("", before, it) }
        val b = sortedMapOf<String, String>().also { leaves("", after, it) }
        return a.filter { (key, value) -> b[key] != value && !(value.isEmpty() && key !in b) }.map { (key, value) -> "$key=$value -> ${b[key]}" } +
            if (both) b.filter { it.key !in a }.map { "+${it.key}=${it.value}" } else emptyList()
    }

    @Test fun everyProtocolKeepsItsFields() {
        val text = javaClass.getResourceAsStream("/fixtures/profile_formats.json")!!.bufferedReader().use { it.readText() }
        val problems = mutableListOf<String>()
        val list = JsonInput.parseValue(text) as JsonArray
        assertTrue(list.size > 50)
        for (item in list) {
            val entry = item as JsonObject
            val name = entry.string("name")
            val source = entry.obj("profile")
            fun problem(what: String) { problems += "$name: $what" }
            val read = ProfileImport.parse("rawline://add/" + Base64Strict.encode(source.toCompact(), urlSafe = true, padding = false))
            val outbound = read.outbounds.singleOrNull()
            if (outbound == null) { problem("import gave ${read.outbounds.size} profiles ${read.messages}"); continue }
            val stored = outbound.exportToJson()
            if (outbound.name != "Дом 1") problem("name ${outbound.name}")
            lost(source, stored, false).forEach { problem("import $it") }
            runCatching { outbound.build(BuildContext()) }.onSuccess { if (it.error.isNotEmpty()) problem("build ${it.error}") }.onFailure { problem("build $it") }
            for (link in listOf(outbound.exportToLink(), outbound.exportJsonLink()).filter { "://" in it }) {
                val kind = link.substringBefore("://")
                val again = ProfileImport.parse(link)
                val copy = again.outbounds.singleOrNull()
                if (copy == null) { problem("share $kind gave ${again.outbounds.size} profiles ${again.messages}"); continue }
                lost(stored, copy.exportToJson(), true).forEach { problem("share $kind $it") }
            }
        }
        assertTrue(problems.joinToString("\n", "${problems.size} problems\n"), problems.isEmpty())
    }
}

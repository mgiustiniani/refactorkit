package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class KotlinStandaloneScriptSteps {
    private lateinit var root: Path
    private lateinit var toolchain: JsonObject
    private lateinit var valid: String
    private lateinit var broken: String
    private lateinit var ready: JsonObject
    private lateinit var definition: JsonObject
    private lateinit var diagnostics: JsonObject
    private lateinit var directive: JsonObject
    private lateinit var stale: JsonObject

    @Given("a saved standalone Kotlin script with local overloads and a body sentinel")
    fun savedScript() {
        val compiler = System.getenv("REFACTORKIT_KOTLIN_DRAFT_COMPILER")
        assumeTrue(!compiler.isNullOrBlank(), "Set the qualified standalone compiler configuration file")
        toolchain = Json.parseToJsonElement(Files.readString(Path.of(compiler!!))).jsonObject
        root = Files.createTempDirectory("refactorkit-standalone-script-story-")
        val sentinel = root.resolve("body-executed").toUri().toASCIIString()
        valid = """
            fun answer(value: Int): Int = value + 1
            fun answer(value: String): Int = value.length
            val seed: Int = 41
            val result: Int = /* 😀 */ answer(seed)
            if (result == 42) java.nio.file.Files.writeString(java.nio.file.Path.of(java.net.URI.create("$sentinel")), "unexpected")
        """.trimIndent() + "\n"
        broken = valid.replace("answer(seed)", "missingAnswer(seed)")
        Files.writeString(root.resolve("Demo.kts"), valid)
        Files.writeString(root.resolve("Broken.kts"), broken)
        Files.writeString(root.resolve("Directive.kts"), "@file:DependsOn(\"example.invalid:unavailable:0\")\nval seed = 41\n")
    }

    @When("the daemon reads standalone Kotlin script diagnostics and definitions")
    fun queryScript() {
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString())
                put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            fun request(path: String, kind: String, position: JsonObject? = null, digest: String? = null) =
                daemon.dispatch("kotlin.script.query", buildJsonObject {
                    put("requestId", "$path-$kind")
                    put("kind", kind); put("path", path); put("host", "standalone")
                    put("expectedSnapshotHash", snapshot)
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "saved-snapshot"); put("path", path)
                        put("contentSha256", digest ?: hash(Files.readString(root.resolve(path))))
                    })
                    put("toolchain", toolchain)
                    position?.let { put("position", it) }
                }).jsonObject
            ready = request("Demo.kts", "diagnostics")
            val call = valid.lineSequence().elementAt(3).indexOf("answer")
            definition = request("Demo.kts", "definition", position(3, call))
            diagnostics = request("Broken.kts", "diagnostics")
            directive = request("Directive.kts", "diagnostics")
            stale = request("Demo.kts", "diagnostics", digest = "0".repeat(64))
        }
    }

    @Then("the script reads attest exact saved ranges without evaluating the body")
    fun attestScript() {
        assertEquals(JsonPrimitive("ready"), ready["status"], ready.toString())
        assertEquals(JsonPrimitive("k2-psi-frontend-only"), ready["analysisMode"])
        assertEquals(0, ready.getValue("diagnostics").jsonArray.size)
        assertEquals(JsonPrimitive("ready"), definition["status"], definition.toString())
        assertEquals(ready["scriptContextHash"], definition["scriptContextHash"])
        assertEquals(JsonPrimitive(hash(valid)), definition["sourceAuthority"]?.jsonObject?.get("contentSha256"))
        assertEquals(buildJsonObject { put("Demo.kts", hash(valid)) }, definition["definitionContentSha256"])
        assertEquals(buildJsonObject {
            put("path", "Demo.kts")
            put("range", buildJsonObject { put("start", position(0, 4)); put("end", position(0, 10)) })
        }, definition.getValue("locations").jsonArray.single())
        assertEquals(JsonPrimitive("ready"), diagnostics["status"], diagnostics.toString())
        assertNotEquals(ready["scriptContextHash"], diagnostics["scriptContextHash"])
        val error = diagnostics.getValue("diagnostics").jsonArray.map { it.jsonObject }
            .single { it["code"] == JsonPrimitive("UNRESOLVED_REFERENCE") }
        val start = broken.lineSequence().elementAt(3).indexOf("missingAnswer")
        assertEquals(buildJsonObject {
            put("start", position(3, start)); put("end", position(3, start + "missingAnswer".length))
        }, error["range"])
        assertEquals(JsonPrimitive("kotlin.scriptDirectiveUnsupported"), directive["error"]?.jsonObject?.get("code"))
        assertEquals(JsonPrimitive("kotlin.scriptAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertEquals(broken, Files.readString(root.resolve("Broken.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
        Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.fileName.toString().endsWith(".class") || it.fileName.toString() == "transactions" })
        }
    }

    @After
    fun cleanup() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    private fun position(line: Int, character: Int) = buildJsonObject {
        put("line", line); put("character", character)
    }

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

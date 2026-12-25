package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.lsp.LspSession
import org.refactorkit.lsp.main as startLspStdio
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LspWorkspaceInitializationSteps {
    private lateinit var fixture: Path
    private lateinit var parameters: JsonObject
    private lateinit var savedSources: Map<Path, ByteArray>
    private lateinit var visibleSources: Set<Path>
    private lateinit var frames: List<JsonObject>
    private var duplicate: JsonRpcException? = null
    private var duplicateNotifications = 0

    @Given("an LSP initialization fixture requests {string} root URI and {string} workspace folders")
    fun prepare(root: String, folders: String) {
        fixture = Files.createTempDirectory("rk-lsp-workspace-initialize-")
        val explicit = Files.createDirectories(fixture.resolve("explicit"))
        val fallback = Files.createDirectories(fixture.resolve("folder"))
        val explicitSource = writeSource(explicit, "ExplicitChoice")
        val fallbackSource = writeSource(fallback, "FolderChoice")
        savedSources = listOf(explicitSource, fallbackSource).associateWith(Files::readAllBytes)
        parameters = buildJsonObject {
            put("processId", JsonNull)
            put("capabilities", buildJsonObject {})
            when (root) {
                "file" -> put("rootUri", explicit.toUri().toString())
                "null" -> put("rootUri", JsonNull)
                "omitted" -> Unit
                else -> error("Unexpected root URI fixture $root")
            }
            when (folders) {
                "present" -> put("workspaceFolders", buildJsonArray {
                    add(buildJsonObject {
                        put("uri", fallback.toUri().toString())
                        put("name", "folder")
                    })
                })
                "absent" -> Unit
                else -> error("Unexpected workspace folder fixture $folders")
            }
        }
    }

    @When("the client initializes that LSP session and asks for the saved document symbols")
    fun initializeAndReadSymbols() {
        val session = LspSession()
        val result = session.dispatch("initialize", parameters).jsonObject
        assertTrue(result.getValue("capabilities").jsonObject.isNotEmpty())
        readVisibleSources(session)
    }

    @When("the client sends a second initialize for {string} after the session is initialized")
    fun repeatInitialization(second: String) {
        val session = LspSession()
        session.dispatch("initialize", parameters).jsonObject.getValue("capabilities")
        session.dispatch("initialized", buildJsonObject {})
        session.onNotification = { _, _ -> duplicateNotifications++ }
        val attemptedRoot = when (second) {
            "neither" -> JsonNull
            "explicit", "folder" -> JsonPrimitive(fixture.resolve(second).toUri().toString())
            else -> error("Unexpected second root $second")
        }
        try {
            session.dispatch("initialize", buildJsonObject {
                put("rootUri", attemptedRoot)
                put("capabilities", buildJsonObject {})
            })
        } catch (rejection: JsonRpcException) {
            duplicate = rejection
        }
        readVisibleSources(session)
    }

    @Then("the duplicate is refused and the LSP session preserves {string} authority")
    fun verifyDuplicateRefused(selected: String) {
        val refusal = assertNotNull(duplicate, "A second initialize request was accepted")
        assertEquals(JsonRpcErrorCodes.INVALID_REQUEST, refusal.code)
        assertEquals(0, duplicateNotifications)
        checkWorkspace(selected)
        for (root in listOf("explicit", "folder")) {
            assertFalse(Files.exists(fixture.resolve(root).resolve(".refactorkit/transactions")))
        }
    }

    @When("the stdio client initializes and then sends initialized")
    fun initializeOverStdio() {
        val messages = ByteArrayOutputStream()
        messages.write(frame("initialize", id = 1, params = parameters))
        messages.write(frame("initialized", params = buildJsonObject {}))
        messages.write(frame("shutdown", id = 2))
        messages.write(frame("exit"))

        val response = ByteArrayOutputStream()
        synchronized(LspSession::class.java) {
            val previousIn = System.`in`
            val previousOut = System.out
            PrintStream(response, true, Charsets.UTF_8).use { output ->
                try {
                    System.setIn(ByteArrayInputStream(messages.toByteArray()))
                    System.setOut(output)
                    startLspStdio()
                } finally {
                    System.setIn(previousIn)
                    System.setOut(previousOut)
                }
            }
        }
        frames = readFrames(response.toByteArray())
    }

    @Then("the initialization result precedes the diagnostics for {string} and notifications omit request IDs")
    fun verifyStdioOrdering(selected: String) {
        assertEquals(JsonPrimitive(1), frames.first()["id"], "The first frame must be InitializeResult")
        assertNotNull(frames.first()["result"]?.jsonObject?.get("capabilities"))
        assertEquals(JsonPrimitive(2), frames.last()["id"])
        assertEquals(JsonNull, frames.last()["result"])
        val routed = savedSources.keys.filter { it.startsWith(fixture.resolve(selected)) }
        val notifications = frames.drop(1).dropLast(1)
        assertEquals(routed.size, notifications.size)
        for ((notice, source) in notifications.zip(routed)) {
            assertFalse("id" in notice, "A notification must omit the id member")
            assertEquals(JsonPrimitive("2.0"), notice["jsonrpc"])
            assertEquals(JsonPrimitive("textDocument/publishDiagnostics"), notice["method"])
            val params = notice.getValue("params").jsonObject
            assertEquals(JsonPrimitive(source.toUri().toString()), params["uri"])
            assertTrue(params.getValue("diagnostics").jsonArray.isEmpty())
        }
        savedSources.forEach { (source, bytes) -> assertContentEquals(bytes, Files.readAllBytes(source)) }
    }

    private fun frame(method: String, id: Int? = null, params: JsonObject? = null): ByteArray {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            id?.let { put("id", it) }
            params?.let { put("params", it) }
        }.toString().toByteArray(Charsets.UTF_8)
        return "Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII) + body
    }

    private fun readFrames(bytes: ByteArray): List<JsonObject> = ByteArrayInputStream(bytes).use { input ->
        buildList {
            while (input.available() > 0) {
                val header = StringBuilder()
                while (!header.endsWith("\r\n\r\n")) {
                    val byte = input.read()
                    check(byte >= 0 && header.length < 8192) { "Incomplete or oversized LSP frame header" }
                    header.append(byte.toChar())
                }
                check(header.startsWith("Content-Length: "))
                val size = header.toString().removePrefix("Content-Length: ").trim().toInt()
                check(size in 1..input.available()) { "Incomplete LSP frame body" }
                add(Json.parseToJsonElement(input.readNBytes(size).decodeToString()).jsonObject)
            }
        }
    }

    private fun readVisibleSources(session: LspSession) {
        visibleSources = savedSources.keys.filterTo(linkedSetOf()) { source ->
            val symbols: JsonElement = session.dispatch("textDocument/documentSymbol", buildJsonObject {
                put("textDocument", buildJsonObject { put("uri", source.toUri().toString()) })
            })
            if (symbols == JsonNull) {
                false
            } else {
                assertTrue(symbols.jsonArray.any {
                    it.jsonObject.getValue("name").jsonPrimitive.content == source.fileName.toString().removeSuffix(".java")
                }, symbols.toString())
                true
            }
        }
    }

    @Then("the LSP initialization exposes {string} and preserves both saved sources")
    fun checkWorkspace(selected: String) {
        assertEquals(
            savedSources.keys.filterTo(linkedSetOf()) { it.startsWith(fixture.resolve(selected)) },
            visibleSources,
        )
        savedSources.forEach { (source, bytes) -> assertContentEquals(bytes, Files.readAllBytes(source)) }
    }

    private fun writeSource(root: Path, typeName: String): Path {
        val sourceDirectory = Files.createDirectories(root.resolve("src/main/java"))
        return Files.writeString(sourceDirectory.resolve("$typeName.java"), "public class $typeName {}\n")
    }

    @After
    fun cleanFixture() {
        if (::fixture.isInitialized) {
            fixture.toFile().deleteRecursively()
        }
    }
}

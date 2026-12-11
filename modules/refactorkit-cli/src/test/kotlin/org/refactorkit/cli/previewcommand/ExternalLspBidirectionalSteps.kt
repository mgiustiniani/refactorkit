package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Workspace
import org.refactorkit.treesitter.ExternalLspAdapter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExternalLspBidirectionalSteps {
    private lateinit var root: Path
    private var adapter: ExternalLspAdapter? = null
    private var response: String? = null
    private var providerPid: Long? = null
    private var invalidMode: String? = null
    private val source = "export const value = 7;\n"

    @Given("a source-only external language server session with a saved document")
    fun start() {
        println("ExternalLspAdapter code source=${ExternalLspAdapter::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-lsp-server-request-")
        Files.writeString(root.resolve("sample.ts"), source)
        val classpath = System.getProperty("java.class.path").replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\r", "\\r").replace("\n", "\\n")
        val arguments = root.resolve("provider.args")
        Files.writeString(arguments, "-classpath\n\"$classpath\"\n")
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", executable).toAbsolutePath().toString()
        val provider = ExternalLspAdapter("typescript", listOf(java, "@$arguments", ExternalLspServerRequestFixture::class.java.name),
            requestTimeoutMillis = 15_000).also { adapter = it }
        provider.start(ProjectSnapshot(Workspace(root), emptyList(), listOf(SourceFile(Path.of("sample.ts"), source, "typescript"))))
        assertTrue(provider.isRunning, provider.lastFailure.toString())
        providerPid = assertNotNull(provider.sessionProvenance).process.pid
    }

    @When("the server sends an unsupported request with {string} before its response")
    fun query(mode: String) {
        response = requireNotNull(adapter).sendRequest("workspace/symbol", buildJsonObject { put("query", mode) }.toString())
    }

    @Then("the client refuses the server request and receives both correlated responses")
    fun verifyResponses() {
        val first = Json.parseToJsonElement(assertNotNull(response)).jsonObject
        assertEquals("verified", first.getValue("result").jsonPrimitive.content)
        val second = assertNotNull(requireNotNull(adapter).sendRequest("workspace/symbol", "{\"query\":\"followup\"}"))
        assertEquals("followup", Json.parseToJsonElement(second).jsonObject.getValue("result").jsonPrimitive.content)
        assertTrue(requireNotNull(adapter).isRunning)
    }

    @When("the server sends {string} for a pending request")
    fun invalidFrame(mode: String) {
        invalidMode = mode
        query(mode)
    }

    @Then("the external client reports a protocol failure and terminates the provider")
    fun verifyProtocolFailure() {
        assertEquals(null, response)
        val failure = assertNotNull(requireNotNull(adapter).lastFailure)
        assertEquals("semantic.protocolFailure", failure.code)
        val expected = when (invalidMode) {
            "invalid server request ID" -> "LSP server request ID is invalid"
            "oversized server request ID" -> "LSP server request ID is too large"
            "conflicting response fields" -> "LSP response must contain exactly one result or error"
            else -> error("unknown invalid frame")
        }
        assertEquals(expected, failure.message)
        assertTrue(!requireNotNull(adapter).isRunning)
    }

    @And("the external session preserves saved source bytes")
    fun verifySource() = assertEquals(source, Files.readString(root.resolve("sample.ts")))

    @After
    fun cleanup() {
        adapter?.close()
        providerPid?.let { assertTrue(!ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false)) }
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }
}

/** Small bidirectional protocol peer; the production client and framing are real. */
object ExternalLspServerRequestFixture {
    @JvmStatic fun main(args: Array<String>) {
        val input = System.`in`
        while (true) {
            val frame = readFrame(input) ?: return
            val method = frame["method"]?.jsonPrimitive?.content ?: continue
            val id = frame["id"]
            when (method) {
                "initialize" -> send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", buildJsonObject {
                    put("capabilities", buildJsonObject { put("workspaceSymbolProvider", true) })
                }) })
                "workspace/symbol" -> {
                    val mode = frame.getValue("params").jsonObject.getValue("query").jsonPrimitive.content
                    if (mode == "conflicting response fields") {
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", "invalid"); put("error", buildJsonObject { put("code", -32603); put("message", "invalid") }) })
                        continue
                    }
                    if (mode == "invalid server request ID" || mode == "oversized server request ID") {
                        val serverId = if (mode == "invalid server request ID") buildJsonObject {}
                            else JsonPrimitive("x".repeat(ExternalLspAdapter.MAX_FRAME_BYTES - 60))
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", serverId); put("method", "x") })
                        continue
                    }
                    if (mode != "followup") {
                        val serverId = if (mode == "matching number") id!! else JsonPrimitive("server-😀")
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", serverId); put("method", "workspace/configuration"); put("params", buildJsonObject { put("items", buildJsonArray {}) }) })
                        val reply = readFrame(input) ?: return
                        check(reply["id"] == serverId && reply["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int == -32601)
                    }
                    send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", if (mode == "followup") "followup" else "verified") })
                }
                "shutdown" -> send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", JsonNull) })
                "exit" -> return
            }
        }
    }

    private fun send(frame: JsonObject) {
        val bytes = frame.toString().toByteArray(Charsets.UTF_8)
        System.out.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        System.out.write(bytes)
        System.out.flush()
    }

    private fun readFrame(input: InputStream): JsonObject? {
        var length = -1
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
        check(length >= 0)
        return Json.parseToJsonElement(input.readNBytes(length).toString(Charsets.UTF_8)).jsonObject
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return null
            if (value == '\n'.code) return bytes.toString(Charsets.US_ASCII).removeSuffix("\r")
            bytes.write(value)
        }
    }
}

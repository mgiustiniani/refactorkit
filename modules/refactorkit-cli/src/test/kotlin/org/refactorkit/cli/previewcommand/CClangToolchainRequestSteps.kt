package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.lsp.LspSession
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CClangToolchainRequestSteps {
    private lateinit var workspace: Path
    private lateinit var selectedField: String
    private lateinit var error: JsonObject
    private val source = "int main(void) { return 0; }\n"

    @Given("a saved C source for toolchain request validation")
    fun prepare() {
        workspace = Files.createTempDirectory("rk-c-toolchain-request-")
        Files.writeString(workspace.resolve("main.c"), source)
    }

    @When("the {string} C preview receives {string} for {string}")
    fun request(surface: String, input: String, field: String) {
        selectedField = field
        val malformed = when (input) {
            "object" -> JsonObject(emptyMap())
            "array" -> JsonArray(emptyList())
            "null" -> JsonNull
            "blank" -> JsonPrimitive(" ")
            "number" -> JsonPrimitive(17)
            "boolean" -> JsonPrimitive(true)
            else -> error("Unknown toolchain test input: $input")
        }
        val params = buildJsonObject {
            put("languageId", "c")
            put("operation", "formatFile")
            put("arguments", buildJsonObject { put("file", "main.c") })
            for (name in listOf("clang", "clangd", "clangFormat")) {
                put(name, if (name == field) malformed else JsonPrimitive(workspace.resolve("unavailable-$name").toString()))
            }
        }
        error = when (surface) {
            "daemon" -> DaemonSession().use { session ->
                session.dispatch("project.open", buildJsonObject { put("root", workspace.toString()) })
                refusal { session.dispatch("c.preview", params) }
            }
            "MCP" -> McpSession().use { session ->
                session.dispatch("tools/call", tool("project_scan", buildJsonObject { put("root", workspace.toString()) }))
                val response = session.dispatch("tools/call", tool("preview_refactoring", params)).jsonObject
                assertTrue(response.getValue("isError").jsonPrimitive.boolean, response.toString())
                response.getValue("structuredContent").jsonObject.getValue("error").jsonObject
            }
            "LSP" -> {
                val session = LspSession()
                session.dispatch("initialize", buildJsonObject { put("rootUri", workspace.toUri().toString()) })
                try {
                    refusal {
                        session.dispatch("workspace/executeCommand", buildJsonObject {
                            put("command", "refactorkit.c.preview")
                            put("arguments", buildJsonArray { add(params) })
                        })
                    }
                } finally {
                    session.dispatch("shutdown", null)
                }
            }
            else -> error("Unknown preview surface: $surface")
        }
    }

    @Then("the C preview refuses the exact toolchain field and preserves the workspace")
    fun refuseMalformedField() {
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, error.getValue("code").jsonPrimitive.int)
        assertEquals(buildJsonObject {
            put("refusalCode", "c.toolchainConfigurationInvalid")
            put("field", selectedField)
        }, error["data"], error.toString())
        assertEquals(source, Files.readString(workspace.resolve("main.c")))
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
    }

    private fun refusal(action: () -> Unit): JsonObject {
        val failure = assertFailsWith<JsonRpcException> { action() }
        return buildJsonObject {
            put("code", failure.code)
            put("message", failure.message)
            failure.data?.let { put("data", it) }
        }
    }

    private fun tool(name: String, params: JsonObject): JsonObject = buildJsonObject {
        put("name", name)
        put("arguments", params)
    }

    @After
    fun cleanup() {
        if (::workspace.isInitialized) Files.walk(workspace).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}

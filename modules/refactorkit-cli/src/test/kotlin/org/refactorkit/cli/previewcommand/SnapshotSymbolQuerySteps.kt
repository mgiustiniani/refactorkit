package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class SnapshotSymbolQuerySteps {
    private val daemon = DaemonSession()
    private val mcp = McpSession()
    private var workspace: Path? = null
    private lateinit var source: Path
    private val symbol = "example.Example#calculate(int)"
    private val sourceText = """
        package example;
        public class Example {
            int calculate(int value) { return value + 1; }
            int call() { return calculate(41); }
        }
    """.trimIndent() + "\n"

    @Given("a saved Java project and an unstarted TypeScript provider")
    fun openProject() {
        val root = Files.createTempDirectory("rk-symbol-queries-").also { workspace = it }
        source = root.resolve("src/main/java/example/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, sourceText)
        daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
        assertFalse(mcpTool("project_scan", buildJsonObject { put("root", root.toString()) }).isError)
    }

    @When("daemon and MCP search and navigate symbols by ID in their saved snapshots")
    fun navigate() {
        val search = buildJsonObject { put("query", "calculate") }
        val selection = buildJsonObject { put("symbol", symbol) }
        assertTrue(daemon.dispatch("symbol.search", search).jsonArray.any { it.jsonObject["id"] == JsonPrimitive(symbol) })
        assertEquals(JsonPrimitive(3), daemon.dispatch("symbol.definition", selection).jsonObject["line"])
        val references = daemon.dispatch("symbol.references", selection).jsonArray
        assertEquals(listOf(JsonPrimitive(4)), references.map { it.jsonObject["line"] })
        val searchResult = mcpTool("symbol_search", search)
        val definition = mcpTool("symbol_definition", selection)
        val usages = mcpTool("symbol_references", selection)
        listOf(searchResult, definition, usages).forEach { assertFalse(it.isError) }
        assertContains(searchResult.text, symbol)
        assertContains(definition.text, "Example.java:3")
        assertContains(usages.text, "Example.java:4")
    }

    @Then("each protocol preserves its Java results and refuses the unstarted provider")
    fun verifyAuthority() {
        val query = buildJsonObject { put("languageId", "typescript"); put("query", "calculate") }
        val refused = assertFailsWith<JsonRpcException> { daemon.dispatch("symbol.search", query) }
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, refused.code)
        assertContains(refused.message.orEmpty(), "call typescript.semantic.start")
        val tool = mcpTool("symbol_search", query)
        assertTrue(tool.isError)
        assertContains(tool.text, "call typescript_semantic_start")
        assertEquals(sourceText, Files.readString(source))
    }

    private fun mcpTool(name: String, args: JsonObject): JsonObject =
        mcp.dispatch("tools/call", buildJsonObject { put("name", name); put("arguments", args) }).jsonObject

    private val JsonObject.isError: Boolean get() = getValue("isError").jsonPrimitive.boolean
    private val JsonObject.text: String
        get() = getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content

    @After
    fun close() {
        mcp.close()
        daemon.close()
        workspace?.toFile()?.deleteRecursively()
    }
}

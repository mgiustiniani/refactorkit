package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.mcp.McpSession
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class McpSnapshotContextSteps {
    private val mcp = lazy { McpSession() }
    private val session: McpSession get() = mcp.value
    private var root: Path? = null
    private lateinit var declaration: Path
    private lateinit var caller: Path
    private val declarationText = "package example;\npublic class TargetAlpha {}\n"
    private val originalCaller = "package example;\nclass Caller { TargetAlpha value; }\n"
    private val changedCaller = "package example;\nclass Caller { String value; }\n"
    private lateinit var resource: String
    private lateinit var bundle: String
    private lateinit var missing: String

    @Given("an MCP snapshot with a Java class and a saved caller")
    fun captureSnapshot() {
        println("mcpSource=${McpSession::class.java.protectionDomain.codeSource.location}")
        val directory = Files.createTempDirectory("refactorkit-mcp-context-").also { root = it }
        val source = directory.resolve("src/main/java/example")
        Files.createDirectories(source)
        declaration = source.resolve("TargetAlpha.java")
        caller = source.resolve("Caller.java")
        Files.writeString(declaration, declarationText)
        Files.writeString(caller, originalCaller)
        val scan = tool("project_scan", buildJsonObject { put("root", directory.toString()) })
        assertFalse(scan["isError"]!!.jsonPrimitive.content.toBoolean())
    }

    @When("the saved caller changes after that snapshot")
    fun changeCaller() {
        Files.writeString(caller, changedCaller)
        resource = resource("symbol://example.TargetAlpha")
        bundle = tool("generate_context_bundle", buildJsonObject {
            put("query", "TargetAlpha")
            put("maxSymbols", "1")
        })["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        missing = resource("symbol://example.Missing")
    }

    @Then("the symbol resource and context bundle retain the captured definition and reference")
    fun capturedResults() {
        assertContains(resource, "CLASS example.TargetAlpha")
        assertContains(resource, "Definition: src/main/java/example/TargetAlpha.java:2")
        assertContains(resource, "src/main/java/example/Caller.java:2")
        assertContains(bundle, "CLASS example.TargetAlpha at src/main/java/example/TargetAlpha.java:2")
        assertContains(bundle, "src/main/java/example/Caller.java:2")
    }

    @And("MCP reports an unknown symbol while preserving the changed source")
    fun preservesSources() {
        assertEquals("Symbol not found: example.Missing", missing)
        assertEquals(declarationText, Files.readString(declaration))
        assertEquals(changedCaller, Files.readString(caller))
    }

    private fun resource(uri: String): String = session.dispatch("resources/read", buildJsonObject { put("uri", uri) })
        .jsonObject["contents"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content

    private fun tool(name: String, arguments: JsonObject): JsonObject = session.dispatch("tools/call", buildJsonObject {
        put("name", name)
        put("arguments", arguments)
    }).jsonObject

    @After
    fun cleanup() {
        if (mcp.isInitialized()) mcp.value.close()
        root?.let { directory ->
            Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(path: Path, failure: IOException?): FileVisitResult {
                    if (failure != null) throw failure
                    Files.delete(path)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}

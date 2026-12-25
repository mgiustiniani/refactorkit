package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.lsp.LspSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JavaLspMakeStaticRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalBytes: ByteArray
    private lateinit var action: JsonObject
    private lateinit var session: LspSession

    @Given("an isolated Java LSP workspace with method shape {string}")
    fun createWorkspace(shape: String) {
        root = Files.createTempDirectory("rk-lsp-make-static-registry-").also(roots::add)
        Files.writeString(
            root.resolve("pom.xml"),
            """<project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>lsp-make-static</artifactId><version>1</version>
            </project>
            """.trimIndent(),
        )
        val body = when (shape) {
            "isolated" -> """
                package example;
                public class Calculator {
                    private int compute(int value) { return value + 1; }
                }
            """.trimIndent() + "\n"
            "instance-dependent" -> """
                package example;
                public class Calculator {
                    private final int offset = 1;
                    private int compute(int value) { return this.offset + value; }
                }
            """.trimIndent() + "\n"
            else -> error("unexpected make-static method shape: $shape")
        }
        source = root.resolve("src/main/java/example/Calculator.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, body)
        originalBytes = Files.readAllBytes(source)

        session = LspSession()
        session.dispatch("initialize", buildJsonObject {
            put("rootUri", root.toUri().toString())
            put("capabilities", buildJsonObject {
                put("workspace", buildJsonObject {
                    put("workspaceEdit", buildJsonObject { put("documentChanges", true) })
                })
            })
        })
        session.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", source.toUri().toString())
                put("languageId", "java")
                put("version", 1)
                put("text", body)
            })
        })
    }

    @When("the LSP requests the make-static action at the method declaration")
    fun requestMakeStaticAction() {
        val text = Files.readString(source)
        val offset = text.indexOf("compute")
        check(offset >= 0) { "fixture does not contain the selected method" }
        val line = text.take(offset).count { it == '\n' }
        val lineStart = text.lastIndexOf('\n', offset).let { if (it < 0) 0 else it + 1 }
        val character = offset - lineStart + 1
        val result = session.dispatch("textDocument/codeAction", buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", source.toUri().toString()) })
            put("range", buildJsonObject {
                put("start", buildJsonObject { put("line", line); put("character", character) })
                put("end", buildJsonObject { put("line", line); put("character", character) })
            })
            put("context", buildJsonObject { put("diagnostics", buildJsonArray { }) })
        }).jsonArray
        action = result.map { it.jsonObject }.single { it.getValue("title").jsonPrimitive.content == "RefactorKit: Make compute static" }
    }

    @Then("the LSP make-static action is {string} with registered Java authority")
    fun verifyAction(outcome: String) {
        when (outcome) {
            "available" -> {
                assertNotNull(action["edit"], "eligible method should expose a workspace edit")
                assertFalse(action.containsKey("disabled"), "eligible method must not be disabled")
                val data = action.getValue("data").jsonObject
                assertEquals("JDT_BINDING", data.getValue("evidence").jsonPrimitive.content)
                assertEquals("client-managed", data.getValue("editOwnership").jsonPrimitive.content)
                assertEquals("false", data.getValue("rollbackAvailable").jsonPrimitive.content)
                val edit = action.getValue("edit").jsonObject
                val documentChanges = edit["documentChanges"]?.jsonArray.orEmpty()
                val insertedStatic = documentChanges.flatMap { change ->
                    change.jsonObject["edits"]?.jsonArray.orEmpty().map { it.jsonObject }
                }.any { it.getValue("newText").jsonPrimitive.content.contains("static") }
                assertTrue(insertedStatic, "registered proposal did not include the static modifier")
            }
            "disabled" -> {
                assertFalse(action.containsKey("edit"), "ineligible method must not expose an edit")
                val reason = action.getValue("disabled").jsonObject.getValue("reason").jsonPrimitive.content
                assertTrue(reason.isNotBlank(), "disabled action must explain the semantic refusal")
            }
            else -> error("unexpected expected outcome: $outcome")
        }
    }

    @And("the source remains unchanged and no managed transaction is created")
    fun verifyReadOnlyClientManagedBehavior() {
        assertTrue(Files.readAllBytes(source).contentEquals(originalBytes))
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @After
    fun cleanup() {
        roots.forEach { path ->
            if (Files.exists(path)) {
                Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
        roots.clear()
    }
}

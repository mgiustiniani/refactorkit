package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
import kotlin.test.assertTrue

class JavaLspRenameRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalBytes: ByteArray
    private lateinit var session: LspSession
    private lateinit var renameResult: JsonObject
    private lateinit var selectedOperation: String
    private lateinit var expectedNewName: String

    @Given("a Java LSP workspace with registered rename targets")
    fun createWorkspace() {
        root = Files.createTempDirectory("rk-lsp-rename-registry-").also(roots::add)
        Files.writeString(
            root.resolve("pom.xml"),
            """<project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>lsp-rename</artifactId><version>1</version>
            </project>
            """.trimIndent(),
        )
        source = root.resolve("src/main/java/example/Calculator.java")
        Files.createDirectories(source.parent)
        Files.writeString(
            source,
            """package example;
                public class Calculator {
                    static class Counter {}
                    String execute(String value) { return value; }
                    String call() { return execute("ok"); }
                }
            """.trimIndent() + "\n",
        )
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
    }

    @When("the LSP requests the registered {string} rename at its declaration")
    fun requestRename(operation: String) {
        selectedOperation = operation
        val sourceText = Files.readString(source)
        val (selectedName, newName) = when (operation) {
            "renameClass" -> "Counter" to "Meter"
            "renameMember" -> "execute" to "runNow"
            else -> error("unexpected rename operation: $operation")
        }
        expectedNewName = newName
        val offset = sourceText.indexOf(selectedName)
        check(offset >= 0) { "fixture does not contain $selectedName" }
        val line = sourceText.take(offset).count { it == '\n' }
        val lineStart = sourceText.lastIndexOf('\n', offset).let { if (it < 0) 0 else it + 1 }
        val character = offset - lineStart + 1
        renameResult = session.dispatch("textDocument/rename", buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", source.toUri().toString()) })
            put("position", buildJsonObject {
                put("line", line)
                put("character", character)
            })
            put("newName", newName)
        }).jsonObject
    }

    @Then("the LSP returns a JDT-backed client-managed edit for {string}")
    fun verifyRenameResult(operation: String) {
        assertEquals(selectedOperation, operation)
        assertEquals(operation, renameResult.getValue("operation").jsonPrimitive.content)
        assertEquals("PREVIEW", renameResult.getValue("status").jsonPrimitive.content)
        assertEquals("JDT_BINDING", renameResult.getValue("evidence").jsonPrimitive.content)
        assertEquals("client-managed", renameResult.getValue("refactorkitEditOwnership").jsonPrimitive.content)
        assertEquals(false, renameResult.getValue("refactorkitRollbackAvailable").jsonPrimitive.content.toBoolean())
        assertEquals(true, renameResult.getValue("refactorkitDocumentVersionsChecked").jsonPrimitive.content.toBoolean())
        val changes = renameResult.getValue("documentChanges").jsonArray
        assertTrue(changes.isNotEmpty(), "LSP returned no document changes")
        assertTrue(
            changes.flatMap(::textEdits).any { it.getValue("newText").jsonPrimitive.content.contains(expectedNewName) },
            "JDT workspace edit did not include the requested rename",
        )
    }

    @And("the saved source remains unchanged and the LSP creates no managed transaction")
    fun verifyNoManagedWrite() {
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

    private fun textEdits(change: JsonElement): List<JsonObject> =
        (change as? JsonObject)?.get("edits")?.let { edits -> edits.jsonArray.map { it.jsonObject } }.orEmpty()
}

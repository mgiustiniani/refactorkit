package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.lsp.LspSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaLspExtractVariableRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var sourceText: String
    private lateinit var originalBytes: ByteArray
    private lateinit var session: LspSession
    private lateinit var workspaceEdit: JsonObject
    private lateinit var range: ExtractRange

    private data class ExtractRange(val startLine: Int, val startCharacter: Int, val endLine: Int, val endCharacter: Int)
    private data class EditShape(
        val startLine: Int,
        val startCharacter: Int,
        val endLine: Int,
        val endCharacter: Int,
        val newText: String,
    )

    @Given("an isolated LSP Java workspace with an open extract-variable source")
    fun createWorkspace() {
        root = Files.createTempDirectory("rk-lsp-extract-variable-registry-").also(roots::add)
        Files.writeString(root.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>lsp-extract-variable</artifactId><version>1</version>
              <properties><maven.compiler.release>21</maven.compiler.release></properties>
            </project>
        """.trimIndent())
        source = root.resolve("src/main/java/example/Numbers.java")
        Files.createDirectories(source.parent)
        sourceText = "package example;\npublic class Numbers {\n    int sum(int left, int right) {\n        int value = left + right;\n        return value;\n    }\n}\n"
        Files.writeString(source, sourceText)
        originalBytes = Files.readAllBytes(source)
        val line = sourceText.lines()[3]
        val start = line.indexOf("left + right")
        assertTrue(start >= 0)
        range = ExtractRange(3, start, 3, start + "left + right".length)

        session = LspSession()
        session.dispatch("initialize", buildJsonObject {
            put("rootUri", root.toUri().toString())
            put("capabilities", buildJsonObject {
                put("workspace", buildJsonObject {
                    put("workspaceEdit", buildJsonObject { put("documentChanges", true) })
                })
            })
        })
        session.dispatch("initialized", JsonObject(emptyMap()))
        session.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", source.toUri().toString())
                put("languageId", "java")
                put("version", 1)
                put("text", sourceText)
            })
        })
    }

    @When("the LSP executes registered extractVariable for the selected expression")
    fun executeExtractVariable() {
        val sdkHome = Path.of(System.getProperty("java.home")).toAbsolutePath().normalize()
        workspaceEdit = session.dispatch("workspace/executeCommand", buildJsonObject {
            put("command", "refactorkit.extractVariable")
            put("arguments", buildJsonArray {
                add(buildJsonObject {
                    put("file", root.relativize(source).toString())
                    put("sdkHome", sdkHome.toString())
                    put("name", "combined")
                    put("range", buildJsonObject {
                        put("start", buildJsonObject { put("line", range.startLine); put("character", range.startCharacter) })
                        put("end", buildJsonObject { put("line", range.endLine); put("character", range.endCharacter) })
                    })
                })
            })
        }).jsonObject
    }

    @Then("the returned edit matches the registered Java extractVariable plan")
    fun compareRegisteredPlan() {
        val snapshot = JavaProjectScanner().scan(root)
        val plan = JvmLanguageAdapters.applyJavaRefactoring(
            JvmLanguageAdapters.registry(JavaLanguageAdapter(), KotlinLanguageAdapter()),
            RefactoringRequest(
                operation = "extractVariable",
                arguments = mapOf(
                    "file" to root.relativize(source).toString(),
                    "startLine" to range.startLine.toString(),
                    "startCharacter" to range.startCharacter.toString(),
                    "endLine" to range.endLine.toString(),
                    "endCharacter" to range.endCharacter.toString(),
                    "name" to "combined",
                ),
                snapshot = snapshot,
            ),
        )
        assertEquals(PatchStatus.PREVIEW, plan.status, plan.summary)
        assertEquals("extractVariable", workspaceEdit.getValue("operation").jsonPrimitive.content)
        val expected = WorkspaceEditSimulator.normalize(plan.workspaceEdit).edits
            .filterIsInstance<FileEdit.Modify>()
            .single { it.path.normalize() == root.relativize(source).normalize() }
            .textEdits.map { edit ->
                EditShape(edit.range.start.line, edit.range.start.character, edit.range.end.line, edit.range.end.character, edit.newText)
            }
        val documentChanges = workspaceEdit.getValue("documentChanges").jsonArray
        val change = documentChanges.single().jsonObject
        assertEquals(1, change.getValue("textDocument").jsonObject.getValue("version").jsonPrimitive.content.toInt())
        val actual = change.getValue("edits").jsonArray.map { editElement ->
            val edit = editElement.jsonObject
            val editRange = edit.getValue("range").jsonObject
            val start = editRange.getValue("start").jsonObject
            val end = editRange.getValue("end").jsonObject
            EditShape(
                start.getValue("line").jsonPrimitive.content.toInt(),
                start.getValue("character").jsonPrimitive.content.toInt(),
                end.getValue("line").jsonPrimitive.content.toInt(),
                end.getValue("character").jsonPrimitive.content.toInt(),
                edit.getValue("newText").jsonPrimitive.content,
            )
        }
        assertTrue(expected.isNotEmpty(), "registered extractVariable plan should contain edits")
        assertEquals(expected, actual)
        assertEquals("client-managed", workspaceEdit.getValue("refactorkitEditOwnership").jsonPrimitive.content)
        assertFalse(workspaceEdit.getValue("refactorkitManagedApplyAvailable").jsonPrimitive.content.toBoolean())
    }

    @And("the source bytes remain unchanged with no managed transaction")
    fun verifyReadOnlyBehavior() {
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

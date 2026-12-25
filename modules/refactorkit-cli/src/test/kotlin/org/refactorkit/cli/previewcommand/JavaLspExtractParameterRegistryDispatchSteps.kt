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
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaBoundContextResolution
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectContextRequest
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

class JavaLspExtractParameterRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var sourceText: String
    private lateinit var originalBytes: ByteArray
    private lateinit var session: LspSession
    private lateinit var edit: JsonObject
    private lateinit var selection: SourceRange

    private data class EditShape(
        val startLine: Int,
        val startCharacter: Int,
        val endLine: Int,
        val endCharacter: Int,
        val newText: String,
    )

    @Given("an isolated LSP Java workspace with an open extract-parameter source")
    fun createWorkspace() {
        root = Files.createTempDirectory("rk-lsp-extract-parameter-registry-").also(roots::add)
        Files.writeString(root.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>extract-parameter</artifactId><version>1</version>
              <properties><maven.compiler.release>21</maven.compiler.release></properties>
            </project>
        """.trimIndent())
        source = root.resolve("src/main/java/example/Calculator.java")
        Files.createDirectories(source.parent)
        sourceText = "package example;\nclass Calculator {\n    private static int helper(int base) {\n        return base + 1;\n    }\n    static int call(int value) {\n        return helper(value);\n    }\n}\n"
        Files.writeString(source, sourceText)
        originalBytes = Files.readAllBytes(source)
        val expressionLine = sourceText.lines().indexOfFirst { "return base + 1;" in it }
        val start = sourceText.lines()[expressionLine].indexOf("base + 1")
        assertTrue(start >= 0)
        selection = SourceRange(
            SourcePosition(expressionLine, start),
            SourcePosition(expressionLine, start + "base + 1".length),
        )

        session = LspSession()
        session.dispatch("initialize", buildJsonObject {
            put("rootUri", root.toUri().toString())
            put("capabilities", buildJsonObject {
                put("workspace", buildJsonObject { put("workspaceEdit", buildJsonObject { put("documentChanges", true) }) })
            })
        })
        session.dispatch("initialized", JsonObject(emptyMap()))
        session.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", source.toUri().toString())
                put("languageId", "java")
                put("version", 3)
                put("text", sourceText)
            })
        })
    }

    @When("the LSP executes registered extractParameter for the selected expression")
    fun executeExtractParameter() {
        val sdkHome = Path.of(System.getProperty("java.home")).toAbsolutePath().normalize()
        edit = session.dispatch("workspace/executeCommand", buildJsonObject {
            put("command", "refactorkit.extractParameter")
            put("arguments", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("file", root.relativize(source).toString())
                    put("sdkHome", sdkHome.toString())
                    put("name", "delta")
                    put("range", buildJsonObject {
                        put("start", buildJsonObject { put("line", selection.start.line); put("character", selection.start.character) })
                        put("end", buildJsonObject { put("line", selection.end.line); put("character", selection.end.character) })
                    })
                })
            })
        }).jsonObject
    }

    @Then("the returned edit matches the registered Java extractParameter plan")
    fun compareRegisteredPlan() {
        val scanner = JavaProjectScanner()
        val saved = scanner.scan(root)
        val sdkHome = Path.of(System.getProperty("java.home")).toAbsolutePath().normalize()
        val authority = JavaBoundContext.acquire(JavaProjectContextRequest(saved.hash, sdkHome), { scanner.scan(root) })
        assertTrue(authority is JavaBoundContextResolution.Available, authority.toString())
        val snapshot = (authority as JavaBoundContextResolution.Available).context.snapshot
        val plan = JvmLanguageAdapters.applyJavaRefactoring(
            JvmLanguageAdapters.registry(JavaLanguageAdapter(), KotlinLanguageAdapter()),
            RefactoringRequest(
                operation = "extractParameter",
                arguments = mapOf(
                    "file" to root.relativize(source).toString(),
                    "startLine" to selection.start.line.toString(),
                    "startCharacter" to selection.start.character.toString(),
                    "endLine" to selection.end.line.toString(),
                    "endCharacter" to selection.end.character.toString(),
                    "name" to "delta",
                ),
                snapshot = snapshot,
            ),
        )
        assertEquals(PatchStatus.PREVIEW, plan.status, plan.summary)
        assertEquals("extractParameter", edit.getValue("operation").jsonPrimitive.content)
        val expected = WorkspaceEditSimulator.normalize(plan.workspaceEdit).edits
            .filterIsInstance<FileEdit.Modify>()
            .single { it.path.normalize() == root.relativize(source).normalize() }
            .textEdits.map { e -> EditShape(e.range.start.line, e.range.start.character, e.range.end.line, e.range.end.character, e.newText) }
        val change = edit.getValue("documentChanges").jsonArray.single().jsonObject
        assertEquals(3, change.getValue("textDocument").jsonObject.getValue("version").jsonPrimitive.content.toInt())
        val actual = change.getValue("edits").jsonArray.map { node ->
            val item = node.jsonObject
            val range = item.getValue("range").jsonObject
            val start = range.getValue("start").jsonObject
            val end = range.getValue("end").jsonObject
            EditShape(
                start.getValue("line").jsonPrimitive.content.toInt(),
                start.getValue("character").jsonPrimitive.content.toInt(),
                end.getValue("line").jsonPrimitive.content.toInt(),
                end.getValue("character").jsonPrimitive.content.toInt(),
                item.getValue("newText").jsonPrimitive.content,
            )
        }
        assertTrue(expected.isNotEmpty(), plan.summary)
        assertEquals(expected, actual)
        assertEquals("client-managed", edit.getValue("refactorkitEditOwnership").jsonPrimitive.content)
        assertFalse(edit.getValue("refactorkitManagedApplyAvailable").jsonPrimitive.content.toBoolean())
    }

    @And("the parameter proposal leaves saved source bytes unchanged without a transaction journal")
    fun verifyReadOnlyBehavior() {
        assertTrue(Files.readAllBytes(source).contentEquals(originalBytes))
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @After
    fun cleanup() {
        roots.forEach { path ->
            if (Files.exists(path)) Files.walk(path).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }
}

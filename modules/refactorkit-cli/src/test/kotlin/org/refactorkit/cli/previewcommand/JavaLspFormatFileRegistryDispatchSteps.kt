package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringEvidence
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
import kotlin.test.assertTrue

class JavaLspFormatFileRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalBytes: ByteArray
    private lateinit var response: JsonArray
    private lateinit var session: LspSession

    private data class EditShape(
        val startLine: Int,
        val startCharacter: Int,
        val endLine: Int,
        val endCharacter: Int,
        val newText: String,
    )

    @Given("an isolated LSP Java workspace with a source file suitable for formatting")
    fun createWorkspace() {
        root = Files.createTempDirectory("rk-lsp-format-file-registry-").also(roots::add)
        Files.writeString(
            root.resolve("pom.xml"),
            """<project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>lsp-format-file</artifactId><version>1</version>
            </project>
            """.trimIndent(),
        )
        source = root.resolve("src/main/java/example/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, "package example;\npublic class Example{void run(){int value=1;}}\n")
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

    @When("the LSP requests document formatting for that file")
    fun requestFormatting() {
        response = session.dispatch("textDocument/formatting", buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", source.toUri().toString()) })
        }).jsonArray
    }

    @Then("the returned edits match the registered Java formatFile result")
    fun verifyRegisteredFormattingResult() {
        val snapshot = JavaProjectScanner().scan(root)
        val java = JavaLanguageAdapter()
        val plan = JvmLanguageAdapters.applyJavaRefactoring(
            JvmLanguageAdapters.registry(java, KotlinLanguageAdapter()),
            RefactoringRequest(
                operation = "formatFile",
                arguments = mapOf("file" to root.relativize(source).toString()),
                snapshot = snapshot,
            ),
        )
        assertEquals(PatchStatus.PREVIEW, plan.status, plan.summary)
        assertEquals(RefactoringEvidence.STRUCTURAL, plan.evidence)
        val expected = WorkspaceEditSimulator.normalize(plan.workspaceEdit).edits
            .filterIsInstance<FileEdit.Modify>()
            .single { it.path.normalize() == root.relativize(source).normalize() }
            .textEdits
            .map { edit ->
                EditShape(
                    edit.range.start.line,
                    edit.range.start.character,
                    edit.range.end.line,
                    edit.range.end.character,
                    edit.newText,
                )
            }
        val actual = response.map { edit ->
            val json = edit.jsonObject
            val range = json.getValue("range").jsonObject
            val start = range.getValue("start").jsonObject
            val end = range.getValue("end").jsonObject
            EditShape(
                start.getValue("line").jsonPrimitive.content.toInt(),
                start.getValue("character").jsonPrimitive.content.toInt(),
                end.getValue("line").jsonPrimitive.content.toInt(),
                end.getValue("character").jsonPrimitive.content.toInt(),
                json.getValue("newText").jsonPrimitive.content,
            )
        }
        assertTrue(actual.isNotEmpty(), "formatting should return edits for the deliberately compact source")
        assertEquals(expected, actual)
    }

    @And("the LSP leaves workspace bytes and managed transaction state unchanged")
    fun verifyReadOnlyClientManagedBehavior() {
        assertTrue(Files.readAllBytes(source).contentEquals(originalBytes))
        assertTrue(!Files.exists(root.resolve(".refactorkit/transactions")))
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

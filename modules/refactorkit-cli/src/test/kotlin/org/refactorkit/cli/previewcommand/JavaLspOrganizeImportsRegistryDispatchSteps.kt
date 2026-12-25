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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JavaLspOrganizeImportsRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalBytes: ByteArray
    private lateinit var workspaceEdit: JsonObject
    private lateinit var session: LspSession

    private data class EditShape(
        val startLine: Int,
        val startCharacter: Int,
        val endLine: Int,
        val endCharacter: Int,
        val newText: String,
    )

    @Given("an isolated LSP Java workspace with unsorted used imports")
    fun createWorkspace() {
        root = Files.createTempDirectory("rk-lsp-organize-imports-registry-").also(roots::add)
        Files.writeString(
            root.resolve("pom.xml"),
            """<project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>lsp-organize-imports</artifactId><version>1</version>
            </project>
            """.trimIndent(),
        )
        source = root.resolve("src/main/java/example/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(
            source,
            "package example;\n" +
                "import java.util.List;\n" +
                "import java.util.ArrayList;\n" +
                "import java.util.Set;\n" +
                "public class Example { private List<String> values = new ArrayList<>(); }\n",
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

    @When("the LSP executes single-file organizeImports for that source")
    fun executeOrganizeImports() {
        workspaceEdit = session.dispatch("workspace/executeCommand", buildJsonObject {
            put("command", "refactorkit.organizeImports")
            put("arguments", buildJsonArray {
                add(buildJsonObject { put("file", root.relativize(source).toString()) })
            })
        }).jsonObject
    }

    @Then("the returned edit matches the registered Java organizeImports result")
    fun verifyRegisteredOrganizeImportsResult() {
        val snapshot = JavaProjectScanner().scan(root)
        val registeredPlan = JvmLanguageAdapters.applyJavaRefactoring(
            JvmLanguageAdapters.registry(JavaLanguageAdapter(), KotlinLanguageAdapter()),
            RefactoringRequest(
                operation = "organizeImports",
                arguments = mapOf("file" to root.relativize(source).toString()),
                snapshot = snapshot,
            ),
        )
        assertEquals(PatchStatus.PREVIEW, registeredPlan.status, registeredPlan.summary)
        val expectedModify = WorkspaceEditSimulator.normalize(registeredPlan.workspaceEdit).edits
            .filterIsInstance<FileEdit.Modify>()
            .singleOrNull { it.path.normalize() == root.relativize(source).normalize() }
        assertNotNull(
            expectedModify,
            "registered modify paths did not contain ${root.relativize(source)}: " +
                "edits=${registeredPlan.workspaceEdit.edits}, summary=${registeredPlan.summary}, " +
                "warnings=${registeredPlan.warnings}, files=${snapshot.files.map { it.path to it.content }}",
        )
        val expected = expectedModify.textEdits
            .map { edit ->
                EditShape(
                    edit.range.start.line,
                    edit.range.start.character,
                    edit.range.end.line,
                    edit.range.end.character,
                    edit.newText,
                )
            }
        val changes = workspaceEdit["documentChanges"]?.jsonArray ?: error("expected documentChanges workspace edit")
        val actual = changes.flatMap { change ->
            change.jsonObject["edits"]?.jsonArray.orEmpty().map { edit ->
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
        }
        assertTrue(actual.isNotEmpty(), "unsorted imports should produce a workspace edit")
        assertEquals(expected, actual)
        assertTrue(actual.any { it.newText.contains("import java.util.ArrayList;") })
    }

    @And("the original bytes remain on disk and no managed transaction is recorded")
    fun verifyReadOnlyClientManagedBehavior() {
        assertTrue(Files.readAllBytes(source).contentEquals(originalBytes))
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
        assertNotNull(workspaceEdit["refactorkitPlanId"])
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

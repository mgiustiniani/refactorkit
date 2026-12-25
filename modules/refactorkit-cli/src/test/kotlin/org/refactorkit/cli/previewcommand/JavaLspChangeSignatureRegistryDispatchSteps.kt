package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SymbolId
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

class JavaLspChangeSignatureRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalBytes: ByteArray
    private lateinit var session: LspSession
    private lateinit var workspaceEdit: kotlinx.serialization.json.JsonObject
    private lateinit var spec: SignatureCase

    private data class SignatureCase(
        val operation: String,
        val command: String,
        val symbol: String,
        val arguments: Map<String, String>,
        val sourceText: String,
    )

    private data class EditShape(
        val startLine: Int,
        val startCharacter: Int,
        val endLine: Int,
        val endCharacter: Int,
        val newText: String,
    )

    @Given("an isolated LSP Java workspace for signature case {string}")
    fun createWorkspace(caseName: String) {
        spec = signatureCase(caseName)
        root = Files.createTempDirectory("rk-lsp-signature-registry-").also(roots::add)
        Files.writeString(
            root.resolve("pom.xml"),
            """<project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>lsp-change-signature</artifactId><version>1</version>
            </project>
            """.trimIndent(),
        )
        source = root.resolve("src/main/java/example/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, spec.sourceText)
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

    @When("the LSP executes registered signature case {string}")
    fun executeRegisteredSignature(caseName: String) {
        assertEquals(spec, signatureCase(caseName))
        workspaceEdit = session.dispatch("workspace/executeCommand", buildJsonObject {
            put("command", spec.command)
            put("arguments", buildJsonArray {
                add(buildJsonObject {
                    put("symbol", spec.symbol)
                    spec.arguments.forEach { (key, value) -> put(key, value) }
                })
            })
        }).jsonObject
    }

    @Then("the returned command edit matches the registered Java signature plan")
    fun verifyRegisteredSignatureResult() {
        val snapshot = JavaProjectScanner().scan(root)
        val registeredPlan = JvmLanguageAdapters.applyJavaRefactoring(
            JvmLanguageAdapters.registry(JavaLanguageAdapter(), KotlinLanguageAdapter()),
            RefactoringRequest(
                operation = spec.operation,
                symbolId = SymbolId(spec.symbol),
                arguments = spec.arguments,
                snapshot = snapshot,
            ),
        )
        assertEquals(PatchStatus.PREVIEW, registeredPlan.status, registeredPlan.summary)
        assertEquals(RefactoringEvidence.JDT_BINDING, registeredPlan.evidence)

        val expected = WorkspaceEditSimulator.normalize(registeredPlan.workspaceEdit).edits
            .filterIsInstance<FileEdit.Modify>()
            .filter { it.path.normalize() == root.relativize(source).normalize() }
            .flatMap { modify ->
                modify.textEdits.map { edit ->
                    EditShape(
                        edit.range.start.line,
                        edit.range.start.character,
                        edit.range.end.line,
                        edit.range.end.character,
                        edit.newText,
                    )
                }
            }
        assertTrue(expected.isNotEmpty(), "registered signature plan did not contain source edits")

        val changes = workspaceEdit["documentChanges"]?.jsonArray
            ?: error("expected documentChanges workspace edit")
        val actual = changes.flatMap { change ->
            val changeJson = change.jsonObject
            val uri = changeJson["textDocument"]?.jsonObject?.get("uri")?.jsonPrimitive?.content
            if (uri != source.toUri().toString()) emptyList()
            else changeJson["edits"]?.jsonArray.orEmpty().map { edit ->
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
        assertEquals(expected, actual)
        if (spec.operation == "changeSignature.renameParameter") {
            assertEquals(false, workspaceEdit["refactorkitManagedApplyAvailable"]?.jsonPrimitive?.content?.toBoolean())
            assertTrue("refactorkitPlanId" !in workspaceEdit)
        }
    }

    @And("the signature source bytes remain unchanged with no managed transaction")
    fun verifyClientManagedReadOnlyProjection() {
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

    private fun signatureCase(caseName: String): SignatureCase = when (caseName) {
        "rename" -> SignatureCase(
            operation = "changeSignature.renameParameter",
            command = "refactorkit.changeSignature.renameParameter",
            symbol = "example.Example#combine(java.lang.String,boolean)",
            arguments = mapOf("oldName" to "left", "newName" to "text"),
            sourceText = """package example;
                public class Example {
                    static String combine(String left, boolean right) { return left + right; }
                    String call() { return combine("a", true); }
                }
            """.trimIndent() + "\n",
        )
        "add" -> SignatureCase(
            operation = "changeSignature.addParameter",
            command = "refactorkit.changeSignature.addParameter",
            symbol = "example.Example#combine(java.lang.String)",
            arguments = mapOf("type" to "boolean", "name" to "enabled", "default" to "true"),
            sourceText = """package example;
                public class Example {
                    static String combine(String left) { return left; }
                    String call() { return combine("a"); }
                }
            """.trimIndent() + "\n",
        )
        "reorder" -> SignatureCase(
            operation = "changeSignature.reorderParameters",
            command = "refactorkit.changeSignature.reorderParameters",
            symbol = "example.Example#combine(java.lang.String,boolean)",
            arguments = mapOf("order" to "right,left"),
            sourceText = """package example;
                public class Example {
                    static String combine(String left, boolean right) { return left + right; }
                    String call() { return combine("a", true); }
                }
            """.trimIndent() + "\n",
        )
        "remove" -> SignatureCase(
            operation = "changeSignature.removeParameter",
            command = "refactorkit.changeSignature.removeParameter",
            symbol = "example.Example#combine(java.lang.String,boolean)",
            arguments = mapOf("name" to "unused"),
            sourceText = """package example;
                public class Example {
                    static String combine(String left, boolean unused) { return left; }
                    String call() { return combine("a", true); }
                }
            """.trimIndent() + "\n",
        )
        else -> error("unknown signature case: $caseName")
    }
}

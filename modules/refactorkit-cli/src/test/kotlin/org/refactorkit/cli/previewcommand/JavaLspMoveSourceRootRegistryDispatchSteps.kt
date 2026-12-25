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

class JavaLspMoveSourceRootRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var sourceRoot: Path
    private lateinit var destinationRoot: Path
    private lateinit var source: Path
    private lateinit var originalBytes: Map<Path, ByteArray>
    private lateinit var workspaceEdit: JsonObject
    private lateinit var session: LspSession

    @Given("an isolated LSP Java workspace with a source root and one compilation unit")
    fun createWorkspace() {
        root = Files.createTempDirectory("rk-lsp-move-source-root-registry-").also(roots::add)
        Files.writeString(root.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>root</artifactId><version>1</version><packaging>pom</packaging>
              <properties><maven.compiler.release>21</maven.compiler.release></properties>
              <modules><module>source</module><module>destination</module></modules>
            </project>
        """.trimIndent())
        listOf("source", "destination").forEach { module ->
            Files.createDirectories(root.resolve(module))
            Files.writeString(root.resolve("$module/pom.xml"), """
                <project><modelVersion>4.0.0</modelVersion>
                  <parent><groupId>example</groupId><artifactId>root</artifactId><version>1</version><relativePath>../pom.xml</relativePath></parent>
                  <artifactId>$module</artifactId>
                </project>
            """.trimIndent())
        }
        sourceRoot = root.resolve("source/src/main/java")
        destinationRoot = root.resolve("destination/src/main/java")
        source = sourceRoot.resolve("example/shared/SharedValue.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, "package example.shared;\npublic record SharedValue(String value) {}\n")
        originalBytes = listOf(
            root.resolve("pom.xml"),
            root.resolve("source/pom.xml"),
            root.resolve("destination/pom.xml"),
            source,
        ).associateWith(Files::readAllBytes)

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

    @When("the LSP executes registered moveSourceRoot from the selected root to the destination")
    fun executeMoveSourceRoot() {
        workspaceEdit = session.dispatch("workspace/executeCommand", buildJsonObject {
            put("command", "refactorkit.moveSourceRoot")
            put("arguments", buildJsonArray {
                add(buildJsonObject {
                    put("from", root.relativize(sourceRoot).toString())
                    put("to", root.relativize(destinationRoot).toString())
                })
            })
        }).jsonObject
    }

    @Then("the returned workspace edit matches the registered Java moveSourceRoot plan")
    fun compareRegisteredPlan() {
        val snapshot = JavaProjectScanner().scan(root)
        val plan = JvmLanguageAdapters.applyJavaRefactoring(
            JvmLanguageAdapters.registry(JavaLanguageAdapter(), KotlinLanguageAdapter()),
            RefactoringRequest(
                operation = "moveSourceRoot",
                arguments = mapOf(
                    "from" to root.relativize(sourceRoot).toString(),
                    "to" to root.relativize(destinationRoot).toString(),
                ),
                snapshot = snapshot,
            ),
        )
        assertEquals(PatchStatus.PREVIEW, plan.status, plan.summary)
        assertEquals(RefactoringEvidence.STRUCTURAL, plan.evidence)
        assertEquals("moveSourceRoot", workspaceEdit.getValue("operation").jsonPrimitive.content)
        val expected = WorkspaceEditSimulator.normalize(plan.workspaceEdit).edits
            .filterIsInstance<FileEdit.Rename>()
            .map { root.resolve(it.path).normalize().toUri().toString() to root.resolve(it.newPath).normalize().toUri().toString() }
            .sortedBy { it.first }
        val actual = workspaceEdit.getValue("documentChanges").jsonArray.map { change ->
            val json = change.jsonObject
            json.getValue("oldUri").jsonPrimitive.content to json.getValue("newUri").jsonPrimitive.content
        }.sortedBy { it.first }
        assertTrue(expected.isNotEmpty(), "registered move-source-root plan should contain resource renames")
        assertEquals(expected, actual)
        assertEquals("client-managed", workspaceEdit.getValue("refactorkitEditOwnership").jsonPrimitive.content)
    }

    @And("the source-root bytes remain unchanged with no managed transaction")
    fun verifyReadOnlyClientManagedBehavior() {
        originalBytes.forEach { (path, bytes) -> assertTrue(Files.readAllBytes(path).contentEquals(bytes), "bytes changed: $path") }
        assertTrue(Files.isRegularFile(source))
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

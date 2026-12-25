package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SymbolId
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.lsp.LspSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JavaLspSafeDeleteRegistryDispatchSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var root: Path
    private lateinit var target: Path
    private lateinit var sourceBytes: Map<Path, ByteArray>
    private lateinit var session: LspSession
    private lateinit var commandRefusal: JsonRpcException

    @Given("an isolated LSP Java workspace with a referenced safe-delete target")
    fun createReferencedTarget() {
        root = Files.createTempDirectory("rk-lsp-safe-delete-registry-").also(roots::add)
        Files.writeString(
            root.resolve("pom.xml"),
            """<project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>lsp-safe-delete</artifactId><version>1</version>
              <properties><maven.compiler.release>8</maven.compiler.release></properties>
            </project>
            """.trimIndent(),
        )
        target = root.resolve("src/main/java/example/Target.java")
        val caller = root.resolve("src/main/java/example/Caller.java")
        Files.createDirectories(target.parent)
        Files.writeString(target, "package example;\npublic final class Target {}\n")
        Files.writeString(caller, "package example;\nfinal class Caller { Target value; }\n")
        sourceBytes = listOf(root.resolve("pom.xml"), target, caller).associateWith(Files::readAllBytes)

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

    @When("the LSP executes registered safe-delete command for that target")
    fun executeSafeDelete() {
        commandRefusal = assertFailsWith<JsonRpcException> {
            session.dispatch("workspace/executeCommand", buildJsonObject {
                put("command", "refactorkit.safeDelete")
                put("arguments", buildJsonArray {
                    add(buildJsonObject { put("symbol", "example.Target") })
                })
            })
        }
    }

    @Then("the command refusal matches the registered Java safe-delete plan")
    fun compareRegisteredRefusal() {
        val snapshot = JavaProjectScanner().scan(root)
        val plan = JvmLanguageAdapters.applyJavaRefactoring(
            JvmLanguageAdapters.registry(JavaLanguageAdapter(), KotlinLanguageAdapter()),
            RefactoringRequest(
                operation = "safeDelete",
                symbolId = SymbolId("example.Target"),
                snapshot = snapshot,
            ),
        )
        assertEquals(PatchStatus.REFUSED, plan.status, plan.summary)
        assertTrue(plan.summary.contains("JDT binding evidence"), plan.summary)
        assertEquals(JsonRpcErrorCodes.PLAN_REFUSED, commandRefusal.code)
        assertEquals(plan.summary, commandRefusal.message)
    }

    @And("the safe-delete source bytes remain unchanged with no managed transaction")
    fun verifyNoMutation() {
        sourceBytes.forEach { (path, bytes) -> assertTrue(Files.readAllBytes(path).contentEquals(bytes), "bytes changed: $path") }
        assertTrue(Files.isRegularFile(target))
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

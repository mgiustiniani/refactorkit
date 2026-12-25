package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.LanguageAdapter
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TransactionLog
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.JvmLanguageAdapters
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JavaRegisteredSymbolReviewSteps {
    private val fixture = JavaRegisteredSymbolReviewFixture()

    @Given("a saved Java symbol workspace for {string}")
    fun createWorkspace(case: String) = fixture.createWorkspace(case)

    @When("the shared Java preview is requested for that case")
    fun requestPreview() = fixture.requestPreview()

    @Then("the registered symbol preview preserves the expected evidence and write boundary")
    fun verifyPreview() = fixture.verifyPreview()

    @After
    fun close() = fixture.close()
}

private class JavaRegisteredSymbolReviewFixture : AutoCloseable {
    private val java = JavaLanguageAdapter()
    private val sourcePath = Path.of("src/main/java/example/Calculation.java")
    private lateinit var root: Path
    private lateinit var case: String
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var original: Map<Path, String>
    private lateinit var plan: PatchPlan
    private lateinit var registeredPlan: PatchPlan
    private var registeredInvocations = 0
    private var forcedSafeDelete: PatchPlan? = null

    fun createWorkspace(case: String) {
        this.case = case
        root = Files.createTempDirectory("rk-symbol-registry-review-")
        val advisory = if (case == "Maven POM-only safe delete") {
            "<fixture.reference>example.Calculation</fixture.reference>"
        } else ""
        Files.writeString(root.resolve("pom.xml"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>registered-symbol-review</artifactId><version>1</version>
              <properties><maven.compiler.release>8</maven.compiler.release>$advisory</properties>
            </project>
        """.trimIndent() + "\n")
        val source = root.resolve(sourcePath)
        Files.createDirectories(source.parent)
        Files.writeString(source, """
            package example;
            class Calculation {
                int calculate(int base) { return base + 1; }
                int caller() { return calculate(41); }
            }
        """.trimIndent() + "\n")
        if (case == "unresolved safe delete") {
            Files.writeString(source.resolveSibling("Broken.java"), "package example; class Broken { MissingType value; }\n")
        }
        snapshot = JavaProjectScanner().scan(root)
        original = workspaceFiles()
    }

    fun requestPreview() {
        if (case.endsWith("safe delete")) {
            val symbol = SymbolId("example.Calculation")
            plan = JvmLanguageAdapters.previewJavaSafeDelete(java, snapshot, symbol, force = false)
            if (case == "unresolved safe delete") {
                forcedSafeDelete = JvmLanguageAdapters.previewJavaSafeDelete(java, snapshot, symbol, force = true)
            }
            return
        }

        val member = if (case == "compiler-backed rename") "calculate(int)" else "calculate"
        val request = RefactoringRequest(
            operation = "renameMember",
            symbolId = SymbolId("example.Calculation#$member"),
            arguments = mapOf("newName" to "compute"),
            snapshot = snapshot,
        )
        val registered = JavaAdapterRegistration.create(java)
        val registeredAdapter = object : LanguageAdapter by java {
            override fun applyRefactoring(request: RefactoringRequest): PatchPlan {
                registeredInvocations++
                val preview = java.applyRefactoring(request)
                assertEquals(PatchStatus.PREVIEW, preview.status, preview.summary)
                registeredPlan = when (case) {
                    "lexical rename with lease" -> {
                        assertEquals(RefactoringEvidence.LEXICAL_FALLBACK, preview.evidence)
                        preview.copy(authorityLease = OperationAuthorityLease(
                            kind = "controlled-review-fixture",
                            operation = preview.operation,
                            snapshotHash = snapshot.hash,
                            evidenceHash = "3".repeat(64),
                        ))
                    }
                    "wrong rename snapshot" -> preview.copy(snapshotHash = "0".repeat(64))
                    else -> preview
                }
                return registeredPlan
            }
        }
        val registry = LanguageAdapterRegistry(listOf(registered.copy(adapter = registeredAdapter)))
        plan = JvmLanguageAdapters.applyJavaRenamePreservingLexicalFallback(registry, java, request)
    }

    fun verifyPreview() {
        assertPristine()
        if (!case.endsWith("safe delete")) assertEquals(1, registeredInvocations)
        when (case) {
            "registered lexical rename" -> {
                assertSame(registeredPlan, plan)
                assertEquals(RefactoringEvidence.LEXICAL_FALLBACK, plan.evidence)
                assertNull(plan.authorityLease)
                assertWriteRefused("evidence.insufficient")
            }
            "lexical rename with lease" -> assertPreviewRefused(plan, "language.evidenceInsufficient")
            "wrong rename snapshot" -> assertPreviewRefused(plan, "language.planIdentityMismatch")
            "compiler-backed rename" -> {
                assertSame(registeredPlan, plan)
                assertEquals(RefactoringEvidence.JDT_BINDING, plan.evidence)
                val engine = PatchEngine(root)
                val applied = assertIs<ApplyResult.Applied>(engine.apply(plan, snapshot, approval(), diagnostics()))
                val updated = Files.readString(root.resolve(sourcePath))
                assertTrue(updated.contains("int compute(int base)") && updated.contains("return compute(41)"), updated)
                assertEquals(1, journal().listRecordsReadOnly().size)
                assertIs<ApplyResult.Applied>(engine.rollback(applied.transaction))
                assertEquals(original, workspaceFiles())
            }
            "Maven POM-only safe delete" -> {
                assertEquals(PatchStatus.PREVIEW, plan.status, plan.summary)
                assertEquals(RefactoringEvidence.LEXICAL_FALLBACK, plan.evidence)
                assertTrue(plan.summary.startsWith("Review-only proposal:"), plan.summary)
                assertFalse(plan.managedWriteEligible)
                assertNull(plan.authorityLease)
                assertWriteRefused("referenceAnalysis.incomplete")
            }
            "unresolved safe delete" -> {
                assertPreviewRefused(plan, "language.evidenceInsufficient")
                assertPreviewRefused(checkNotNull(forcedSafeDelete), "language.evidenceInsufficient")
            }
            else -> error("Unknown symbol review case: $case")
        }
    }

    private fun assertPreviewRefused(result: PatchPlan, code: String) {
        assertEquals(PatchStatus.REFUSED, result.status, result.summary)
        assertEquals(code, result.refusalCode)
        assertTrue(result.workspaceEdit.edits.isEmpty())
    }

    private fun assertWriteRefused(code: String) {
        val refused = assertIs<ApplyResult.Refused>(PatchEngine(root).apply(plan, snapshot, approval(), diagnostics()))
        assertEquals(listOf(code), refused.diagnostics.map { it.code })
        assertPristine()
    }

    private fun approval() = ApplyAuthorization.explicit("symbol-review-fixture")

    private fun diagnostics() = DiagnosticsGate.enabled("java-jdt", java::diagnostics)

    private fun journal() = TransactionLog(root.resolve(".refactorkit/transactions"))

    private fun assertPristine() {
        assertEquals(original, workspaceFiles())
        assertTrue(journal().listRecordsReadOnly().isEmpty())
    }

    private fun workspaceFiles(): Map<Path, String> = Files.walk(root).use { paths ->
        paths.iterator().asSequence().filter { Files.isRegularFile(it) }
            .filter { !root.relativize(it).startsWith(".refactorkit") }
            .associate { root.relativize(it) to Files.readString(it) }
    }

    override fun close() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }
}

package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.*
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaProjectScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Exercises registry admission with a controlled, deliberately inconsistent provider. */
class RegistryPlanIdentitySteps {
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var registry: LanguageAdapterRegistry
    private lateinit var request: RefactoringRequest
    private lateinit var providerPlan: PatchPlan
    private lateinit var result: PatchPlan
    private lateinit var kind: String
    private var controlledPlanningCalls = 0
    private val original = "class Example {}\n"

    @Given("a registered refactoring provider returns a {string} plan")
    fun prepare(resultKind: String) {
        kind = resultKind
        println("Registry implementation source=${LanguageAdapterRegistry::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-registry-plan-")
        source = root.resolve("src/main/java/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, original)
        snapshot = JavaProjectScanner().scan(root)
        val relative = root.relativize(source)
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(relative, listOf(TextEdit(
            SourceRange(SourcePosition(0, 6), SourcePosition(0, 13)), "Renamed",
        )))))
        request = RefactoringRequest("renameClass", symbolId = SymbolId("Example"),
            arguments = mapOf("languageId" to "java", "newName" to "Renamed"), snapshot = snapshot)
        val registration = JavaAdapterRegistration.create()
        if (kind == "matching managed") {
            providerPlan = registration.adapter.applyRefactoring(request)
            assertEquals(PatchStatus.PREVIEW, providerPlan.status, providerPlan.toString())
            assertEquals(RefactoringEvidence.JDT_BINDING, providerPlan.evidence)
            registry = LanguageAdapterRegistry(listOf(registration))
            return
        }
        val valid = PatchPlan(operation = request.operation, snapshotHash = snapshot.hash, confidence = 1.0,
            summary = "controlled preview", affectedFiles = setOf(relative), workspaceEdit = edit,
            evidence = RefactoringEvidence.JDT_BINDING)
        providerPlan = when (kind) {
            "stale managed", "stale proposal" -> valid.copy(snapshotHash = "0".repeat(64))
            "different operation" -> valid.copy(operation = "renameMember")
            "already applied" -> valid.copy(status = PatchStatus.APPLIED)
            "provider refusal" -> valid.copy(status = PatchStatus.REFUSED, refusalCode = "fixture.refused",
                affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit())
            else -> error("Unknown controlled provider result")
        }
        val descriptor = if (kind == "stale proposal") registration.descriptor.copy(
            capabilities = registration.descriptor.capabilities.map {
                if (it.operation == request.operation) it.copy(mutationAuthority = MutationAuthority.PROPOSAL_ONLY) else it
            },
        ) else registration.descriptor
        val provider = object : LanguageAdapter by registration.adapter {
            override fun applyRefactoring(request: RefactoringRequest): RefactoringPlan {
                controlledPlanningCalls++
                return providerPlan
            }
        }
        registry = LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(descriptor, provider)))
    }

    @When("the registry checks the provider plan against the request")
    fun query() {
        result = registry.applyRefactoring(request)
        val callsBeforeAdmission = controlledPlanningCalls
        val admitted = registry.admitPreparedRefactoring("java", request, providerPlan)
        var scopedCalls = 0
        val scoped = registry.previewRefactoring("java", request) {
            scopedCalls++
            providerPlan
        }
        assertEquals(callsBeforeAdmission, controlledPlanningCalls)
        assertEquals(1, scopedCalls)
        assertEquals(result.copy(id = admitted.id), admitted)
        assertEquals(result.copy(id = scoped.id), scoped)
        if (kind == "matching managed" || kind == "provider refusal") {
            assertSame(providerPlan, admitted)
            assertSame(providerPlan, scoped)
        }
        if (kind == "matching managed") {
            val unsupported = registry.previewRefactoring("java", request.copy(operation = "unsupportedPreview")) {
                error("An unsupported capability must refuse before planning")
            }
            assertEquals("language.operationUnsupported", unsupported.refusalCode)
            val lexical = providerPlan.copy(evidence = RefactoringEvidence.LEXICAL_FALLBACK)
            val refusal = registry.admitPreparedRefactoring("java", request, lexical)
            assertEquals(PatchStatus.REFUSED, refusal.status)
            assertEquals("language.evidenceInsufficient", refusal.refusalCode)
            assertTrue(refusal.workspaceEdit.edits.isEmpty())
        }
    }

    @Then("only the matching preview or original refusal is returned without workspace writes")
    fun verify() {
        if (kind == "matching managed") {
            assertEquals(providerPlan, result.copy(id = providerPlan.id))
        } else if (kind == "provider refusal") {
            assertEquals(providerPlan, result)
        } else {
            assertEquals(PatchStatus.REFUSED, result.status)
            assertEquals("language.planIdentityMismatch", result.refusalCode)
            assertEquals(request.operation, result.operation)
            assertEquals(snapshot.hash, result.snapshotHash)
            assertFalse(result.managedWriteEligible)
            assertTrue(result.workspaceEdit.edits.isEmpty())
            assertTrue(result.affectedFiles.isEmpty())
            val applied = PatchEngine(root).apply(result, snapshot, ApplyAuthorization.explicit("registry-identity"),
                DiagnosticsGate.disabled("registry-identity"))
            assertIs<ApplyResult.Refused>(applied)
            assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
        }
        assertEquals(original, Files.readString(source))
    }

    @After
    fun close() { if (::root.isInitialized) root.toFile().deleteRecursively() }
}

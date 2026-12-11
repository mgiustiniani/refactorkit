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
import kotlin.test.assertTrue

/** Attempts to alter registry authority through caller-owned collections. */
class RegistryDeclarationSnapshotSteps {
    private lateinit var root: Path
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var registry: LanguageAdapterRegistry
    private lateinit var capabilities: MutableList<LanguageCapability>
    private val extensions = mutableSetOf("java")
    private val capabilityExtensions = mutableSetOf("java")
    private val modes = mutableSetOf(DiagnosticSnapshotMode.SAVED_DISK)
    private var providerInvocations = 0
    private val sourceText = "class Example {}\n"

    @Given("a registry is constructed from mutable adapter declarations")
    fun prepare() {
        println("Registry implementation source=${LanguageAdapterRegistry::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-registry-declarations-")
        val source = root.resolve("src/main/java/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, sourceText)
        snapshot = JavaProjectScanner().scan(root)
        capabilities = mutableListOf(
            LanguageCapability("renameClass", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER,
                MutationAuthority.NONE, extensions = capabilityExtensions),
            LanguageCapability("diagnostics", CapabilityStability.EXPERIMENTAL, SemanticEvidenceKind.COMPILER,
                diagnosticSnapshotModes = modes),
        )
        val original = JavaAdapterRegistration.create()
        val provider = object : LanguageAdapter by original.adapter {
            override fun applyRefactoring(request: RefactoringRequest): RefactoringPlan {
                providerInvocations++
                return PatchPlan(operation = request.operation, snapshotHash = request.snapshot.hash,
                    confidence = 1.0, summary = "controlled preview", affectedFiles = emptySet(),
                    workspaceEdit = WorkspaceEdit(), evidence = RefactoringEvidence.JDT_BINDING)
            }
        }
        val descriptor = original.descriptor.copy(extensions = extensions, capabilities = capabilities)
        registry = LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(descriptor, provider)))
    }

    @When("the caller mutates {string} after construction")
    fun mutate(declaration: String) {
        val exposed = registry.descriptors().single()
        when (declaration) {
            "input capabilities" -> elevate(capabilities)
            "exposed capabilities" -> {
                runCatching { elevate(exposed.capabilities as MutableList<LanguageCapability>) }
                val routed = assertIs<LanguageRoute.Resolved>(registry.route("java"))
                runCatching { elevate(routed.registration.descriptor.capabilities as MutableList<LanguageCapability>) }
            }
            "input extensions" -> extensions.add("kt")
            "exposed extensions" -> runCatching { (exposed.extensions as MutableSet<String>).add("kt") }
            "capability extensions" -> {
                capabilityExtensions.add("kt")
                runCatching { (exposed.capabilities.first().extensions as MutableSet<String>).add("tsx") }
            }
            "diagnostic snapshot modes" -> {
                modes.add(DiagnosticSnapshotMode.IMMUTABLE_EDITOR_OVERLAY)
                runCatching { (exposed.capabilities.last().diagnosticSnapshotModes as MutableSet<DiagnosticSnapshotMode>)
                    .add(DiagnosticSnapshotMode.IMMUTABLE_EDITOR_OVERLAY) }
            }
            else -> error("Unknown declaration fixture")
        }
    }

    private fun elevate(items: MutableList<LanguageCapability>) {
        val position = items.indexOfFirst { it.operation == "renameClass" }
        items[position] = items[position].copy(mutationAuthority = MutationAuthority.MANAGED_STABLE)
    }

    @Then("the registry retains its admitted capability and routing authority")
    fun verify() {
        val descriptor = registry.descriptors().single()
        val rename = descriptor.capabilities.single { it.operation == "renameClass" }
        val diagnostics = descriptor.capabilities.single { it.operation == "diagnostics" }
        assertEquals(MutationAuthority.NONE, rename.mutationAuthority)
        assertEquals(setOf("java"), descriptor.extensions)
        assertEquals(setOf("java"), rename.extensions)
        assertEquals(setOf(DiagnosticSnapshotMode.SAVED_DISK), diagnostics.diagnosticSnapshotModes)
        assertIs<LanguageRoute.Refused>(registry.route(Path.of("Other.kt")))
        val request = RefactoringRequest("renameClass", arguments = mapOf("languageId" to "java"), snapshot = snapshot)
        val plan = registry.applyRefactoring(request)
        assertEquals("language.mutationAuthorityUnavailable", plan.refusalCode)
        assertFalse(plan.managedWriteEligible)
        assertEquals(0, providerInvocations)
        assertIs<ApplyResult.Refused>(PatchEngine(root).apply(plan, snapshot, ApplyAuthorization.explicit("registry-snapshot"),
            DiagnosticsGate.disabled("registry-snapshot")))
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
        assertEquals(sourceText, Files.readString(root.resolve("src/main/java/Example.java")))
    }

    @After
    fun close() { if (::root.isInitialized) root.toFile().deleteRecursively() }
}

package org.refactorkit.cli.previewcommand

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.typescript.TypeScriptSemanticAdapter
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SnapshotSearchCapabilitySteps {
    private val registration = JavaAdapterRegistration.create()
    private lateinit var registry: LanguageAdapterRegistry

    @Given("Java and TypeScript declare their snapshot symbol search capabilities")
    fun prepare() {
        val java = registration.descriptor.capabilities.single { it.operation == "snapshotSymbolSearch" }
        assertEquals(SemanticEvidenceKind.LEXICAL, java.evidence)
        assertEquals("java-lexical-and-jdt-search", java.backend)
        listOf("typescript", "javascript").forEach { language ->
            val capability = TypeScriptSemanticAdapter.descriptor(language).capabilities.single {
                it.operation == "snapshotSymbolSearch"
            }
            assertEquals(SemanticEvidenceKind.LANGUAGE_SERVER, capability.evidence)
        }
        registry = LanguageAdapterRegistry(listOf(registration))
    }

    @When("the registry selects the saved symbol search provider")
    fun select() {
        assertNotNull(registry.symbolQueries("java", "snapshotSymbolSearch"))
    }

    @Then("unavailable or unsupported search capabilities are refused")
    fun refuse() {
        listOf(null, CapabilityStability.REFUSED, CapabilityStability.NOT_APPLICABLE).forEach { state ->
            val capabilities = registration.descriptor.capabilities.mapNotNull {
                if (it.operation != "snapshotSymbolSearch") it else state?.let { status -> it.copy(stability = status) }
            }
            val candidate = LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(
                registration.descriptor.copy(capabilities = capabilities), registration.adapter,
            )))
            assertNull(candidate.symbolQueries("java", "snapshotSymbolSearch"))
        }
        val capabilities = registration.descriptor.capabilities.map {
            if (it.operation == "snapshotSymbolSearch") it.copy(evidence = SemanticEvidenceKind.NONE) else it
        }
        val withoutEvidence = LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(
            registration.descriptor.copy(capabilities = capabilities), registration.adapter,
        )))
        assertNull(withoutEvidence.symbolQueries("java", "snapshotSymbolSearch"))
        assertNull(registry.positionQueries("java", "snapshotSymbolSearch"))
        assertNull(registry.symbolQueries("unknown", "snapshotSymbolSearch"))
    }
}

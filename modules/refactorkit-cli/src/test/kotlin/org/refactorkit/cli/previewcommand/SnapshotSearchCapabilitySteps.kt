package org.refactorkit.cli.previewcommand

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.typescript.TypeScriptSemanticAdapter
import org.refactorkit.typescript.TypeScriptAdapterDescriptors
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
        val session = DaemonSession()
        try {
            val result = session.dispatch("server.capabilities", null).jsonObject
            val adapters = result.getValue("languageKernel").jsonObject.getValue("adapters").jsonArray.map { it.jsonObject }
            for (language in listOf("typescript", "javascript")) {
                val advertised = adapters.single { it.getValue("languageId").jsonPrimitive.content == language }
                    .getValue("capabilities").jsonArray.map { it.jsonObject }
                val descriptor = TypeScriptAdapterDescriptors.descriptor(language)
                assertEquals(descriptor.capabilities.map { it.operation }.toSet(),
                    advertised.map { it.getValue("operation").jsonPrimitive.content }.toSet())
                val search = advertised.single { it.getValue("operation").jsonPrimitive.content == "snapshotSymbolSearch" }
                assertEquals("experimental", search.getValue("stability").jsonPrimitive.content)
                assertEquals("language-server", search.getValue("evidence").jsonPrimitive.content)
                assertEquals("typescript-lsp-explicit-v1", search.getValue("backend").jsonPrimitive.content)
            }
        } finally { session.close() }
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

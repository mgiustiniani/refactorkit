package org.refactorkit.cli.previewcommand

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.java.JavaAdapterRegistration
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SnapshotCapabilitySteps {
    private val registration = JavaAdapterRegistration.create()
    private lateinit var registries: Map<String, LanguageAdapterRegistry>

    @Given("a registered Java adapter with independently declared read capabilities")
    fun prepare() {
        val capabilities = registration.descriptor.capabilities
        fun registry(definition: CapabilityStability?, references: CapabilityStability?): LanguageAdapterRegistry {
            val selected = capabilities.mapNotNull {
                val stability = when (it.operation) {
                    "definition" -> definition ?: return@mapNotNull null
                    "references" -> references ?: return@mapNotNull null
                    else -> it.stability
                }
                it.copy(stability = stability)
            }
            return LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(
                registration.descriptor.copy(capabilities = selected), registration.adapter,
            )))
        }
        registries = mapOf(
            "full" to LanguageAdapterRegistry(listOf(registration)),
            "definition" to registry(CapabilityStability.EXPERIMENTAL, null),
            "references" to registry(null, CapabilityStability.EXPERIMENTAL),
            "refused" to registry(CapabilityStability.NOT_APPLICABLE, CapabilityStability.REFUSED),
            "absent" to registry(null, null),
            "no-evidence" to LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(
                registration.descriptor.copy(capabilities = capabilities.map {
                    if (it.operation in setOf("definition", "references"))
                        it.copy(evidence = SemanticEvidenceKind.NONE) else it
                }), registration.adapter,
            ))),
        )
    }

    @When("the registry is asked for definition and reference providers")
    fun query() {
        assertNotNull(registries.getValue("full").symbolQueries("java", "references"))
    }

    @Then("each read is available only when its advertised capability permits it")
    fun verify() {
        val full = registries.getValue("full")
        assertNotNull(full.definitionLookup("java"))
        assertNotNull(full.positionQueries("java", "definition"))
        assertNotNull(full.symbolQueries("java", "references"))
        val definition = registries.getValue("definition")
        assertNotNull(definition.definitionLookup("java"))
        assertNull(definition.symbolQueries("java", "references"))
        val references = registries.getValue("references")
        assertNull(references.definitionLookup("java"))
        assertNotNull(references.positionQueries("java", "references"))
        assertNotNull(references.symbolQueries("java", "references"))
        listOf("refused", "absent", "no-evidence").forEach { key ->
            val registry = registries.getValue(key)
            assertNull(registry.definitionLookup("java"))
            assertNull(registry.positionQueries("java", "definition"))
            assertNull(registry.positionQueries("java", "references"))
            assertNull(registry.symbolQueries("java", "references"))
        }
        assertNull(full.symbolQueries("java", "renameClass"))
        assertNull(full.symbolQueries("unknown", "references"))
    }
}

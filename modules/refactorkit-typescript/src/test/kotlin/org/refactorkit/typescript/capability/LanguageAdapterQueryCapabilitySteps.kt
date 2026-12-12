package org.refactorkit.typescript.capability

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.LanguageAdapter
import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.ProvenancedSemanticQueryProvider
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SemanticProviderCapability
import org.refactorkit.core.SemanticQueryEnvelope
import org.refactorkit.core.SemanticQueryExecution
import org.refactorkit.core.SemanticQueryKind
import org.refactorkit.core.SemanticQueryResponse
import org.refactorkit.core.WorkspaceIndex
import org.refactorkit.core.WorkspaceIndexCompleteness
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.typescript.TypeScriptSemanticAdapter
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LanguageAdapterQueryCapabilitySteps {
    private val provider = DocumentSymbolsProvider()
    private val adapter = TypeScriptTestAdapter(provider)
    private lateinit var registry: LanguageAdapterRegistry
    private var omittedDocumentSymbolsRoute: ProvenancedSemanticQueryProvider? = null

    @Given("the TypeScript semantic descriptor omits documentSymbols")
    fun descriptorOmitsDocumentSymbols() {
        registry = registryWithDescriptor { descriptor ->
            descriptor.copy(capabilities = descriptor.capabilities.filterNot { it.operation == "documentSymbols" })
        }
    }

    @When("I request document-symbol dispatch through the language registry")
    fun requestDocumentSymbols() {
        omittedDocumentSymbolsRoute = registry.scopedSemanticQueryProvider(
            "typescript", SemanticQueryKind.DOCUMENT_SYMBOLS,
        )
    }

    @Then("the registry refuses the undeclared document-symbol query")
    fun refusesUndeclaredDocumentSymbols() {
        assertNull(omittedDocumentSymbolsRoute)
    }

    @Then("the exact documentSymbols declaration admits only document-symbol queries")
    fun admitsOnlyDocumentSymbols() {
        val route = registryWithDescriptor { it }
        val document = assertNotNull(route.scopedSemanticQueryProvider("typescript", SemanticQueryKind.DOCUMENT_SYMBOLS))
        assertEquals(setOf(SemanticQueryKind.DOCUMENT_SYMBOLS), document.capabilities().map { it.kind }.toSet())
        assertNull(route.scopedSemanticQueryProvider("typescript", SemanticQueryKind.WORKSPACE_SYMBOLS))
    }

    private fun registryWithDescriptor(
        transform: (LanguageAdapterDescriptor) -> LanguageAdapterDescriptor,
    ) = LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(
        transform(TypeScriptSemanticAdapter.descriptor("typescript")), adapter,
    )))

    /** The Java delegate is never invoked; the Story exercises only typed registry routing. */
    private class TypeScriptTestAdapter(provider: DocumentSymbolsProvider) :
        LanguageAdapter by JavaAdapterRegistration.create().adapter,
        ProvenancedSemanticQueryProvider by provider {
        override fun languageId() = "typescript"
        override val languageId = "typescript"
    }

    private class DocumentSymbolsProvider : ProvenancedSemanticQueryProvider {
        override val languageId = "typescript"
        override val providerId = "controlled-typescript-document-symbols"
        override fun capabilities() = setOf(SemanticProviderCapability(
            SemanticQueryKind.DOCUMENT_SYMBOLS,
            SemanticEvidenceKind.LANGUAGE_SERVER,
            WorkspaceIndexCompleteness.DECLARATIONS,
        ))

        override fun query(
            snapshot: ProjectSnapshot,
            index: WorkspaceIndex,
            envelope: SemanticQueryEnvelope,
            cancellation: SemanticCancellationToken,
        ) = SemanticQueryResponse.Refused(
            envelope.requestId,
            envelope.query.kind,
            "test.queryNotExecuted",
            "The capability admission Story does not execute provider queries",
            index.snapshotHash,
            index.generation,
        )

        override fun executeWithProvenance(
            snapshot: ProjectSnapshot,
            index: WorkspaceIndex,
            envelope: SemanticQueryEnvelope,
            cancellation: SemanticCancellationToken,
        ) = SemanticQueryExecution(query(snapshot, index, envelope, cancellation))
    }
}

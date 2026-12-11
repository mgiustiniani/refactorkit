package org.refactorkit.typescript

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SemanticProviderCapability
import org.refactorkit.core.SemanticQueryAttestation
import org.refactorkit.core.SemanticQueryEnvelope
import org.refactorkit.core.SemanticQueryKind
import org.refactorkit.core.SemanticQueryProvider
import org.refactorkit.core.SemanticQueryRequest
import org.refactorkit.core.SemanticQueryResponse
import org.refactorkit.core.WorkspaceIndex
import org.refactorkit.core.WorkspaceIndexCompleteness
import org.refactorkit.core.WorkspaceIndexedSymbol
import java.util.Collections

/** Typed reads over an existing session. The caller retains ownership of the adapter and its process. */
class TypeScriptOverlayQueryProvider(private val adapter: TypeScriptSemanticAdapter) : SemanticQueryProvider {
    override val languageId: String get() = adapter.languageId()
    override val providerId: String get() = "$languageId-lsp-symbols-v1"

    /** The protocol can retain the server's exact provenance without re-reading mutable session state. */
    data class Result(val response: SemanticQueryResponse, val provenanceHash: String? = null)

    override fun capabilities(): Set<SemanticProviderCapability> = CAPABILITIES

    override fun query(
        snapshot: ProjectSnapshot,
        index: WorkspaceIndex,
        envelope: SemanticQueryEnvelope,
        cancellation: SemanticCancellationToken,
    ): SemanticQueryResponse = queryWithProvenance(snapshot, index, envelope, cancellation).response

    fun queryWithProvenance(
        snapshot: ProjectSnapshot,
        index: WorkspaceIndex,
        envelope: SemanticQueryEnvelope,
        cancellation: SemanticCancellationToken = SemanticCancellationToken.NONE,
    ): Result {
        val request = envelope.query
        fun refused(code: String, message: String) = Result(SemanticQueryResponse.Refused(
            envelope.requestId, request.kind, code, message, index.snapshotHash, index.generation,
        ))
        fun refused(diagnostic: Diagnostic, fallback: String) = refused(diagnostic.code ?: fallback, diagnostic.message)
        if (cancellation.isCancellationRequested())
            return refused("semantic.requestCancelled", "Interactive semantic query was cancelled")
        if (envelope.expectedSnapshotHash != index.snapshotHash || snapshot.hash != index.snapshotHash)
            return refused("intelligence.snapshotStale", "Expected workspace index snapshot is stale")
        if (envelope.expectedIndexGeneration?.let { it != index.generation } == true)
            return refused("intelligence.indexStale", "Expected workspace index generation is stale")
        val capability = CAPABILITIES.singleOrNull { it.kind == request.kind }
            ?: return refused("intelligence.queryUnsupported", "TypeScript overlay query kind is not implemented")
        val overlay = envelope.overlay
        val document = envelope.document
        if (overlay == null || document == null)
            return refused("intelligence.overlayRequired", "TypeScript semantic reads require immutable editor authority")
        val path = document.path
        val source = overlay.providerSnapshot.files.singleOrNull { it.path == path }
        if (source?.languageId != languageId || request is SemanticQueryRequest.WorkspaceSymbols &&
            (request.documentPath != path || request.languageId?.let { it != languageId } == true)
        ) return refused("intelligence.overlayProviderUnsupported", "Editor overlay document belongs to a different provider")

        val attestation = SemanticQueryAttestation(
            providerId, TypeScriptToolchainProvenance.PROVIDER_ID, capability.evidence,
            capability.completeness, index.snapshotHash, index.generation, document,
        )
        return when (request) {
            is SemanticQueryRequest.Completion -> when (val value = adapter.overlayCompletion(
                snapshot, overlay, path, request.position, request.trigger, request.triggerCharacter, request.limit, cancellation,
            )) {
                is TypeScriptCompletionProjection.Available -> Result(
                    SemanticQueryResponse.Completion(envelope.requestId, value.items, value.incomplete, attestation), value.provenanceHash,
                )
                is TypeScriptCompletionProjection.Refused -> refused(value.diagnostic, "intelligence.completionUnavailable")
            }
            is SemanticQueryRequest.Hover -> when (val value = adapter.overlayHover(snapshot, overlay, path, request.position, cancellation)) {
                is TypeScriptHoverProjection.Available -> Result(
                    SemanticQueryResponse.Hover(envelope.requestId, value.range, value.sections, attestation), value.provenanceHash,
                )
                is TypeScriptHoverProjection.Refused -> refused(value.diagnostic, "intelligence.hoverUnavailable")
            }
            is SemanticQueryRequest.SignatureHelp -> when (val value = adapter.overlaySignatureHelp(
                snapshot, overlay, path, request.position, request.triggerCharacter, request.retrigger, cancellation,
            )) {
                is TypeScriptSignatureHelpProjection.Available -> Result(
                    SemanticQueryResponse.SignatureHelp(envelope.requestId, value.signatures, value.activeSignature,
                        value.activeParameter, attestation), value.provenanceHash,
                )
                is TypeScriptSignatureHelpProjection.Refused -> refused(value.diagnostic, "intelligence.signatureHelpUnavailable")
            }
            is SemanticQueryRequest.WorkspaceSymbols -> when (val value = adapter.overlayDocumentSymbols(
                snapshot, overlay, path, request.limit, cancellation,
            )) {
                is TypeScriptSymbolProjection.Available -> {
                    val symbols = value.index.symbols.map { symbol ->
                        WorkspaceIndexedSymbol(providerId, attestation.backend, attestation.evidence, attestation.completeness, symbol)
                    }
                    Result(SemanticQueryResponse.Symbols(envelope.requestId, request.kind, symbols, symbols.size,
                        value.truncated, attestation), value.provenanceHash)
                }
                is TypeScriptSymbolProjection.Refused -> refused(value.diagnostic, "intelligence.overlayUnavailable")
            }
            else -> refused("intelligence.queryUnsupported", "TypeScript overlay query kind is not implemented")
        }
    }

    private companion object {
        val CAPABILITIES = Collections.unmodifiableSet(setOf(
            SemanticProviderCapability(SemanticQueryKind.DOCUMENT_SYMBOLS, SemanticEvidenceKind.LANGUAGE_SERVER, WorkspaceIndexCompleteness.DECLARATIONS),
            SemanticProviderCapability(SemanticQueryKind.COMPLETION, SemanticEvidenceKind.LANGUAGE_SERVER, WorkspaceIndexCompleteness.SEMANTIC),
            SemanticProviderCapability(SemanticQueryKind.HOVER, SemanticEvidenceKind.LANGUAGE_SERVER, WorkspaceIndexCompleteness.SEMANTIC),
            SemanticProviderCapability(SemanticQueryKind.SIGNATURE_HELP, SemanticEvidenceKind.LANGUAGE_SERVER, WorkspaceIndexCompleteness.SEMANTIC),
        ))
    }
}

package org.refactorkit.core

import java.util.Collections

/** A borrowed provider view, limited to one declaration and its returned authority. */
internal class ScopedSemanticQueryProvider(
    private val delegate: SemanticQueryProvider,
    private val admitted: SemanticProviderCapability,
    private val backend: String,
) : ProvenancedSemanticQueryProvider {
    override val languageId: String = delegate.languageId
    override val providerId: String = delegate.providerId
    override fun capabilities(): Set<SemanticProviderCapability> = Collections.singleton(admitted)

    override fun query(
        snapshot: ProjectSnapshot, index: WorkspaceIndex, envelope: SemanticQueryEnvelope,
        cancellation: SemanticCancellationToken,
    ): SemanticQueryResponse = executeWithProvenance(snapshot, index, envelope, cancellation).response

    override fun executeWithProvenance(
        snapshot: ProjectSnapshot, index: WorkspaceIndex, envelope: SemanticQueryEnvelope,
        cancellation: SemanticCancellationToken,
    ): SemanticQueryExecution {
        if (envelope.query.kind != admitted.kind) return refuse(envelope, index, "semantic.queryCapabilityMismatch")
        if (!stillAdmitted()) return refuse(envelope, index, "semantic.providerAuthorityMismatch")
        if (cancellation.isCancellationRequested()) return refuse(envelope, index, "semantic.requestCancelled")
        val result = if (delegate is ProvenancedSemanticQueryProvider)
            delegate.executeWithProvenance(snapshot, index, envelope, cancellation)
        else SemanticQueryExecution(delegate.query(snapshot, index, envelope, cancellation))
        if (!stillAdmitted() || !matches(result, snapshot, index, envelope))
            return refuse(envelope, index, "semantic.providerAuthorityMismatch")
        if (result.response !is SemanticQueryResponse.Refused && cancellation.isCancellationRequested())
            return refuse(envelope, index, "semantic.requestCancelled")
        return result
    }

    private fun stillAdmitted(): Boolean = delegate.languageId == languageId && delegate.providerId == providerId &&
        delegate.capabilities().singleOrNull { it.kind == admitted.kind } == admitted

    private fun matches(
        result: SemanticQueryExecution, snapshot: ProjectSnapshot, index: WorkspaceIndex, envelope: SemanticQueryEnvelope,
    ): Boolean {
        val response = result.response
        if (response.requestId != envelope.requestId || kind(response) != admitted.kind) return false
        if (result.provenanceHash?.let { !Regex("[0-9a-f]{64}").matches(it) } == true) return false
        if (response is SemanticQueryResponse.Refused)
            return response.currentSnapshotHash == index.snapshotHash && response.currentIndexGeneration == index.generation
        val authority = attestation(response) ?: return false
        return snapshot.hash == index.snapshotHash && envelope.expectedSnapshotHash == index.snapshotHash &&
            (envelope.expectedIndexGeneration == null || envelope.expectedIndexGeneration == index.generation) &&
            authority.providerId == providerId && authority.backend == backend && authority.evidence == admitted.evidence &&
            authority.completeness == admitted.completeness && authority.snapshotHash == index.snapshotHash &&
            authority.indexGeneration == index.generation && authority.document == envelope.document
    }

    private fun refuse(envelope: SemanticQueryEnvelope, index: WorkspaceIndex, code: String) = SemanticQueryExecution(
        SemanticQueryResponse.Refused(envelope.requestId, envelope.query.kind, code,
            if (code == "semantic.requestCancelled") "Interactive semantic query was cancelled"
            else "Semantic provider response or query does not match admitted authority", index.snapshotHash, index.generation),
    )

    private fun kind(response: SemanticQueryResponse): SemanticQueryKind = when (response) {
        is SemanticQueryResponse.Symbols -> response.kind
        is SemanticQueryResponse.Completion -> SemanticQueryKind.COMPLETION
        is SemanticQueryResponse.Hover -> SemanticQueryKind.HOVER
        is SemanticQueryResponse.SignatureHelp -> SemanticQueryKind.SIGNATURE_HELP
        is SemanticQueryResponse.Definition -> SemanticQueryKind.DEFINITION
        is SemanticQueryResponse.References -> SemanticQueryKind.REFERENCES
        is SemanticQueryResponse.Refused -> response.kind
    }

    private fun attestation(response: SemanticQueryResponse): SemanticQueryAttestation? = when (response) {
        is SemanticQueryResponse.Symbols -> response.attestation
        is SemanticQueryResponse.Completion -> response.attestation
        is SemanticQueryResponse.Hover -> response.attestation
        is SemanticQueryResponse.SignatureHelp -> response.attestation
        is SemanticQueryResponse.Definition -> response.attestation
        is SemanticQueryResponse.References -> response.attestation
        is SemanticQueryResponse.Refused -> null
    }
}

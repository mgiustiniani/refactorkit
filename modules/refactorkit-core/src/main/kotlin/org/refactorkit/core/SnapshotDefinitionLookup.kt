package org.refactorkit.core

/** A saved-snapshot lookup that can distinguish absence from incomplete evidence. */
interface SnapshotDefinitionLookup {
    fun lookupDefinition(project: ProjectSnapshot, symbolId: SymbolId): SnapshotDefinitionResult
}

sealed interface SnapshotDefinitionResult {
    data class Found(val symbol: Symbol) : SnapshotDefinitionResult
    data object NotFound : SnapshotDefinitionResult

    /** A bounded diagnostic summary, detached from the provider's analysis cache. */
    data class AnalysisUnavailable(
        val diagnosticCount: Int,
        val firstDiagnostic: Diagnostic,
    ) : SnapshotDefinitionResult
}

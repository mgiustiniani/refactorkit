package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.Symbol
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult

sealed interface MixedKotlinImplementationResult {
    data class Available(val target: Symbol, val items: List<Symbol>) : MixedKotlinImplementationResult
    data class Refused(val code: String, val message: String) : MixedKotlinImplementationResult
}

/** Projects direct FIR interface edges with exact saved destination declarations. */
object MixedKotlinImplementations {
    const val PROVIDER = "kotlin-k2-fir-direct-implementations-v1"
    const val SCOPE = "kotlin-source-set-direct-implementations"

    fun find(
        cursor: SourceLocation,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinImplementationResult {
        fun unqualified() = MixedKotlinImplementationResult.Refused(
            "kotlin.implementationsUnavailable", "The selected Kotlin source set lacks complete compiler evidence",
        )
        fun cancelled() = MixedKotlinImplementationResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        if (cancellation.isCancellationRequested()) return cancelled()
        val symbols = compiler.symbols?.symbols ?: return unqualified()
        val relations = compiler.directImplementations ?: return unqualified()
        if (compiler.symbolFailure != null || compiler.attestation.process == null ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return unqualified()
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val matchedIds = compiler.usages.filter { contains(it.location) }.map { it.targetId }.toSet()
        val target = symbols.singleOrNull { it.id in matchedIds || contains(it.location) }
            ?.takeIf { it.kind == Symbol.Kind.INTERFACE }
            ?: return MixedKotlinImplementationResult.Refused(
                "kotlin.implementationsTargetUnsupported", "Select an interface declared in the saved Kotlin source set",
            )
        val symbolsByLocation = symbols.groupBy { it.location }
        val concreteKinds = setOf(Symbol.Kind.CLASS, Symbol.Kind.OBJECT, Symbol.Kind.ENUM)
        val destinations = buildList {
            for (edge in relations) {
                if (cancellation.isCancellationRequested()) return cancelled()
                if (edge.interfaceId != target.id) continue
                val symbol = symbolsByLocation[edge.location]?.singleOrNull()?.takeIf { it.kind in concreteKinds }
                    ?: return unqualified()
                add(symbol)
            }
        }
        return MixedKotlinImplementationResult.Available(target, destinations.distinctBy { it.id }.sortedWith(compareBy(
            { ProtocolPath.serialize(it.location.path) }, { it.location.range.start }, { it.location.range.end }, { it.id.value },
        )))
    }
}

package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.Symbol
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerSavedNavigation

enum class MixedKotlinNavigationQuery(
    val wire: String,
    val mode: KotlinCompilerSavedNavigation,
    val providerId: String,
    val scope: String,
) {
    IMPLEMENTATIONS("implementations", KotlinCompilerSavedNavigation.IMPLEMENTATIONS,
        "kotlin-k2-fir-direct-implementations-v1", "kotlin-source-set-direct-implementations"),
    HIERARCHY("typeHierarchy", KotlinCompilerSavedNavigation.HIERARCHY,
        "kotlin-k2-fir-type-hierarchy-v1", "kotlin-source-set-type-hierarchy"),
    CALL_HIERARCHY("callHierarchy", KotlinCompilerSavedNavigation.CALL_HIERARCHY,
        "kotlin-k2-fir-call-hierarchy-v1", "kotlin-source-set-direct-calls"),
}

enum class KotlinNavigationDirection(val wire: String) {
    SUPERTYPES("supertypes"),
    SUBTYPES("subtypes"),
    BOTH("both"),
    INCOMING("incoming"),
    OUTGOING("outgoing"),
}

sealed interface MixedKotlinNavigationItem {
    val symbol: Symbol

    data class Type(val relation: String, override val symbol: Symbol) : MixedKotlinNavigationItem

    data class Call(
        override val symbol: Symbol,
        val declaration: KotlinCompilerDeclarationEvidence,
        val sites: List<SourceLocation>,
    ) : MixedKotlinNavigationItem
}

sealed interface MixedKotlinNavigationResult {
    data class Available(val target: Symbol, val items: List<MixedKotlinNavigationItem>) : MixedKotlinNavigationResult
    data class Refused(val code: String, val message: String) : MixedKotlinNavigationResult
}

/** Projects FIR navigation between exact declarations in the bound Kotlin source set. */
object MixedKotlinSavedNavigation {
    private val concreteKinds = setOf(Symbol.Kind.CLASS, Symbol.Kind.OBJECT, Symbol.Kind.ENUM)
    private val typeKinds = concreteKinds + Symbol.Kind.INTERFACE + Symbol.Kind.ANNOTATION

    fun find(
        cursor: SourceLocation,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        query: MixedKotlinNavigationQuery,
        direction: KotlinNavigationDirection?,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinNavigationResult {
        fun unqualified() = MixedKotlinNavigationResult.Refused(
            "kotlin.${query.wire}Unavailable", "The selected Kotlin source set lacks complete compiler evidence",
        )
        fun cancelled() = MixedKotlinNavigationResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        if (cancellation.isCancellationRequested()) return cancelled()
        val symbols = compiler.symbols?.symbols ?: return unqualified()
        if (compiler.symbolFailure != null || compiler.attestation.process == null ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return unqualified()
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val matchedIds = buildSet {
            compiler.usages.filter { contains(it.location) }.forEach { add(it.targetId) }
            compiler.callSites.orEmpty().filter { contains(it.location) }.forEach { add(it.calleeId) }
        }
        val targetKinds = when (query) {
            MixedKotlinNavigationQuery.IMPLEMENTATIONS -> setOf(Symbol.Kind.INTERFACE)
            MixedKotlinNavigationQuery.HIERARCHY -> typeKinds
            MixedKotlinNavigationQuery.CALL_HIERARCHY -> setOf(Symbol.Kind.FUNCTION)
        }
        if (query == MixedKotlinNavigationQuery.CALL_HIERARCHY && compiler.callSites == null) return unqualified()
        val target = symbols.singleOrNull { (it.id in matchedIds || contains(it.location)) && it.kind in targetKinds }
            ?: return MixedKotlinNavigationResult.Refused(
                "kotlin.${query.wire}TargetUnsupported",
                when (query) {
                    MixedKotlinNavigationQuery.IMPLEMENTATIONS -> "Select an interface declared in the saved Kotlin source set"
                    MixedKotlinNavigationQuery.HIERARCHY -> "Select a named type declared in the saved Kotlin source set"
                    MixedKotlinNavigationQuery.CALL_HIERARCHY -> "Select a named function declared in the saved Kotlin source set"
                },
            )
        if (query == MixedKotlinNavigationQuery.CALL_HIERARCHY) {
            val items = calls(target, symbols, compiler, requireNotNull(direction), cancellation)
            if (cancellation.isCancellationRequested()) return cancelled()
            return MixedKotlinNavigationResult.Available(target, items ?: return unqualified())
        }
        val relations = compiler.typeInheritance ?: return unqualified()
        val typesById = symbols.filter { it.kind in typeKinds }.associateBy { it.id }
        val typesByLocation = typesById.values.groupBy { it.location }
        val edges = buildList {
            for (relation in relations) {
                if (cancellation.isCancellationRequested()) return cancelled()
                val parent = typesById[relation.supertypeId] ?: return unqualified()
                val child = typesByLocation[relation.subtype]?.singleOrNull() ?: return unqualified()
                add(parent to child)
            }
        }
        val items = if (query == MixedKotlinNavigationQuery.IMPLEMENTATIONS) {
            buildList {
                for ((parent, child) in edges) {
                    if (parent != target) continue
                    if (child.kind !in concreteKinds) return unqualified()
                    add(MixedKotlinNavigationItem.Type("concreteType", child))
                }
            }
        } else {
            requireNotNull(direction)
            buildList {
                if (direction != KotlinNavigationDirection.SUPERTYPES) {
                    val children = edges.groupBy({ it.first }, { it.second })
                    val reachable = reachable(target, children, cancellation) ?: return cancelled()
                    addAll(reachable.map { MixedKotlinNavigationItem.Type("subtype", it) })
                }
                if (direction != KotlinNavigationDirection.SUBTYPES) {
                    val parents = edges.groupBy({ it.second }, { it.first })
                    val reachable = reachable(target, parents, cancellation) ?: return cancelled()
                    addAll(reachable.map { MixedKotlinNavigationItem.Type("supertype", it) })
                }
            }
        }
        return MixedKotlinNavigationResult.Available(target, items.distinct().sortedWith(compareBy(
            { it.relation }, { ProtocolPath.serialize(it.symbol.location.path) }, { it.symbol.location.range.start },
            { it.symbol.location.range.end }, { it.symbol.id.value },
        )))
    }

    private fun calls(
        target: Symbol,
        symbols: List<Symbol>,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        direction: KotlinNavigationDirection,
        cancellation: SemanticCancellationToken,
    ): List<MixedKotlinNavigationItem.Call>? {
        val functions = symbols.filter { it.kind == Symbol.Kind.FUNCTION }
        val byId = functions.associateBy { it.id }
        val byPosition = functions.groupBy { it.location.path to it.location.range.start }
        val sites = linkedMapOf<Symbol, MutableList<SourceLocation>>()
        for (call in compiler.callSites ?: return null) {
            if (cancellation.isCancellationRequested()) return null
            val caller = byPosition[call.location.path to call.callerStart]?.singleOrNull() ?: return null
            val callee = byId[call.calleeId] ?: return null
            val body = compiler.declarations[caller.id]?.bodyRange ?: return null
            if (call.location.range.start < body.start || call.location.range.end > body.end) return null
            val destination = when {
                direction == KotlinNavigationDirection.INCOMING && callee == target -> caller
                direction == KotlinNavigationDirection.OUTGOING && caller == target -> callee
                else -> continue
            }
            sites.getOrPut(destination) { mutableListOf() }.add(call.location)
        }
        val locationOrder = compareBy<SourceLocation>({ ProtocolPath.serialize(it.path) }, { it.range.start }, { it.range.end })
        return sites.entries.sortedWith(compareBy(locationOrder) { it.key.location }).map { (function, locations) ->
            val declaration = compiler.declarations[function.id]?.takeIf {
                it.jvmOwner.isNotEmpty() && it.jvmName.isNotEmpty() && it.jvmDescriptor.startsWith("(")
            } ?: return null
            MixedKotlinNavigationItem.Call(function, declaration, locations.distinct().sortedWith(locationOrder))
        }
    }

    private fun reachable(
        root: Symbol,
        adjacency: Map<Symbol, List<Symbol>>,
        cancellation: SemanticCancellationToken,
    ): List<Symbol>? {
        val visited = mutableSetOf(root)
        val pending = ArrayDeque<Symbol>()
        pending.add(root)
        return buildList {
            while (pending.isNotEmpty()) {
                if (cancellation.isCancellationRequested()) return null
                for (neighbor in adjacency[pending.removeFirst()].orEmpty()) {
                    if (visited.add(neighbor)) {
                        add(neighbor)
                        pending.add(neighbor)
                    }
                }
            }
        }
    }
}

package org.refactorkit.jvm

import org.refactorkit.core.SourceLocation
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdits
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import java.nio.file.Path

internal data class KotlinLocalTextChange(val start: Int, val end: Int, val text: String, val expressionOffset: Int = 0) {
    val delta: Int get() = text.length - (end - start)
}

internal class KotlinLocalBindingProjection(
    private val path: Path,
    private val beforeText: String,
    private val afterText: String,
    private val changes: List<KotlinLocalTextChange>,
) {
    private fun projected(offset: Int): Int = offset + changes.takeWhile { it.end <= offset }.sumOf(KotlinLocalTextChange::delta)

    fun expression(change: KotlinLocalTextChange, length: Int): SourceLocation =
        SourceLocation(path, TextEdits.rangeForOffset(afterText, projected(change.start) + change.expressionOffset, length))

    private fun location(location: SourceLocation): SourceLocation {
        if (location.path != path) return location
        val start = projected(TextEdits.offsetOf(beforeText, location.range.start))
        val end = projected(TextEdits.offsetOf(beforeText, location.range.end))
        return SourceLocation(path, TextEdits.rangeForOffset(afterText, start, end - start))
    }

    fun preservesBindings(
        before: KotlinCompilerDiagnosticsResult.Available,
        after: KotlinCompilerDiagnosticsResult.Available,
        oldExpressionRanges: Set<SourceLocation>,
        newExpressionRanges: Set<SourceLocation>,
        removed: SymbolId? = null,
        added: SymbolId? = null,
    ): Boolean {
        val original = before.symbols?.symbols.orEmpty().filterNot { it.id == removed }
        val retained = after.symbols?.symbols.orEmpty().filterNot { it.id == added }
        val transformed = retained.groupBy { Triple(it.kind, it.name, it.location) }
        val identities = original.associate { symbol ->
            val peer = transformed[Triple(symbol.kind, symbol.name, location(symbol.location))]?.singleOrNull() ?: return false
            symbol.id to peer.id
        }
        if (original.size != retained.size || identities.values.toSet().size != original.size) return false
        for (symbol in original) {
            val mapped = identities.getValue(symbol.id)
            val actual = after.declarations[mapped]?.copy(declarationRange = null, bodyRange = null)
            val previous = before.declarations[symbol.id]?.let {
                // Local identities use source-order ordinals. The projected declaration range pins the same local.
                val identity = if (symbol.kind == Symbol.Kind.VARIABLE) actual?.jvmIdentity ?: return false else it.jvmIdentity
                it.copy(id = mapped, jvmIdentity = identity, declarationRange = null, bodyRange = null)
            }
            if (previous != actual) return false
        }
        fun SourceLocation.within(outer: SourceLocation) =
            path == outer.path && range.start >= outer.range.start && range.end <= outer.range.end

        val existing = before.usages.filterNot { it.targetId == removed }.map { usage ->
            usage.copy(targetId = identities[usage.targetId] ?: return false, location = location(usage.location), integerInlineCall = null)
        }
        return existing.toSet() == after.usages.filterNot { it.targetId == added }.map { it.copy(integerInlineCall = null) }.toSet() &&
            before.externalTypeUsages.map { it.copy(location = location(it.location)) }.toSet() == after.externalTypeUsages.toSet() &&
            before.externalCallableUsages.filterNot { call -> oldExpressionRanges.any { call.location.within(it) } }
                .map { it.copy(location = location(it.location)) }.toSet() ==
                after.externalCallableUsages.filterNot { call -> newExpressionRanges.any { call.location.within(it) } }.toSet() &&
            before.externalFieldUsages.map { it.copy(location = location(it.location)) }.toSet() == after.externalFieldUsages.toSet() &&
            before.callableReferences?.map { it.copy(targetId = it.targetId?.let(identities::getValue), location = location(it.location)) }?.toSet() ==
                after.callableReferences?.toSet()
    }
}

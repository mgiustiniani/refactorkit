package org.refactorkit.jvm

import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SnapshotReadCapability
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.kotlin.KotlinAdapterRegistration
import org.refactorkit.kotlin.KotlinCompilerSymbolsResult
import org.refactorkit.kotlin.KotlinLanguageAdapter
import java.nio.file.Path

/** Select declarations from the saved compiler capture while retaining its attestation. */
object KotlinSavedCompilerDeclarations {
    data class Selection(val query: String, val path: Path?, val symbolId: SymbolId?)

    data class Read(val compiler: KotlinCompilerSymbolsResult, val symbols: List<Symbol>)

    private data class OutlineInput(val snapshot: ProjectSnapshot, val cancellation: SemanticCancellationToken)

    private val search = SnapshotReadCapability("workspaceSymbols", SemanticEvidenceKind.COMPILER,
        KotlinLanguageAdapter::class.java, KotlinLanguageAdapter::compilerSymbols)
    private val definition = SnapshotReadCapability("definition", SemanticEvidenceKind.COMPILER,
        KotlinLanguageAdapter::class.java, KotlinLanguageAdapter::compilerSymbols)
    private val documentSymbols = SnapshotReadCapability(
        "documentSymbols", SemanticEvidenceKind.COMPILER, KotlinLanguageAdapter::class.java,
    ) { adapter, input: OutlineInput -> adapter.compilerOutline(input.snapshot, input.cancellation) }

    fun read(registry: LanguageAdapterRegistry, snapshot: ProjectSnapshot, selection: Selection): Read? {
        val capability = if (selection.symbolId == null) search else definition
        val compilerRead = registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, capability) ?: return null
        return select(compilerRead(snapshot), selection)
    }

    fun outline(
        registry: LanguageAdapterRegistry,
        snapshot: ProjectSnapshot,
        path: Path,
        cancellation: SemanticCancellationToken,
    ): Read? {
        val compilerRead = registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, documentSymbols) ?: return null
        return select(compilerRead(OutlineInput(snapshot, cancellation)), Selection("", path, null))
    }

    fun select(compiler: KotlinCompilerSymbolsResult, selection: Selection): Read {
        val symbols = (compiler as? KotlinCompilerSymbolsResult.Available)?.index?.symbols.orEmpty().filter {
            it.name.contains(selection.query, ignoreCase = true) &&
                (selection.path == null || it.location.path == selection.path) &&
                (selection.symbolId == null || it.id == selection.symbolId)
        }
        return Read(compiler, symbols)
    }
}

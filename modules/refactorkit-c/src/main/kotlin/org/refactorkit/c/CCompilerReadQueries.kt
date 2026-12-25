package org.refactorkit.c

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ExternalSemanticProcessManager
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.TextEdits
import java.nio.file.Path
import java.security.MessageDigest

internal enum class CCompilerReadFailureKind { INVALID_ARGUMENT, UNAVAILABLE, SNAPSHOT_CHANGED, SYMBOL_NOT_FOUND }

internal class CCompilerReadFailure(
    val kind: CCompilerReadFailureKind,
    message: String,
    val code: String? = null,
    val details: Map<String, String> = emptyMap(),
) : IllegalStateException(message)

internal fun invalidCCompilerRead(message: String): Nothing =
    throw CCompilerReadFailure(CCompilerReadFailureKind.INVALID_ARGUMENT, message)

internal fun refuseCCompilerRead(
    code: String,
    message: String,
    kind: CCompilerReadFailureKind = CCompilerReadFailureKind.UNAVAILABLE,
    details: Map<String, String> = emptyMap(),
): Nothing = throw CCompilerReadFailure(kind, "$code: $message", code, details)

internal data class CCompilerSnapshotRead<Selection>(
    val snapshot: ProjectSnapshot,
    val expectedSnapshotHash: String,
    val selection: Selection,
    val cancellation: SemanticCancellationToken = SemanticCancellationToken.NONE,
)

internal data class CCompilerSearchSelection(val query: String, val limit: Int)

internal sealed interface CCompilerNavigationTarget {
    data class Declaration(val id: String) : CCompilerNavigationTarget
    data class Cursor(
        val file: Path,
        val position: SourcePosition,
        val expectedSourceSha256: String? = null,
    ) : CCompilerNavigationTarget
}

internal fun requireCCursorActive(cancellation: SemanticCancellationToken) {
    if (cancellation.isCancellationRequested()) {
        refuseCCompilerRead("intelligence.cancelled", "C compiler query was cancelled")
    }
}

internal data class CCompilerNavigationSelection(
    val target: CCompilerNavigationTarget,
    val includeDeclaration: Boolean,
    val limit: () -> Int,
)

internal data class CCompilerReadEvidence(
    val root: Path,
    val snapshotHash: String,
    val compilationContextHash: String,
    val toolchain: ClangSemanticToolchain,
    val sources: CCompilerReadSources,
    val hasSupplementalBindings: Boolean,
)

internal data class CCompilerDeclarations(
    val items: List<CCompilerDeclaration>,
    val evidence: CCompilerReadEvidence,
    val queryTotal: Int? = null,
    val queryTruncated: Boolean = false,
)

internal data class CCompilerDefinition(
    val requestedSymbolId: String,
    val declaration: CCompilerDeclaration,
    val site: CCompilerNavigationSite,
    val evidence: CCompilerReadEvidence,
)

internal data class CCompilerReferences(
    val requestedSymbolId: String,
    val declaration: CCompilerDeclaration,
    val items: List<CCompilerNavigationSite>,
    val total: Int,
    val evidence: CCompilerReadEvidence,
) {
    val truncated: Boolean get() = items.size < total
}

/** Snapshot-bound compiler work shared by symbol IDs and editor cursors. */
internal class CCompilerReadQueries(private val discover: () -> ClangSemanticToolchain) {
    private enum class Kind(val prefix: String) { SEARCH("c.search"), NAVIGATION("c.navigation") }

    private data class Capture(
        val facts: CBoundedTranslationUnitAsts,
        val index: CCompilerDeclarationIndex,
        val prototypeTags: CPrototypeTagNavigationFacts?,
        val evidence: CCompilerReadEvidence,
    )

    fun search(request: CCompilerSnapshotRead<CCompilerSearchSelection>): CCompilerDeclarations =
        read(request, Kind.SEARCH) { capture ->
            val selected = capture.index.search(request.selection.query, limit = request.selection.limit)
            CCompilerDeclarations(selected.items, capture.evidence, selected.total, selected.truncated)
        }

    fun documentSymbols(request: CCompilerSnapshotRead<Path>): CCompilerDeclarations =
        read(request, Kind.SEARCH) { capture ->
            val selected = capture.index.declarations.filter { it.file == request.selection }
                .distinctBy { listOf(it.file, it.range, it.kind, it.name) }
            if (selected.size > 200) refuseCCompilerRead("c.editor.resultLimit", "Complete C outline exceeds the editor result limit")
            CCompilerDeclarations(selected, capture.evidence)
        }

    fun definition(request: CCompilerSnapshotRead<CCompilerNavigationSelection>): CCompilerDefinition? =
        navigate(request) { capture ->
            val selection = request.selection
            val captured = capturedCursorFamily(selection.target, capture)
            val symbol = captured?.selected?.id ?: symbolId(request, capture) ?: return@navigate null
            selection.limit()
            val facts = captured ?: navigationFacts(capture, symbol, selection.target)
            requireSelectedOccurrence(selection.target, facts)
            val site = facts.definitions.singleOrNull()
                ?: if (selection.target is CCompilerNavigationTarget.Cursor) return@navigate null
                else refuseCCompilerRead(
                    "c.navigation.definitionUnavailable",
                    "The captured declaration has no complete definition",
                    details = mapOf("familyFailure" to CCompilerNavigationRefusal.DEFINITION_UNAVAILABLE.name),
                )
            val candidates = capture.index.declarations.filter {
                it.file == site.file && it.range == site.range && it.kind == facts.selected.kind
            }
            val declaration = candidates.singleOrNull { it.translationUnit == facts.selected.translationUnit }
                ?: candidates.singleOrNull()
                ?: refuseCCompilerRead("c.navigation.definitionAmbiguous", "Definition lacks a unique captured compiler context")
            CCompilerDefinition(symbol, declaration, site, capture.evidence)
        }

    fun references(request: CCompilerSnapshotRead<CCompilerNavigationSelection>): CCompilerReferences? =
        navigate(request) { capture ->
            val selection = request.selection
            val captured = capturedCursorFamily(selection.target, capture)
            val symbol = captured?.selected?.id ?: symbolId(request, capture) ?: return@navigate null
            val limit = selection.limit()
            val facts = captured ?: navigationFacts(capture, symbol, selection.target)
            requireSelectedOccurrence(selection.target, facts)
            val sites = facts.references + if (selection.includeDeclaration) facts.declarations else emptyList()
            val unique = sites.groupBy { it.file to it.range }.values.map { observations ->
                observations.first().copy(translationUnits = observations.flatMap { it.translationUnits }.toSet())
            }.sortedWith(compareBy({ it.file.toString() }, { it.range.start.line }, { it.range.start.character }))
            val result = CCompilerReferences(symbol, facts.selected, unique.take(limit), unique.size, capture.evidence)
            if (selection.target is CCompilerNavigationTarget.Cursor && result.truncated) {
                refuseCCompilerRead("c.editor.resultLimit", "Complete C references exceed the editor result limit")
            }
            result
        }

    private fun <Output> navigate(
        request: CCompilerSnapshotRead<CCompilerNavigationSelection>,
        action: (Capture) -> Output,
    ): Output {
        requireCCursorActive(request.cancellation)
        val cursor = request.selection.target as? CCompilerNavigationTarget.Cursor
        cursor?.expectedSourceSha256?.let { expected ->
            val source = request.snapshot.files.singleOrNull {
                it.path == cursor.file && it.languageId == "c" && it.path.toString().endsWith(".c")
            } ?: refuseCCompilerRead("c.navigation.cursorSourceUnavailable", "C cursor queries require a captured translation-unit source")
            val actual = MessageDigest.getInstance("SHA-256").digest(source.content.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            if (actual != expected) {
                refuseCCompilerRead("c.navigation.sourceStale", "Expected saved C source digest is stale", CCompilerReadFailureKind.SNAPSHOT_CHANGED)
            }
            try {
                TextEdits.offsetOf(source.content, cursor.position)
            } catch (_: IllegalArgumentException) {
                refuseCCompilerRead("c.navigation.cursorUnavailable", "C cursor is outside the captured source")
            }
        }
        return read(request, Kind.NAVIGATION, action)
    }

    private fun requireSelectedOccurrence(target: CCompilerNavigationTarget, facts: CCompilerNavigationFacts) {
        if (target !is CCompilerNavigationTarget.Cursor || target.expectedSourceSha256 == null) return
        if (!facts.hasOccurrenceAt(target.file, target.position)) {
            refuseCCompilerRead("c.navigation.cursorUnavailable", "No captured C declaration or reference covers the exact cursor")
        }
    }

    private fun capturedCursorFamily(target: CCompilerNavigationTarget, capture: Capture): CCompilerNavigationFacts? {
        if (target !is CCompilerNavigationTarget.Cursor || target.expectedSourceSha256 == null) return null
        return CInternalFunctionCursorBinding.resolve(capture.facts, capture.index, target.file, target.position, capture.prototypeTags)
    }

    private fun navigationFacts(
        capture: Capture,
        symbol: String,
        target: CCompilerNavigationTarget,
    ): CCompilerNavigationFacts =
        when (val result = CCompilerNavigationFactsDecoder.decode(
            capture.facts.asts, capture.facts.sources, symbol, capture.facts.logicalPaths, capture.prototypeTags,
        )) {
            is CCompilerNavigationReadout.Found -> result.facts
            CCompilerNavigationReadout.NotFound -> refuseCCompilerRead(
                "c.navigation.symbolNotFound", "The symbol is absent from this captured native index",
                CCompilerReadFailureKind.SYMBOL_NOT_FOUND,
            )
            is CCompilerNavigationReadout.Refused -> refuseCCompilerRead(
                if (target is CCompilerNavigationTarget.Cursor && target.expectedSourceSha256 != null &&
                    result.reason == CCompilerNavigationRefusal.AMBIGUOUS_DEFINITION
                ) "c.navigation.cursorAmbiguous" else "c.navigation.familyUnavailable",
                "${result.reason.name}: ${result.detail}",
                details = mapOf("familyFailure" to result.reason.name, "bindingDetail" to result.detail),
            )
        }

    private fun symbolId(request: CCompilerSnapshotRead<CCompilerNavigationSelection>, capture: Capture): String? =
        when (val target = request.selection.target) {
            is CCompilerNavigationTarget.Declaration -> target.id
            is CCompilerNavigationTarget.Cursor -> cursorDeclaration(request.snapshot, target, capture, request.cancellation)?.id
        }

    private fun cursorDeclaration(
        snapshot: ProjectSnapshot,
        cursor: CCompilerNavigationTarget.Cursor,
        capture: Capture,
        cancellation: SemanticCancellationToken,
    ): CCompilerDeclaration? {
        val recordBinding = CRecordCursorBinding.resolve(capture.facts.asts, capture.facts.sources, capture.index,
            cursor.file, cursor.position, capture.facts.logicalPaths, capture.prototypeTags)
        when (recordBinding) {
            is CRecordCursorReadout.Found -> return recordBinding.declaration
            is CRecordCursorReadout.Refused -> refuseCCompilerRead(
                if (cursor.expectedSourceSha256 != null && recordBinding.reason == CRecordCursorRefusal.AMBIGUOUS_BINDING)
                    "c.navigation.cursorAmbiguous" else "c.editor.bindingUnavailable",
                "Original C record cursor binding is unavailable",
                details = mapOf("nativeRefusal" to recordBinding.reason.name),
            )
            CRecordCursorReadout.NotRecordCursor -> Unit
        }
        val anchor = try {
            ExternalSemanticProcessManager().use { manager ->
                val toolchain = capture.evidence.toolchain
                val client = ClangdSemanticClient.forRead(toolchain, manager, cancellation)
                CSymbolNavigation(toolchain, manager, client).use { navigation ->
                    navigation.start(snapshot)
                    navigation.definition(snapshot.workspace.root.resolve(cursor.file), cursor.position.line, cursor.position.character)
                }
            }
        } catch (failure: CCompilerReadFailure) {
            throw failure
        } catch (failure: Exception) {
            if (cursor.expectedSourceSha256 == null) throw failure
            refuseCCompilerRead("c.navigation.cursorUnavailable", "C compiler cursor acquisition could not be completed")
        }
        val point = when (anchor) {
            is CSymbolNavigationResult.Found -> anchor.definition
            is CSymbolNavigationResult.NotFound -> return null
            is CSymbolNavigationResult.Unavailable -> refuseCCompilerRead(
                if (cursor.expectedSourceSha256 != null && anchor.diagnostics.firstOrNull()?.code == "clangd.definitionAmbiguous")
                    "c.navigation.cursorAmbiguous" else "c.editor.bindingUnavailable",
                "Native cursor binding is unavailable",
                details = mapOf("nativeRefusal" to (anchor.diagnostics.firstOrNull()?.code ?: "unknown")),
            )
        }
        val absolute = point.file.toAbsolutePath().normalize()
        val relative = if (absolute.startsWith(snapshot.workspace.root)) snapshot.workspace.root.relativize(absolute)
        else capture.evidence.sources.logicalSdkPath(absolute)
            ?: refuseCCompilerRead("c.editor.bindingUnavailable", "Native binding escapes captured inputs")
        val declarations = capture.index.declarations.filter {
            it.file == relative && it.range.start == SourcePosition(point.startLine, point.startCharacter)
        }
        val candidates = declarations.map { listOf(it.file, it.range, it.kind, it.name, it.lookupSpace, it.linkage) }.distinct()
        if (candidates.size != 1) {
            val code = when {
                cursor.expectedSourceSha256 == null -> "c.editor.bindingUnavailable"
                candidates.isEmpty() -> "c.navigation.cursorUnavailable"
                else -> "c.navigation.cursorAmbiguous"
            }
            refuseCCompilerRead(code, "Native cursor and compiler declaration identities do not agree")
        }
        return declarations.singleOrNull { it.translationUnit == cursor.file }
            ?: declarations.sortedBy { it.translationUnit.toString() }.first()
    }

    private fun <Output> read(request: CCompilerSnapshotRead<*>, kind: Kind, action: (Capture) -> Output): Output {
        requireCCursorActive(request.cancellation)
        val snapshot = request.snapshot
        val expected = request.expectedSnapshotHash
        if (!expected.matches(Regex("[0-9a-f]{64}"))) invalidCCompilerRead("C query snapshot hash is invalid")
        if (expected != snapshot.hash || snapshot.copy().hash != expected) {
            refuseCCompilerRead("${kind.prefix}.snapshotStale", "Expected C query snapshot is stale", CCompilerReadFailureKind.SNAPSHOT_CHANGED)
        }
        val toolchain = discover()
        requireCCursorActive(request.cancellation)
        return ExternalSemanticProcessManager().use { processes ->
            val acquisition = CBoundedTranslationUnitFactsService(toolchain, processes, kind.prefix, allowUnrelatedSources = true)
            val captured = when (val result = acquisition.analyze(snapshot, snapshot, request.cancellation)) {
                is CBoundedTranslationUnitCompilerResult.Available -> result
                is CBoundedTranslationUnitCompilerResult.Unavailable -> refuse(result.diagnostic)
            }
            requireCCursorActive(request.cancellation)
            val readSources = when (val result = CCompilerReadSources.create(snapshot.workspace.root,
                captured.facts.sources, captured.facts.logicalPaths, captured.facts.readOnlySources,
                toolchain.readOnlySdkInputs.provenance)) {
                is CCompilerReadSourceResult.Available -> result.sources
                is CCompilerReadSourceResult.Refused -> refuseCCompilerRead(
                    "${kind.prefix}.projectionUnavailable", result.reason.name,
                    details = mapOf("projectionFailure" to result.reason.name),
                )
            }
            val queryFacts = CBoundedTranslationUnitAsts(captured.facts.asts,
                readSources.sources, readSources.logicalPaths, captured.facts.readOnlySources)
            val index = when (val result = CCompilerDeclarationIndex.analyze(queryFacts.asts, queryFacts.sources, queryFacts.logicalPaths)) {
                is CCompilerDeclarationReadout.Found -> result.index
                is CCompilerDeclarationReadout.Refused -> refuseCCompilerRead(
                    "${kind.prefix}.projectionUnavailable", result.reason.name,
                    details = mapOf("projectionFailure" to result.reason.name),
                )
            }
            // Expected not-found and refusal results also require current input and tool evidence.
            val output = try {
                val prototypeTags = when (val result = CPrototypeTagFactsAcquisition.capture(
                    snapshot, queryFacts, toolchain, processes, kind.prefix, request.cancellation,
                )) {
                    CPrototypeTagAcquisitionResult.NotRequired -> null
                    is CPrototypeTagAcquisitionResult.Available -> result.facts
                    is CPrototypeTagAcquisitionResult.Unavailable -> refuse(result.diagnostic)
                }
                val declarations = if (prototypeTags == null) index else index.withPrototypeTags(prototypeTags)
                val evidence = CCompilerReadEvidence(snapshot.workspace.root, snapshot.hash, captured.context.identity,
                    toolchain, readSources, prototypeTags?.declarations?.isNotEmpty() == true)
                requireCCursorActive(request.cancellation)
                Result.success(action(Capture(queryFacts, declarations, prototypeTags, evidence)))
            } catch (failure: CCompilerReadFailure) {
                Result.failure(failure)
            }
            requireCCursorActive(request.cancellation)
            try {
                acquisition.requireCurrent(snapshot)
            } catch (failure: CBoundedTranslationUnitFailure) {
                refuse(failure.diagnostic)
            }
            if (!CCompilationSnapshotCapture.compilerIsCurrent(toolchain)) {
                refuseCCompilerRead("${kind.prefix}.compilerUnavailable", "Retained compiler identity changed during query")
            }
            requireCCursorActive(request.cancellation)
            output.getOrThrow()
        }
    }

    private fun refuse(diagnostic: Diagnostic): Nothing {
        val code = diagnostic.code ?: "c.query.unavailable"
        val kind = if (code.endsWith(".snapshotChanged")) CCompilerReadFailureKind.SNAPSHOT_CHANGED
        else CCompilerReadFailureKind.UNAVAILABLE
        refuseCCompilerRead(code, diagnostic.message, kind)
    }
}

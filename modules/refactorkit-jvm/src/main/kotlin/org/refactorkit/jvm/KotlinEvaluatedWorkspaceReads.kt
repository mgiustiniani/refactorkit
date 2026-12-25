package org.refactorkit.jvm

import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.LanguageAdapter
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.LanguageCapability
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SnapshotReadCapability
import org.refactorkit.core.Symbol
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinAdapterRegistration
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsAttestation
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Admits evaluated Kotlin reads for the compiler owned by the active semantic lease. */
object KotlinEvaluatedWorkspaceReads {
    val workspaceSymbols = capability(KotlinWorkspaceSymbols.CAPABILITY, "kotlin-k2-evaluated-workspace-symbols-v1")
    val jvmLaunchers = capability("verifiedJvmLauncher", "kotlin-k2-jvm-entry-points-v1")
    private val documentSymbols = KotlinAdapterRegistration.descriptor().capabilities.single { it.operation == "documentSymbols" }

    fun interface Read {
        fun query(context: JavaBoundContext, cancellation: SemanticCancellationToken): KotlinWorkspaceSymbols.Catalogue?
    }

    fun interface OutlineRead {
        fun query(context: JavaBoundContext, cancellation: SemanticCancellationToken): Outline
    }

    fun interface DiagnosticsRead {
        fun query(context: JavaBoundContext, cancellation: SemanticCancellationToken): MixedKotlinReadResult
    }

    fun interface CursorRead {
        fun query(
            context: JavaBoundContext,
            selection: KotlinCursorNavigation.Selection,
            cancellation: SemanticCancellationToken,
        ): KotlinCursorNavigation.Result
    }

    sealed interface Outline {
        data class Available(
            val attestation: KotlinCompilerDiagnosticsAttestation,
            val javaEvidence: MixedKotlinJavaEvidence,
            val symbols: List<Symbol>,
        ) : Outline

        data class Refused(val code: String, val message: String) : Outline
    }

    private data class Search(
        val context: JavaBoundContext,
        val query: String,
        val limit: Int,
        val cancellation: SemanticCancellationToken,
    )

    private data class Launch(
        val context: JavaBoundContext,
        val scope: KotlinWorkspaceSymbols.SourceSet,
        val limit: Int,
        val cancellation: SemanticCancellationToken,
        val selection: KotlinWorkspaceSymbols.EntryPointSelection?,
    )

    private data class SavedDocument(
        val context: JavaBoundContext,
        val path: Path,
        val cancellation: SemanticCancellationToken,
    )

    private data class CursorRequest(
        val context: JavaBoundContext,
        val kind: KotlinCursorNavigation.Kind,
        val selection: KotlinCursorNavigation.Selection,
        val cancellation: SemanticCancellationToken,
    )

    private class EvaluatedAdapter(
        kotlin: KotlinLanguageAdapter,
        private val toolchain: KotlinSemanticToolchain,
    ) : LanguageAdapter by kotlin {
        fun search(input: Search) =
            KotlinWorkspaceSymbols.search(input.context, toolchain, input.query, input.limit, input.cancellation)

        fun launchers(input: Launch) = KotlinWorkspaceSymbols.entryPoints(
            input.context, toolchain, input.scope, input.limit, input.cancellation, input.selection,
        )

        fun savedDiagnostics(input: SavedDocument): MixedKotlinReadResult =
            MixedKotlinReadService.analyzeSavedDiagnostics(input.context, input.path, toolchain, input.cancellation)

        fun cursor(input: CursorRequest): KotlinCursorNavigation.Result =
            KotlinCursorNavigation.read(input.context, input.kind, input.selection, toolchain, input.cancellation)

        fun outline(input: SavedDocument): Outline {
            val (context, path, cancellation) = input
            return when (val mixed = MixedKotlinReadService.analyzeDocumentOutline(
                context, context.snapshot, path, toolchain, cancellation, setOf(path),
            )) {
                is MixedKotlinReadResult.Refused -> Outline.Refused(mixed.code, mixed.message)
                is MixedKotlinReadResult.Available -> {
                    val compiler = mixed.compiler as? KotlinCompilerDiagnosticsResult.Available
                    val symbols = compiler?.symbols
                    if (compiler == null || compiler.symbolFailure != null || compiler.attestation.process == null ||
                        symbols == null || compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
                        Outline.Refused(
                            "kotlin.symbolCompilationFailed", "Kotlin symbols require a snapshot that compiles successfully",
                        )
                    } else {
                        Outline.Available(compiler.attestation, mixed.javaEvidence, symbols.symbols.filter { it.location.path == path })
                    }
                }
            }
        }
    }

    private val searchRead = SnapshotReadCapability(
        workspaceSymbols.operation, workspaceSymbols.evidence, EvaluatedAdapter::class.java, EvaluatedAdapter::search,
    )
    private val launcherRead = SnapshotReadCapability(
        jvmLaunchers.operation, jvmLaunchers.evidence, EvaluatedAdapter::class.java, EvaluatedAdapter::launchers,
    )
    private val outlineRead = SnapshotReadCapability(
        documentSymbols.operation, SemanticEvidenceKind.COMPILER, EvaluatedAdapter::class.java, EvaluatedAdapter::outline,
    )

    private val diagnosticsRead = SnapshotReadCapability(
        KotlinSavedDiagnostics.capability.operation, KotlinSavedDiagnostics.capability.evidence,
        EvaluatedAdapter::class.java, EvaluatedAdapter::savedDiagnostics,
    )

    private val cursorCapabilities = KotlinCursorNavigation.Kind.entries.associateWith {
        capability(it.operation, KotlinCompilerDiagnostics.SYMBOL_BACKEND)
    }
    private val cursorReads = cursorCapabilities.mapValues { (_, declaration) ->
        SnapshotReadCapability(declaration.operation, declaration.evidence, EvaluatedAdapter::class.java, EvaluatedAdapter::cursor)
    }

    fun registration(kotlin: KotlinLanguageAdapter, toolchain: KotlinSemanticToolchain) = RegisteredLanguageAdapter(
        KotlinAdapterRegistration.descriptor().copy(
            capabilities = listOf(workspaceSymbols, jvmLaunchers, documentSymbols, KotlinSavedDiagnostics.capability) +
                cursorCapabilities.values,
        ),
        EvaluatedAdapter(kotlin, toolchain),
    )

    fun search(registry: LanguageAdapterRegistry, query: String, limit: Int): Read? {
        val read = registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, searchRead) ?: return null
        return Read { context, cancellation -> read(Search(context, query, limit, cancellation)) }
    }

    fun launchers(
        registry: LanguageAdapterRegistry,
        scope: KotlinWorkspaceSymbols.SourceSet,
        limit: Int,
        selection: KotlinWorkspaceSymbols.EntryPointSelection?,
    ): Read? {
        val read = registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, launcherRead) ?: return null
        return Read { context, cancellation -> read(Launch(context, scope, limit, cancellation, selection)) }
    }

    fun documentOutline(registry: LanguageAdapterRegistry, path: Path): OutlineRead? {
        val read = registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, outlineRead) ?: return null
        return OutlineRead { context, cancellation -> read(SavedDocument(context, path, cancellation)) }
    }

    fun diagnostics(registry: LanguageAdapterRegistry, path: Path): DiagnosticsRead? {
        val read = registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, diagnosticsRead) ?: return null
        return DiagnosticsRead { context, cancellation -> read(SavedDocument(context, path, cancellation)) }
    }

    fun cursorNavigation(registry: LanguageAdapterRegistry, kind: KotlinCursorNavigation.Kind): CursorRead? {
        val read = registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, cursorReads.getValue(kind)) ?: return null
        return CursorRead { context, selection, cancellation -> read(CursorRequest(context, kind, selection, cancellation)) }
    }

    private fun capability(operation: String, backend: String) = LanguageCapability(
        operation = operation,
        stability = CapabilityStability.EXPERIMENTAL,
        evidence = SemanticEvidenceKind.COMPILER,
        mutationAuthority = MutationAuthority.NONE,
        backend = backend,
        extensions = setOf("kt"),
    )
}

package org.refactorkit.clojure

import org.refactorkit.core.AdapterExecutionMode
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.DiagnosticRangeCapability
import org.refactorkit.core.DiagnosticSnapshotMode
import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterResourceLimits
import org.refactorkit.core.LanguageAdapterRuntime
import org.refactorkit.core.LanguageCapability
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.SemanticEvidenceKind

object ClojureLanguageAdapter {
    const val LANGUAGE_ID: String = "clojure"
    const val BACKEND_ID: String = "clojure-reader-kondo-lsp"

    fun descriptor(
        hasCljKondo: Boolean = false,
        hasClojureLsp: Boolean = false,
    ): LanguageAdapterDescriptor {
        val runtime = LanguageAdapterRuntime(
            executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
            supportsTimeout = true,
            supportsCancellation = false,
            usesWorkspaceOverlay = false,
            recordsProcessProvenance = true,
            limits = LanguageAdapterResourceLimits(
                requestTimeoutMillis = ClojureToolchain.DEFAULT_TIMEOUT_MS,
                maxInputBytes = ClojureToolchain.MAX_SOURCE_BYTES.toLong(),
                maxOutputBytes = ClojureToolchain.MAX_OUTPUT_BYTES.toLong(),
                maxProcesses = 1,
            ),
        )
        return LanguageAdapterDescriptor(
            languageId = LANGUAGE_ID,
            extensions = setOf("clj", "cljs", "cljc", "edn"),
            backend = BACKEND_ID,
            runtime = runtime,
            capabilities = listOf(
                LanguageCapability(
                    operation = "diagnostics",
                    stability = if (hasCljKondo) CapabilityStability.EXPERIMENTAL else CapabilityStability.STRUCTURAL,
                    evidence = if (hasCljKondo) SemanticEvidenceKind.NATIVE_AST else SemanticEvidenceKind.STRUCTURAL_PARSE,
                    mutationAuthority = MutationAuthority.NONE,
                    diagnosticSnapshotModes = setOf(DiagnosticSnapshotMode.SAVED_DISK),
                    diagnosticRangeCapability = DiagnosticRangeCapability.EXACT_UTF16_OR_EXPLICIT_PARTIAL,
                ),
                LanguageCapability(
                    operation = "renameSymbol",
                    stability = if (hasClojureLsp) CapabilityStability.EXPERIMENTAL else CapabilityStability.REFUSED,
                    evidence = if (hasClojureLsp) SemanticEvidenceKind.LANGUAGE_SERVER else SemanticEvidenceKind.NONE,
                    mutationAuthority = if (hasClojureLsp) MutationAuthority.PROPOSAL_ONLY else MutationAuthority.NONE,
                ),
            ),
        )
    }
}

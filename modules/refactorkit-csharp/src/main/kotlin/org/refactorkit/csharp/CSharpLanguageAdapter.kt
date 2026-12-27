package org.refactorkit.csharp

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

object CSharpLanguageAdapter {
    const val LANGUAGE_ID: String = "csharp"
    const val BACKEND_ID: String = "roslyn-csharp-ls"

    fun descriptor(hasCSharpLs: Boolean = true): LanguageAdapterDescriptor {
        val runtime = LanguageAdapterRuntime(
            executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
            supportsTimeout = true,
            supportsCancellation = false,
            usesWorkspaceOverlay = false,
            recordsProcessProvenance = true,
            limits = LanguageAdapterResourceLimits(
                requestTimeoutMillis = CSharpToolchain.DEFAULT_TIMEOUT_MS,
                maxInputBytes = CSharpToolchain.MAX_SOURCE_BYTES.toLong(),
                maxOutputBytes = CSharpToolchain.MAX_OUTPUT_BYTES.toLong(),
                maxProcesses = 1,
            ),
        )
        return LanguageAdapterDescriptor(
            languageId = LANGUAGE_ID,
            extensions = setOf("cs", "csx"),
            backend = BACKEND_ID,
            runtime = runtime,
            capabilities = listOf(
                LanguageCapability(
                    operation = "diagnostics",
                    stability = CapabilityStability.EXPERIMENTAL,
                    evidence = SemanticEvidenceKind.COMPILER,
                    mutationAuthority = MutationAuthority.NONE,
                    diagnosticSnapshotModes = setOf(DiagnosticSnapshotMode.SAVED_DISK),
                    diagnosticRangeCapability = DiagnosticRangeCapability.EXACT_UTF16_OR_EXPLICIT_PARTIAL,
                ),
                LanguageCapability(
                    operation = "renameSymbol",
                    stability = if (hasCSharpLs) CapabilityStability.EXPERIMENTAL else CapabilityStability.REFUSED,
                    evidence = if (hasCSharpLs) SemanticEvidenceKind.LANGUAGE_SERVER else SemanticEvidenceKind.NONE,
                    mutationAuthority = if (hasCSharpLs) MutationAuthority.PROPOSAL_ONLY else MutationAuthority.NONE,
                ),
            ),
        )
    }
}

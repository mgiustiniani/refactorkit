package org.refactorkit.scala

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

object ScalaLanguageAdapter {
    const val LANGUAGE_ID: String = "scala"
    const val BACKEND_ID: String = "scalac-metals"

    fun descriptor(hasMetals: Boolean = true): LanguageAdapterDescriptor {
        val runtime = LanguageAdapterRuntime(
            executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
            supportsTimeout = true,
            supportsCancellation = false,
            usesWorkspaceOverlay = false,
            recordsProcessProvenance = true,
            limits = LanguageAdapterResourceLimits(
                requestTimeoutMillis = ScalaToolchain.DEFAULT_TIMEOUT_MS,
                maxInputBytes = ScalaToolchain.MAX_SOURCE_BYTES.toLong(),
                maxOutputBytes = ScalaToolchain.MAX_OUTPUT_BYTES.toLong(),
                maxProcesses = 1,
            ),
        )
        return LanguageAdapterDescriptor(
            languageId = LANGUAGE_ID,
            extensions = setOf("scala", "sc"),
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
                    stability = if (hasMetals) CapabilityStability.EXPERIMENTAL else CapabilityStability.REFUSED,
                    evidence = if (hasMetals) SemanticEvidenceKind.LANGUAGE_SERVER else SemanticEvidenceKind.NONE,
                    mutationAuthority = if (hasMetals) MutationAuthority.PROPOSAL_ONLY else MutationAuthority.NONE,
                ),
            ),
        )
    }
}

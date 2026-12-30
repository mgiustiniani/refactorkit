package org.refactorkit.groovy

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

object GroovyLanguageAdapter {
    const val LANGUAGE_ID: String = "groovy"
    const val BACKEND_ID: String = "groovyc"

    fun descriptor(): LanguageAdapterDescriptor {
        val runtime = LanguageAdapterRuntime(
            executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
            supportsTimeout = true,
            supportsCancellation = false,
            usesWorkspaceOverlay = false,
            recordsProcessProvenance = true,
            limits = LanguageAdapterResourceLimits(
                requestTimeoutMillis = GroovyToolchain.DEFAULT_TIMEOUT_MS,
                maxInputBytes = GroovyToolchain.MAX_SOURCE_BYTES.toLong(),
                maxOutputBytes = GroovyToolchain.MAX_OUTPUT_BYTES.toLong(),
                maxProcesses = 1,
            ),
        )
        return LanguageAdapterDescriptor(
            languageId = LANGUAGE_ID,
            extensions = setOf("groovy", "gradle"),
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
                    operation = "definition",
                    stability = CapabilityStability.EXPERIMENTAL,
                    evidence = SemanticEvidenceKind.COMPILER,
                    mutationAuthority = MutationAuthority.NONE,
                ),
                LanguageCapability(
                    operation = "references",
                    stability = CapabilityStability.EXPERIMENTAL,
                    evidence = SemanticEvidenceKind.COMPILER,
                    mutationAuthority = MutationAuthority.NONE,
                ),
                LanguageCapability(
                    operation = "renameSymbol",
                    stability = CapabilityStability.EXPERIMENTAL,
                    evidence = SemanticEvidenceKind.COMPILER,
                    mutationAuthority = MutationAuthority.PROPOSAL_ONLY,
                ),
                LanguageCapability(
                    operation = "organizeImports",
                    stability = CapabilityStability.EXPERIMENTAL,
                    evidence = SemanticEvidenceKind.COMPILER,
                    mutationAuthority = MutationAuthority.PROPOSAL_ONLY,
                ),
            ),
        )
    }
}

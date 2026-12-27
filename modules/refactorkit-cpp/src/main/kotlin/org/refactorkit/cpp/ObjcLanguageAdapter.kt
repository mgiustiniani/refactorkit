package org.refactorkit.cpp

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

/**
 * Independent capability descriptor for Objective-C (`.m`) and Objective-C++
 * (`.mm`) powered by Clang (`clang`/`clang++`, `clangd`, `clang-format`) with
 * ARC and nullability awareness.
 */
object ObjcLanguageAdapter {
    const val LANGUAGE_ID: String = "objective-c"
    const val BACKEND_ID: String = "clang-objc-clangd"

    fun descriptor(
        hasClangFormat: Boolean = true,
        hasClangd: Boolean = true,
    ): LanguageAdapterDescriptor {
        val runtime = LanguageAdapterRuntime(
            executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
            supportsTimeout = true,
            supportsCancellation = false,
            usesWorkspaceOverlay = false,
            recordsProcessProvenance = true,
            limits = LanguageAdapterResourceLimits(
                requestTimeoutMillis = CppToolchain.DEFAULT_TIMEOUT_MS,
                maxInputBytes = CppToolchain.MAX_SOURCE_BYTES.toLong(),
                maxOutputBytes = CppToolchain.MAX_OUTPUT_BYTES.toLong(),
                maxProcesses = 1,
            ),
        )
        return LanguageAdapterDescriptor(
            languageId = LANGUAGE_ID,
            extensions = CLanguageStandards.OBJC_FAMILY_EXTENSIONS,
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
                    operation = "formatFile",
                    stability = if (hasClangFormat) CapabilityStability.EXPERIMENTAL else CapabilityStability.REFUSED,
                    evidence = if (hasClangFormat) SemanticEvidenceKind.NATIVE_AST else SemanticEvidenceKind.NONE,
                    mutationAuthority = if (hasClangFormat) MutationAuthority.PROPOSAL_ONLY else MutationAuthority.NONE,
                ),
                LanguageCapability(
                    operation = "renameSymbol",
                    stability = if (hasClangd) CapabilityStability.EXPERIMENTAL else CapabilityStability.REFUSED,
                    evidence = if (hasClangd) SemanticEvidenceKind.LANGUAGE_SERVER else SemanticEvidenceKind.NONE,
                    mutationAuthority = if (hasClangd) MutationAuthority.PROPOSAL_ONLY else MutationAuthority.NONE,
                ),
            ),
        )
    }
}

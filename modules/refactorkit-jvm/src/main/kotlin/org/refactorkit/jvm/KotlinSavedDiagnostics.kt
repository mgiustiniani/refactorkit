package org.refactorkit.jvm

import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SnapshotReadCapability
import org.refactorkit.kotlin.KotlinAdapterRegistration
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinLanguageAdapter

/** Binds the configured session's saved compiler diagnostics while retaining its attestation. */
object KotlinSavedDiagnostics {
    internal val capability = KotlinAdapterRegistration.descriptor().capabilities.single { it.operation == "diagnostics" }

    private val savedRead = SnapshotReadCapability(
        capability.operation, capability.evidence, KotlinLanguageAdapter::class.java, KotlinLanguageAdapter::compilerDiagnostics,
    )

    fun admit(registry: LanguageAdapterRegistry): ((ProjectSnapshot) -> KotlinCompilerDiagnosticsResult)? =
        registry.scopedSnapshotRead(KotlinAdapterRegistration.LANGUAGE_ID, savedRead)
}

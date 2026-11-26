package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.TransactionJournalRecord
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector

/** Reports an empty verifier result only for the exact saved image checked before Apply. */
object KotlinVerifiedRollbackDiagnostics {
    const val CAPABILITY = "kotlinSavedTestPrivateRenameRollbackDiagnostics"
    private const val CLEAN_PREIMAGE = "kotlinCleanRollbackSnapshot"

    fun cleanPreimageAttributes(snapshot: ProjectSnapshot, verifiedClean: Boolean = true): Map<String, String> = mapOf(
        "retainInTransactionJournal" to "true",
        CLEAN_PREIMAGE to if (verifiedClean) savedHash(snapshot) else "",
    )

    fun restoredDiagnostics(record: TransactionJournalRecord, snapshot: ProjectSnapshot): List<Diagnostic>? {
        val verified = record.authorityAttributes[CLEAN_PREIMAGE] ?: return null
        if (verified == savedHash(snapshot)) return emptyList()
        return listOf(Diagnostic(
            "Rollback restored the transaction's files, but clean Kotlin diagnostics are not attested for the restored workspace",
            Diagnostic.Severity.WARNING,
            code = "kotlin.rollbackDiagnosticsAuthorityUnavailable",
        ))
    }

    private fun savedHash(snapshot: ProjectSnapshot): String = snapshot.copy(
        buildModels = snapshot.buildModels.filterNot { it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID },
    ).hash
}

package org.refactorkit.jvm

import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinOrganizeImportsPlanner
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

/** Binds the Kotlin planner and its Apply gate to the same evaluated JVM context. */
object KotlinSavedOrganizeImports {
    const val PREVIEW_CAPABILITY = "kotlinSavedOrganizeImports"
    const val REBIND_CAPABILITY = "kotlinSavedOrganizeImportsLeaseRebind"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedOrganizeImportsToolchain"
    const val APPLY_CAPABILITY = "kotlinSavedOrganizeImportsVerifiedApply"
    const val LEASE_KIND = "kotlin-saved-organize-imports-v1"

    fun preview(
        context: JavaBoundContext,
        path: Path,
        kotlin: KotlinLanguageAdapter,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val snapshot = context.snapshot
        val (plan, gate) = KotlinOrganizeImportsPlanner(kotlin).previewWithGate(snapshot, path, cancellation) { candidate, token ->
            context.authority.requireCurrent()
            val result = MixedKotlinReadService.analyzeDraft(context, candidate, path, toolchain, token, captureExternalJavaFields = true)
            context.authority.requireCurrent()
            (result as? MixedKotlinReadResult.Available)?.compiler
        }
        if (gate == null) return plan to null
        val workspaceEditHash = WorkspaceEditIdentity.sha256(plan.workspaceEdit)
        val identity = listOf(context.view.contextHash, snapshot.hash, workspaceEditHash, toolchain.provenance.projectionHash)
        val evidenceHash = MessageDigest.getInstance("SHA-256")
            .digest(identity.joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val lease = OperationAuthorityLease(
            kind = LEASE_KIND,
            operation = plan.operation,
            snapshotHash = snapshot.hash,
            evidenceHash = evidenceHash,
            workspaceEditSha256 = workspaceEditHash,
            requiredClasspathEvidence = snapshot.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
            ),
        )
        return plan.copy(authorityLease = lease) to gate
    }
}

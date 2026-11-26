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
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestOrganizeImports"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestOrganizeImportsVerifiedApply"
    const val TEST_ROLLBACK_CAPABILITY = "kotlinSavedTestOrganizeImportsRollbackDiagnostics"
    const val TEST_EVIDENCE_ATTRIBUTE = "kotlinOrganizeImportsTestSourceEvidence"
    const val LEASE_KIND = "kotlin-saved-organize-imports-v1"

    fun preview(
        context: JavaBoundContext,
        path: Path,
        kotlin: KotlinLanguageAdapter,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val snapshot = context.snapshot
        val testScope = MixedKotlinReadService.isOwnedTestSource(snapshot, path)
        val testDocument = setOf(path).takeIf { testScope }
        var baselineClasspath: Pair<MixedKotlinJavaEvidence, String>? = null
        var cleanBaseline = false
        val (plan, gate) = KotlinOrganizeImportsPlanner(kotlin).previewWithGate(snapshot, path, cancellation) { candidate, token ->
            context.authority.requireCurrent()
            val result = MixedKotlinReadService.analyzeDraft(context, candidate, path, toolchain, token,
                captureExternalJavaFields = true, testEditorDocuments = testDocument)
            context.authority.requireCurrent()
            val available = result as? MixedKotlinReadResult.Available ?: return@previewWithGate null
            val compiler = available.compiler
            if (testScope) {
                val classpath = compiler.attestation.ephemeralClasspathHash
                if (available.testMainClasses == null || classpath.isBlank()) return@previewWithGate null
                val evidence = available.javaEvidence to classpath
                val baseline = baselineClasspath
                if (baseline == null && candidate === snapshot) {
                    baselineClasspath = evidence
                    cleanBaseline = compiler.diagnostics.isEmpty()
                } else if (evidence != baseline ||
                    candidate.hash == snapshot.hash && cleanBaseline && compiler.diagnostics.isNotEmpty()
                ) return@previewWithGate null
            }
            compiler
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
            ) + (baselineClasspath?.let {
                mapOf(TEST_EVIDENCE_ATTRIBUTE to it.first.protocolId) +
                    KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(snapshot, cleanBaseline)
            } ?: emptyMap()),
        )
        return plan.copy(authorityLease = lease) to gate
    }
}

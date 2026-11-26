package org.refactorkit.jvm

import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceRange
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinExtractMethodPlanner
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Adds a locked, saved-source authority to the compiler-checked extraction proposal. */
object KotlinSavedExtractMethod {
    const val PREVIEW_CAPABILITY = "kotlinSavedExtractMethodIntExpression"
    const val REBIND_CAPABILITY = "kotlinSavedExtractMethodIntExpressionLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedExtractMethodIntExpressionVerifiedApply"
    const val LEASE_KIND = "kotlin-saved-extract-method-int-expression-v1"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedExtractMethodIntExpressionToolchain"

    fun preview(
        context: JavaBoundContext,
        path: Path,
        range: SourceRange,
        methodName: String,
        kotlin: KotlinLanguageAdapter,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val snapshot = context.snapshot
        if (!path.toString().endsWith(".kt") || MixedKotlinReadService.isOwnedTestSource(snapshot, path)) {
            return refused(snapshot.hash, "kotlin.extractSelectionUnsupported", "Extract Method requires a saved Kotlin MAIN function body")
        }
        val authority = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation, captureInitializerExpressions = false)
        val evidence = mutableMapOf<String, KotlinSavedLocalInitializerAuthority.Compilation>()
        val plan = KotlinExtractMethodPlanner(kotlin).previewExact(snapshot, path, range, methodName) { candidate ->
            authority.previewEvidence(candidate)?.also { evidence[candidate.hash] = it }?.value
        }
        if (plan.status != PatchStatus.PREVIEW) return plan to null
        val staged = WorkspaceEditSimulator.apply(snapshot, plan.workspaceEdit)
        val before = evidence.getValue(snapshot.hash)
        val after = evidence.getValue(staged.hash)
        if (!before.sameClasspath(after)) {
            return refused(snapshot.hash, "kotlin.extractStagedEvidenceUnavailable", "The mixed JVM classpath changed during preview")
        }
        val original = checkNotNull(before.value)
        val transformed = checkNotNull(after.value)
        val (lease, gate) = authority.authorize(plan.operation, LEASE_KIND, TOOLCHAIN_ATTRIBUTE, staged, plan.workspaceEdit, before,
            verifiesBefore = { sameCompilerEvidence(it, original) },
            verifiesAfter = { sameCompilerEvidence(it, transformed) },
            additionalAttributes = KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(snapshot, original.diagnostics.isEmpty()),
        )
        return plan.copy(authorityLease = lease) to gate
    }

    private fun sameCompilerEvidence(
        observed: KotlinCompilerDiagnosticsResult.Available,
        reviewed: KotlinCompilerDiagnosticsResult.Available,
    ): Boolean = observed.declarations == reviewed.declarations && observed.usages == reviewed.usages &&
        observed.externalTypeUsages == reviewed.externalTypeUsages &&
        observed.externalCallableUsages == reviewed.externalCallableUsages &&
        observed.externalFieldUsages == reviewed.externalFieldUsages && observed.diagnostics == reviewed.diagnostics

    private fun refused(snapshotHash: String, code: String, message: String) = PatchPlan(
        operation = KotlinExtractMethodPlanner.OPERATION, status = PatchStatus.REFUSED, snapshotHash = snapshotHash,
        confidence = 0.0, summary = message, affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit(), refusalCode = code,
    ) to null
}

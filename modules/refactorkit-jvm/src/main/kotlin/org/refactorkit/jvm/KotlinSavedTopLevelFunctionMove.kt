package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerSymbolsResult
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

/** Gives the K5 function-move planner a saved cursor and a retained managed-Apply gate. */
object KotlinSavedTopLevelFunctionMove {
    const val PREVIEW_CAPABILITY = "kotlinSavedTopLevelFunctionMove"
    const val REBIND_CAPABILITY = "kotlinSavedTopLevelFunctionMoveLeaseRebind"
    const val LOCAL_JAVA_CAPABILITY = "kotlinSavedTopLevelFunctionMoveLocalJavaSource"
    const val APPLY_CAPABILITY = "kotlinSavedTopLevelFunctionMoveVerifiedApply"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedTopLevelFunctionMoveToolchain"
    const val LEASE_KIND = "kotlin-saved-top-level-function-move-v1"

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        targetPackage: String,
        acceptExternalConsumerRisk: Boolean,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val saved = context.snapshot
        fun refuse(code: String, message: String) = PatchPlan(
            operation = "moveDeclaration", status = PatchStatus.REFUSED, snapshotHash = saved.hash,
            confidence = 0.0, summary = message, affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit(emptyList()),
            refusalCode = code,
        ) to null
        if (cancellation.isCancellationRequested()) return refuse("intelligence.cancelled", "Kotlin move preview was cancelled")
        if (!acceptExternalConsumerRisk) return refuse("kotlin.moveExternalConsumerApprovalRequired",
            "Public Kotlin/JVM move requires explicit acceptance of unknown external-consumer risk")
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome } ||
            !path.toString().endsWith(".kt") || saved.files.none { it.path.normalize() == path && it.languageId == "kotlin" }
        ) return refuse("kotlin.moveSavedSourceRequired", "Kotlin move requires a saved Kotlin source and the bound project SDK")
        val compilerSnapshot = KotlinSavedJvmCompiler.withoutOwnOutputs(saved)
        val evaluation = KotlinSavedJvmCompiler.evaluate(context, compilerSnapshot, path, toolchain, cancellation) { adapter ->
            val symbols = when (val result = adapter.compilerSymbols(compilerSnapshot)) {
                is KotlinCompilerSymbolsResult.Available -> result
                is KotlinCompilerSymbolsResult.Refused ->
                    return@evaluate refuse(result.reason.code ?: "kotlin.moveEvidenceUnavailable", result.reason.message).first to null
                is KotlinCompilerSymbolsResult.Error ->
                    return@evaluate refuse(result.failure.code ?: "kotlin.moveEvidenceUnavailable", result.failure.message).first to null
            }
            val target = symbols.index.symbols.singleOrNull {
                it.kind == Symbol.Kind.FUNCTION && it.location.path.normalize() == path.normalize() &&
                    cursor >= it.location.range.start && cursor < it.location.range.end &&
                    symbols.declarations[it.id]?.isTopLevelFunction == true
            } ?: return@evaluate refuse("kotlin.moveFunctionSelectionUnavailable",
                "The saved cursor must select a unique top-level function declaration").first to null
            KotlinJvmMoveDeclarationPlanner(adapter).preview(
                compilerSnapshot, target.id, targetPackage, acceptExternalConsumerRisk,
            ) to target.id
        }
        val (plan, selection) = evaluation.value
        if (plan.status == PatchStatus.REFUSED) return plan to null
        if (cancellation.isCancellationRequested()) return refuse("intelligence.cancelled", "Kotlin move preview was cancelled")
        val targetId: SymbolId = checkNotNull(selection)
        val staged = WorkspaceEditSimulator.apply(saved, plan.workspaceEdit)
        val editHash = WorkspaceEditIdentity.sha256(plan.workspaceEdit)
        val authorityParts = listOf(context.view.contextHash, saved.hash, compilerSnapshot.hash, staged.hash, editHash, targetId.value,
            evaluation.javaOutputHash.orEmpty(), toolchain.provenance.projectionHash, path.toString(), cursor.toString())
        val evidenceHash = MessageDigest.getInstance("SHA-256").digest(authorityParts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val lease = OperationAuthorityLease(
            kind = LEASE_KIND, operation = plan.operation, snapshotHash = saved.hash,
            evidenceHash = evidenceHash, workspaceEditSha256 = editHash,
            requiredClasspathEvidence = saved.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
            ),
        )
        val gate = DiagnosticsGate.authoritative(LEASE_KIND, AuthoritativeDiagnosticsProvider { candidate ->
            context.authority.requireCurrent()
            check(candidate.hash == saved.hash || candidate.hash == staged.hash) {
                "kotlin.moveEvidenceChanged: the workspace differs from the verified move images"
            }
            val projected = KotlinSavedJvmCompiler.withoutOwnOutputs(candidate)
            val verified = KotlinSavedJvmCompiler.evaluate(context, projected, path, toolchain, SemanticCancellationToken.NONE) { adapter ->
                val planner = KotlinJvmMoveDeclarationPlanner(adapter)
                if (candidate.hash == staged.hash) {
                    planner.diagnostics(projected)
                } else {
                    val fresh = planner.preview(projected, targetId, targetPackage, acceptExternalConsumerRisk)
                    check(fresh.status == PatchStatus.PREVIEW && WorkspaceEditIdentity.sha256(fresh.workspaceEdit) == editHash) {
                        "kotlin.moveEvidenceChanged: the approved relocation no longer matches the compiler plan"
                    }
                    fresh.diagnosticsBefore
                }
            }
            check(verified.javaOutputHash == evaluation.javaOutputHash) {
                "kotlin.moveEvidenceChanged: the classes compiled from saved Java sources changed"
            }
            val diagnostics = verified.value
            check(diagnostics.none { it.severity == Diagnostic.Severity.ERROR }) {
                "kotlin.moveEvidenceChanged: the candidate no longer has clean mixed JVM diagnostics"
            }
            context.authority.requireCurrent()
            AuthoritativeDiagnosticsEvaluation(candidate, diagnostics)
        })
        return plan.copy(snapshotHash = saved.hash, authorityLease = lease) to gate
    }
}

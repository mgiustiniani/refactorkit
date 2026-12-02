package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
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
    const val TYPE_PREVIEW_CAPABILITY = "kotlinSavedTopLevelTypeMove"
    const val TYPE_APPLY_CAPABILITY = "kotlinSavedTopLevelTypeMoveVerifiedApply"
    const val TARGET_KIND_ATTRIBUTE = "kotlinMoveTargetKind"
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
        fun graphImage(candidate: ProjectSnapshot, token: SemanticCancellationToken) =
            KotlinDownstreamPublicTypeRename.analyzeMoveGraph(context, candidate, path, toolchain, token)
        fun graphFingerprint(image: KotlinDownstreamPublicTypeRename.MoveGraphImage) = image.outputHashes.joinToString(":")
        fun select(symbols: KotlinCompilerSymbolsResult.Available) = symbols.index.symbols.singleOrNull {
            val evidence = symbols.declarations[it.id]
            it.location.path.normalize() == path.normalize() &&
                cursor >= it.location.range.start && cursor < it.location.range.end &&
                evidence != null && (evidence.isTopLevelFunction ||
                    KotlinJvmMoveDeclarationPlanner.isPublicTopLevelType(it, evidence))
        }
        fun noSelection() = refuse("kotlin.moveFunctionSelectionUnavailable",
            "The saved cursor must select a unique top-level function or public type declaration").first to null
        fun preview(planner: KotlinJvmMoveDeclarationPlanner, snapshot: ProjectSnapshot, target: Symbol): PatchPlan {
            val function = target.kind == Symbol.Kind.FUNCTION
            return planner.preview(
                snapshot, target.id, targetPackage, acceptExternalConsumerRisk,
                managedFunctionMove = function, managedTypeMove = !function,
            )
        }

        val originalGraph = if (KotlinDownstreamPublicTypeRename.hasMoveGraph(context, saved, path)) {
            graphImage(saved, cancellation) ?: return refuse("kotlin.moveDownstreamEvidenceUnavailable",
                "Kotlin move requires clean compiler evidence for the evaluated production and test compile scopes")
        } else null
        val graphTarget = originalGraph?.let { image ->
            val owner = image.catalogues.first()
            select(KotlinCompilerSymbolsResult.Available(
                checkNotNull(owner.symbols), owner.attestation, declarations = owner.declarations,
            )) ?: return noSelection()
        }
        val downstream = graphTarget != null && graphTarget.kind != Symbol.Kind.FUNCTION
        val compilerSnapshot = if (downstream) saved else KotlinSavedJvmCompiler.withoutOwnOutputs(saved, path)
        var stagedGraphHash: String? = null
        val evaluation = if (downstream) {
            val original = checkNotNull(originalGraph)
            val target = checkNotNull(graphTarget)
            val planner = KotlinJvmMoveDeclarationPlanner(original.classpath) { candidate ->
                if (candidate.hash == saved.hash) original
                else graphImage(candidate, cancellation)?.also { stagedGraphHash = graphFingerprint(it) }
            }
            KotlinSavedJvmCompiler.Evaluation(preview(planner, saved, target) to target, graphFingerprint(original))
        } else KotlinSavedJvmCompiler.evaluate(
            context, compilerSnapshot, path, toolchain, cancellation, captureBinaryCallableReferences = true,
        ) { adapter ->
            val symbols = when (val result = adapter.compilerSymbols(compilerSnapshot)) {
                is KotlinCompilerSymbolsResult.Available -> result
                is KotlinCompilerSymbolsResult.Refused ->
                    return@evaluate refuse(result.reason.code ?: "kotlin.moveEvidenceUnavailable", result.reason.message).first to null
                is KotlinCompilerSymbolsResult.Error ->
                    return@evaluate refuse(result.failure.code ?: "kotlin.moveEvidenceUnavailable", result.failure.message).first to null
            }
            val target = select(symbols) ?: return@evaluate noSelection()
            preview(KotlinJvmMoveDeclarationPlanner(adapter), compilerSnapshot, target) to target
        }
        val (plan, selection) = evaluation.value
        if (plan.status == PatchStatus.REFUSED) return plan to null
        if (cancellation.isCancellationRequested()) return refuse("intelligence.cancelled", "Kotlin move preview was cancelled")
        val target = checkNotNull(selection)
        val targetId: SymbolId = target.id
        val function = target.kind == Symbol.Kind.FUNCTION
        val staged = WorkspaceEditSimulator.apply(saved, plan.workspaceEdit)
        val javaChanges = plan.affectedFiles.filter { file -> saved.files.any { it.path == file && it.languageId == "java" } }
        val stagedJavaHash = if (downstream) checkNotNull(stagedGraphHash)
        else if (javaChanges.isNotEmpty()) {
            val localJava = KotlinSavedJvmCompiler.localJavaSnapshot(context, compilerSnapshot, path).files.map { it.path }.toSet()
            if (!localJava.containsAll(javaChanges)) return refuse("kotlin.moveFunctionJavaConsumerUnsupported",
                "Java consumers must belong to the same module's production source set")
            val projected = KotlinSavedJvmCompiler.withoutOwnOutputs(staged, path)
            val verified = KotlinSavedJvmCompiler.evaluate(context, projected, path, toolchain, cancellation) { adapter ->
                KotlinJvmMoveDeclarationPlanner(adapter).diagnostics(projected)
            }
            if (verified.javaOutputHash == null || verified.value.any { it.severity == Diagnostic.Severity.ERROR }) {
                return refuse("kotlin.moveJavaEvidenceUnavailable", "The staged Java consumers could not be verified")
            }
            verified.javaOutputHash
        } else evaluation.javaOutputHash
        val editHash = WorkspaceEditIdentity.sha256(plan.workspaceEdit)
        val authorityParts = listOf(context.view.contextHash, saved.hash, compilerSnapshot.hash, staged.hash, editHash, targetId.value,
            evaluation.javaOutputHash.orEmpty(), stagedJavaHash.orEmpty(), toolchain.provenance.projectionHash, path.toString(), cursor.toString())
        val evidenceHash = MessageDigest.getInstance("SHA-256").digest(authorityParts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val cleanRollback = plan.diagnosticsBefore.isEmpty()
        val lease = OperationAuthorityLease(
            kind = LEASE_KIND, operation = plan.operation, snapshotHash = saved.hash,
            evidenceHash = evidenceHash, workspaceEditSha256 = editHash,
            requiredClasspathEvidence = saved.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
                TARGET_KIND_ATTRIBUTE to if (function) "function" else "type",
            ) + KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, cleanRollback),
        )
        val gate = DiagnosticsGate.authoritative(LEASE_KIND, AuthoritativeDiagnosticsProvider { candidate ->
            context.authority.requireCurrent()
            check(candidate.hash == saved.hash || candidate.hash == staged.hash) {
                "kotlin.moveEvidenceChanged: the workspace differs from the verified move images"
            }
            fun checkImage(planner: KotlinJvmMoveDeclarationPlanner, projected: ProjectSnapshot): List<Diagnostic> {
                if (candidate.hash == staged.hash) return planner.diagnostics(projected)
                val fresh = planner.preview(
                    projected, targetId, targetPackage, acceptExternalConsumerRisk,
                    managedFunctionMove = function, managedTypeMove = !function,
                )
                check(fresh.status == PatchStatus.PREVIEW) {
                    "kotlin.moveEvidenceChanged: the current compiler refused the approved relocation (${fresh.refusalCode})"
                }
                check(WorkspaceEditIdentity.sha256(fresh.workspaceEdit) == editHash) {
                    "kotlin.moveEvidenceChanged: the approved relocation no longer matches the compiler plan"
                }
                return fresh.diagnosticsBefore
            }
            val verified = if (downstream) {
                val image = checkNotNull(graphImage(candidate, SemanticCancellationToken.NONE)) {
                    "kotlin.moveEvidenceChanged: production dependency evidence is unavailable"
                }
                val planner = KotlinJvmMoveDeclarationPlanner(image.classpath) { inspected ->
                    if (inspected.hash == candidate.hash) image else graphImage(inspected, SemanticCancellationToken.NONE)
                }
                KotlinSavedJvmCompiler.Evaluation(checkImage(planner, candidate), graphFingerprint(image))
            } else {
                val projected = KotlinSavedJvmCompiler.withoutOwnOutputs(candidate, path)
                KotlinSavedJvmCompiler.evaluate(
                    context, projected, path, toolchain, SemanticCancellationToken.NONE, captureBinaryCallableReferences = true,
                ) { adapter -> checkImage(KotlinJvmMoveDeclarationPlanner(adapter), projected) }
            }
            val expectedJavaHash = if (candidate.hash == staged.hash) stagedJavaHash else evaluation.javaOutputHash
            check(verified.javaOutputHash == expectedJavaHash) {
                "kotlin.moveEvidenceChanged: the classes compiled from saved Java sources changed"
            }
            val diagnostics = verified.value
            check(diagnostics.none { it.severity == Diagnostic.Severity.ERROR }) {
                "kotlin.moveEvidenceChanged: the candidate no longer has clean mixed JVM diagnostics"
            }
            if (candidate.hash == saved.hash && cleanRollback) {
                check(diagnostics.isEmpty()) {
                    "kotlin.moveEvidenceChanged: the original diagnostic result changed"
                }
            }
            context.authority.requireCurrent()
            AuthoritativeDiagnosticsEvaluation(candidate, diagnostics)
        })
        return plan.copy(snapshotHash = saved.hash, authorityLease = lease) to gate
    }
}

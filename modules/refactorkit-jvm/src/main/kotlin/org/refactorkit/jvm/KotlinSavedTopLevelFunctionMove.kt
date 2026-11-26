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
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerSymbolsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

/** Gives the K5 function-move planner a saved cursor and a retained managed-Apply gate. */
object KotlinSavedTopLevelFunctionMove {
    const val PREVIEW_CAPABILITY = "kotlinSavedTopLevelFunctionMove"
    const val REBIND_CAPABILITY = "kotlinSavedTopLevelFunctionMoveLeaseRebind"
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
        val compilerSnapshot = withoutOwnOutputs(saved)
        val adapter = KotlinLanguageAdapter(KotlinCompilerDiagnostics(toolchain))
        val symbols = when (val result = adapter.compilerSymbols(compilerSnapshot)) {
            is KotlinCompilerSymbolsResult.Available -> result
            is KotlinCompilerSymbolsResult.Refused -> return refuse(result.reason.code ?: "kotlin.moveEvidenceUnavailable", result.reason.message)
            is KotlinCompilerSymbolsResult.Error -> return refuse(result.failure.code ?: "kotlin.moveEvidenceUnavailable", result.failure.message)
        }
        val target = symbols.index.symbols.singleOrNull {
            it.kind == Symbol.Kind.FUNCTION && it.location.path.normalize() == path.normalize() &&
                cursor >= it.location.range.start && cursor < it.location.range.end &&
                symbols.declarations[it.id]?.isTopLevelFunction == true
        } ?: return refuse("kotlin.moveFunctionSelectionUnavailable", "The saved cursor must select a unique top-level function declaration")
        val planner = KotlinJvmMoveDeclarationPlanner(adapter)
        val plan = planner.preview(compilerSnapshot, target.id, targetPackage, acceptExternalConsumerRisk)
        if (plan.status == PatchStatus.REFUSED) return plan to null
        if (cancellation.isCancellationRequested()) return refuse("intelligence.cancelled", "Kotlin move preview was cancelled")
        val staged = WorkspaceEditSimulator.apply(saved, plan.workspaceEdit)
        val editHash = WorkspaceEditIdentity.sha256(plan.workspaceEdit)
        val authorityParts = listOf(context.view.contextHash, saved.hash, compilerSnapshot.hash, staged.hash, editHash, target.id.value,
            toolchain.provenance.projectionHash, path.toString(), cursor.toString())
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
            val diagnostics = when (candidate.hash) {
                saved.hash -> {
                    val verified = planner.preview(withoutOwnOutputs(candidate), target.id, targetPackage, acceptExternalConsumerRisk)
                    check(verified.status == PatchStatus.PREVIEW && WorkspaceEditIdentity.sha256(verified.workspaceEdit) == editHash) {
                        "kotlin.moveEvidenceChanged: the approved relocation no longer matches the compiler plan"
                    }
                    verified.diagnosticsBefore
                }
                staged.hash -> planner.diagnostics(withoutOwnOutputs(candidate))
                else -> error("kotlin.moveEvidenceChanged: the workspace differs from the verified move images")
            }
            check(diagnostics.none { it.severity == Diagnostic.Severity.ERROR }) {
                "kotlin.moveEvidenceChanged: the candidate no longer has clean mixed JVM diagnostics"
            }
            context.authority.requireCurrent()
            AuthoritativeDiagnosticsEvaluation(candidate, diagnostics)
        })
        return plan.copy(snapshotHash = saved.hash, authorityLease = lease) to gate
    }

    private fun withoutOwnOutputs(snapshot: ProjectSnapshot): ProjectSnapshot {
        val kotlinProvider = KotlinJvmBuildModelProjector.PROVIDER_ID
        val kotlinModel = snapshot.buildModels.singleOrNull { it.providerId == kotlinProvider } ?: return snapshot
        val root = snapshot.workspace.root
        val ownOutputs = kotlinModel.modules.flatMap { it.sourceSets }.flatMap { it.outputDirectories }
            .map { root.resolve(it).normalize() }.toSet()
        fun externalInputs(paths: List<Path>) = paths.filterNot { root.resolve(it).normalize() in ownOutputs }
        // K2 rebuilds the owned declarations from source. In Maven, the same directory
        // also contains the Java-side view of Kotlin classes. JDT must see the fresh K2 output.
        return snapshot.copy(buildModels = snapshot.buildModels.map { model ->
            if (model.providerId !in setOf(kotlinProvider, "maven-effective-v1")) model else model.copy(
                modules = model.modules.map { module ->
                    module.copy(sourceSets = module.sourceSets.map { sourceSet ->
                        sourceSet.copy(
                            classpathEntries = externalInputs(sourceSet.classpathEntries),
                            runtimeClasspathEntries = externalInputs(sourceSet.runtimeClasspathEntries),
                        )
                    })
                },
            )
        })
    }
}

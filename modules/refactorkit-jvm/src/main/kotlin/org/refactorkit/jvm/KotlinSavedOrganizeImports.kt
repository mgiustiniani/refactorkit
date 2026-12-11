package org.refactorkit.jvm

import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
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
    const val DRAFT_CAPABILITY = "kotlinDraftOrganizeImports"
    const val LEASE_KIND = "kotlin-saved-organize-imports-v1"

    fun preview(
        context: JavaBoundContext,
        path: Path,
        kotlin: KotlinLanguageAdapter,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val snapshot = context.snapshot
        val (plan, gate, baselineClasspath, cleanBaseline) =
            plan(context, snapshot, path, setOf(path), kotlin, toolchain, cancellation)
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
                mapOf(TEST_EVIDENCE_ATTRIBUTE to it.protocolId) +
                    KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(snapshot, cleanBaseline)
            } ?: emptyMap()),
        )
        return plan.copy(authorityLease = lease) to gate
    }
    fun draft(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        kotlin: KotlinLanguageAdapter,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult {
        val documents = overlay.documents.mapTo(linkedSetOf()) { it.path }
        if (path !in documents) return KotlinDraftAssistResult.Refused(
            "kotlin.draftAuthorityStale", "The selected source is missing from the Kotlin editor capture",
        )
        val javaDocuments = context.snapshot.files.filter { it.languageId == "java" && it.path in documents }
            .mapTo(mutableSetOf()) { it.path }
        MixedKotlinReadService.draftScopeRefusal(context.snapshot, path, documents - javaDocuments)?.let {
            return KotlinDraftAssistResult.Refused(it.code, it.message)
        }
        val snapshot = overlay.providerSnapshot
        val (plan, _, testEvidence) =
            plan(context, snapshot, path, documents, kotlin, toolchain, cancellation, javaDocuments, draft = true)
        context.authority.requireCurrent()
        val edit = if (plan.refusalCode == "kotlin.organizeImportsNoChange") null else {
            if (plan.status != PatchStatus.PREVIEW) return KotlinDraftAssistResult.Refused(
                plan.refusalCode ?: "kotlin.organizeImportsEvidenceUnavailable", plan.summary,
            )
            val change = plan.workspaceEdit.edits.singleOrNull() as? FileEdit.Modify
            change?.takeIf { it.path == path }?.textEdits?.singleOrNull() ?: return KotlinDraftAssistResult.Refused(
                "kotlin.organizeImportsEvidenceUnavailable", "The plan did not contain one import edit for the selected buffer",
            )
        }
        val provenance = listOf(context.view.contextHash, overlay.overlayHash, toolchain.provenance.projectionHash,
            WorkspaceEditIdentity.sha256(plan.workspaceEdit))
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(provenance.joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return KotlinDraftAssistResult.Ready(KotlinDraftAssistPayload.OrganizeImports(path, edit), digest, testEvidence)
    }

    private data class ImportPlan(
        val plan: PatchPlan,
        val gate: DiagnosticsGate?,
        val testEvidence: MixedKotlinJavaEvidence?,
        val cleanBaseline: Boolean,
    )

    private fun plan(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        documents: Set<Path>,
        kotlin: KotlinLanguageAdapter,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        javaDocuments: Set<Path> = emptySet(),
        draft: Boolean = false,
    ): ImportPlan {
        val testScope = MixedKotlinReadService.isOwnedTestSource(snapshot, path)
        var baselineClasspath: Triple<MixedKotlinJavaEvidence, String, String?>? = null
        var cleanBaseline = false
        fun compilerProof(
            candidate: ProjectSnapshot,
            token: SemanticCancellationToken,
            analyzeDraftCandidate: ((ProjectSnapshot, SemanticCancellationToken) -> MixedKotlinReadResult)? = null,
        ): KotlinCompilerDiagnosticsResult? {
            context.authority.requireCurrent()
            val result = if (analyzeDraftCandidate != null) {
                analyzeDraftCandidate(candidate, token)
            } else if (javaDocuments.isEmpty() && !testScope) {
                MixedKotlinReadService.analyzeDraft(context, candidate, path, toolchain, token,
                    captureExternalJavaFields = true)
            } else {
                MixedKotlinReadService.analyzeDocumentEdit(
                    context, candidate, path, toolchain, token, documents, javaDocuments,
                    captureExternalJavaFields = true,
                    captureDraftDiagnosticRanges = !testScope && candidate !== snapshot,
                )
            }
            context.authority.requireCurrent()
            val available = result as? MixedKotlinReadResult.Available ?: return null
            val compiler = available.compiler
            if (testScope) {
                val classpath = compiler.attestation.ephemeralClasspathHash
                if (available.testMainClasses == null || classpath.isBlank()) return null
                val evidence = Triple(available.javaEvidence, classpath, available.javaOutputHash)
                val baseline = baselineClasspath
                if (baseline == null && candidate === snapshot) {
                    baselineClasspath = evidence
                    cleanBaseline = compiler.diagnostics.isEmpty()
                } else if (evidence != baseline ||
                    candidate.hash == snapshot.hash && cleanBaseline && compiler.diagnostics.isNotEmpty()
                ) return null
            }
            return compiler
        }
        val planner = KotlinOrganizeImportsPlanner(kotlin)
        val (plan, gate) = if (draft) {
            planner.previewDraft(snapshot, path) { prove ->
                if (testScope) {
                    MixedKotlinReadService.withTestDocumentEditAnalyzer(
                        context, path, toolchain, cancellation, documents, javaDocuments,
                    ) { analyze -> prove { candidate -> compilerProof(candidate, cancellation, analyze) } }
                } else {
                    prove { candidate -> compilerProof(candidate, cancellation) }
                }
            } to null
        } else {
            planner.previewWithGate(snapshot, path, cancellation) { candidate, token -> compilerProof(candidate, token) }
        }
        return ImportPlan(plan, gate, baselineClasspath?.first, cleanBaseline)
    }
}

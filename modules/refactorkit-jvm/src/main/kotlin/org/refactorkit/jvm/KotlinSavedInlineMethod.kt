package org.refactorkit.jvm

import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinInlineMethodPlanner
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

object KotlinSavedInlineMethod {
    const val PREVIEW_CAPABILITY = "kotlinSavedInlineMethodIntExpression"
    const val REBIND_CAPABILITY = "kotlinSavedInlineMethodIntExpressionLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedInlineMethodIntExpressionVerifiedApply"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestInlineMethodIntExpression"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestInlineMethodIntExpressionVerifiedApply"
    const val LEASE_KIND = "kotlin-saved-inline-method-int-expression-v1"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedInlineMethodIntExpressionToolchain"

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        kotlin: KotlinLanguageAdapter,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> = KotlinSavedMethodAuthority.preview(
        context, path, toolchain, cancellation, KotlinInlineMethodPlanner.OPERATION, LEASE_KIND,
        TOOLCHAIN_ATTRIBUTE, "kotlin.inlineTargetMissing", "kotlin.inlineStagedEvidenceUnavailable",
    ) { analyze ->
        val selection = SourceLocation(path, SourceRange(cursor, cursor))
        KotlinInlineMethodPlanner(kotlin).previewAt(context.snapshot, selection, analyze)
    }
}

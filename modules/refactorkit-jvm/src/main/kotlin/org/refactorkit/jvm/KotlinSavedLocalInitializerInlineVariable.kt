package org.refactorkit.jvm

import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Inlines proven pure Int arithmetic at all verified reads of a saved local val. */
object KotlinSavedLocalInitializerInlineVariable {
    const val PREVIEW_CAPABILITY = "kotlinSavedInlineVariableLocalInitializer"
    const val REBIND_CAPABILITY = "kotlinSavedInlineVariableLocalInitializerLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedInlineVariableLocalInitializerVerifiedApply"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedInlineVariableLocalInitializerToolchain"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestInlineVariableLocalInitializer"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestInlineVariableLocalInitializerVerifiedApply"
    const val TEST_ROLLBACK_CAPABILITY = "kotlinSavedTestInlineVariableLocalInitializerRollbackDiagnostics"
    const val LEASE_KIND = "kotlin-saved-inline-variable-local-initializer-v1"
    const val STALE_CODE = "kotlin.inlineVariableAuthorityStale"

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val saved = context.snapshot
        fun refuse(code: String, message: String) = PatchPlan(
            operation = "inlineVariable", status = PatchStatus.REFUSED, snapshotHash = saved.hash,
            confidence = 0.0, summary = message, affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit(),
            refusalCode = "kotlin.inlineVariable$code",
        ) to null
        fun unproven() = refuse("EvaluationOrderUnproven", "The compiler could not prove inlining preserves evaluation and binding")
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return unproven()
        val source = saved.files.singleOrNull { it.path == path && it.languageId == "kotlin" && path.toString().endsWith(".kt") }
            ?: return refuse("SavedSourceRequired", "Inline Variable requires a saved Kotlin source file")
        val content = source.content
        val binding = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation)
        val before = binding.previewEvidence(saved) ?: return unproven()
        val original = before.value ?: return unproven()
        fun isSelected(location: SourceLocation): Boolean =
            location.path == path && cursor >= location.range.start && cursor < location.range.end
        val targetUse = original.usages.singleOrNull { isSelected(it.location) }?.targetId
        val local = original.symbols?.symbols?.singleOrNull {
            it.kind == Symbol.Kind.VARIABLE && it.location.path == path && (isSelected(it.location) || it.id == targetUse)
        } ?: return refuse("SelectionUnsupported", "Select a saved Kotlin local declaration or read")
        val reads = original.usages.filter { it.targetId == local.id }.sortedBy { it.location.range.start }
        if (reads.isEmpty()) return refuse("UsageCountUnsupported", "Inline Variable requires at least one compiler-proven local read")
        if (reads.any { it.location.path != path }) return unproven()

        val declarationLine = local.location.range.start.line
        val initializer = original.pureIntExpressions.singleOrNull {
            it.location.path == path && it.insertionPoint?.line == declarationLine
        } ?: return unproven()
        val keyword = initializer.insertionPoint ?: return unproven()

        val declarationStart = TextEdits.offsetOf(content, SourcePosition(declarationLine, 0))
        val declarationEnd = TextEdits.offsetOf(content, SourcePosition(declarationLine + 1, 0))
        val keywordOffset = TextEdits.offsetOf(content, keyword)
        val nameStart = TextEdits.offsetOf(content, local.location.range.start)
        val nameEnd = TextEdits.offsetOf(content, local.location.range.end)
        val initStart = TextEdits.offsetOf(content, initializer.location.range.start)
        val initEnd = TextEdits.offsetOf(content, initializer.location.range.end)
        if (!(declarationStart <= keywordOffset && keywordOffset < nameStart &&
                nameStart < nameEnd && nameEnd < initStart && initStart < initEnd && initEnd < declarationEnd)
        ) return unproven()

        // Delete only a standalone, inferred val. Preserve adjacent comments and other statements.
        if (!content.substring(declarationStart, keywordOffset).all { it == ' ' || it == '\t' } ||
            !Regex("val[ \\t]+").matches(content.substring(keywordOffset, nameStart)) ||
            !Regex("[ \\t]*=[ \\t]*").matches(content.substring(nameEnd, initStart)) ||
            !Regex("[ \\t]*\\r?\\n").matches(content.substring(initEnd, declarationEnd))
        ) return unproven()

        val word = Regex("(?<![\\p{L}\\p{M}\\p{N}_])" + Regex.escape(local.name) + "(?![\\p{L}\\p{M}\\p{N}_])")
        val readOffsets = reads.map { TextEdits.offsetOf(content, it.location.range.start) }
        val occurrences = word.findAll(content).take(reads.size + 2).map { it.range.first }.toList()
        if (occurrences != listOf(nameStart) + readOffsets || readOffsets.any { it < declarationEnd }) return unproven()

        val expression = content.substring(initStart, initEnd)
        val extracted = reads.mapIndexed { index, read ->
            val start = readOffsets[index]
            val end = TextEdits.offsetOf(content, read.location.range.end)
            if (content.substring(start, end) != local.name) return unproven()
            // A short string-template entry needs braces around the substituted expression.
            if (content.getOrNull(start - 1) == '$') {
                KotlinLocalTextChange(start - 1, end, "\${($expression)}", 3)
            } else KotlinLocalTextChange(start, end, "($expression)", 1)
        }
        val changes = listOf(KotlinLocalTextChange(declarationStart, declarationEnd, "")) + extracted
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, changes.map {
            TextEdit(TextEdits.rangeForOffset(content, it.start, it.end - it.start), it.text)
        })))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val stagedText = staged.files.single { it.path == path }.content
        val projection = KotlinLocalBindingProjection(path, content, stagedText, changes)
        val copies = extracted.mapTo(mutableSetOf()) { projection.expression(it, expression.length) }
        val after = binding.previewEvidence(staged) ?: return unproven()
        val transformed = after.value ?: return unproven()
        if (!after.sameClasspath(before) || copies.size != reads.size ||
            !transformed.pureIntExpressions.map { it.location }.containsAll(copies) ||
            !projection.preservesBindings(original, transformed, setOf(initializer.location), copies, removed = local.id)) return unproven()

        fun sameEvidence(current: KotlinCompilerDiagnosticsResult.Available, reviewed: KotlinCompilerDiagnosticsResult.Available) =
            KotlinSavedMethodAuthority.sameCompilerEvidence(current, reviewed) && current.pureIntExpressions == reviewed.pureIntExpressions
        val (lease, gate) = binding.authorize(
            "inlineVariable", LEASE_KIND, TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { sameEvidence(it, original) },
            verifiesAfter = { sameEvidence(it, transformed) },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, original.diagnostics.isEmpty())
            } else emptyMap(),
        )
        return PatchPlan(
            operation = "inlineVariable", status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            summary = "Inline local Kotlin variable '${local.name}' at ${reads.size} verified ${if (reads.size == 1) "read" else "reads"}.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = original.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }
}

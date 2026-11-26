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

/** Inlines one saved local literal addition into the next eager local initializer. */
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
        val read = original.usages.filter { it.targetId == local.id }.singleOrNull()
            ?: return refuse("UsageCountUnsupported", "Inline Variable requires exactly one compiler-proven local read")
        if (read.location.path != path) return unproven()

        val declarationLine = local.location.range.start.line
        val consumer = original.initializerExpressions.singleOrNull {
            it.isEagerReference && it.location == read.location && it.insertionPoint?.line == declarationLine + 1
        } ?: return unproven()
        val initializer = original.initializerExpressions.singleOrNull {
            !it.isEagerReference && it.location.path == path && it.insertionPoint?.line == declarationLine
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
        val readStart = TextEdits.offsetOf(content, read.location.range.start)
        val occurrences = word.findAll(content).take(3).map { it.range.first }.toList()
        if (occurrences != listOf(nameStart, readStart)) return unproven()

        val expression = content.substring(initStart, initEnd)
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, listOf(
            TextEdit(SourceRange(SourcePosition(declarationLine, 0), SourcePosition(declarationLine + 1, 0)), ""),
            TextEdit(read.location.range, "($expression)"),
        ))))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val stagedText = staged.files.single { it.path == path }.content
        val adjustedOffset = readStart - (declarationEnd - declarationStart) + 1
        val inlined = SourceLocation(path, TextEdits.rangeForOffset(stagedText, adjustedOffset, expression.length))
        val nextDeclaration = checkNotNull(consumer.insertionPoint)
        val expectedInsertion = SourcePosition(declarationLine, nextDeclaration.character)
        fun verifiesInlining(compiled: KotlinCompilerDiagnosticsResult.Available): Boolean =
            compiled.symbols?.symbols?.none { it.kind == Symbol.Kind.VARIABLE && it.location.path == path && it.name == local.name } == true &&
                compiled.initializerExpressions.singleOrNull { !it.isEagerReference && it.location == inlined }
                    ?.insertionPoint == expectedInsertion

        val after = binding.previewEvidence(staged) ?: return unproven()
        val transformed = after.value ?: return unproven()
        if (!after.sameClasspath(before) || !verifiesInlining(transformed)) return unproven()
        val (lease, gate) = binding.authorize(
            "inlineVariable", LEASE_KIND, TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = {
                it.symbols?.symbols?.contains(local) == true && it.usages.filter { usage -> usage.targetId == local.id } == listOf(read) &&
                    initializer in it.initializerExpressions && consumer in it.initializerExpressions
            },
            verifiesAfter = ::verifiesInlining,
        )
        return PatchPlan(
            operation = "inlineVariable", status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            summary = "Inline local Kotlin variable '${local.name}'.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = original.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }
}

package org.refactorkit.kotlin

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import java.nio.file.Path

/** Extracts a complete top-level Int expression body using compiler-proven parameter bindings. */
class KotlinExtractMethodPlanner(
    private val kotlin: KotlinLanguageAdapter,
) {
    fun preview(
        snapshot: ProjectSnapshot,
        filePath: Path,
        startLine: Int,
        endLine: Int,
        methodName: String,
    ): PatchPlan = plan(snapshot, filePath, methodName, kotlin::compilerDiagnostics,
        invalidLineRange = startLine < 1 || endLine < startLine,
    ) { _, body -> body.start.line + 1 == startLine && body.end.line + 1 == endLine }

    fun previewExact(
        snapshot: ProjectSnapshot,
        filePath: Path,
        bodyRange: SourceRange,
        methodName: String,
        analyze: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult?,
    ): PatchPlan = plan(snapshot, filePath, methodName, analyze, allowParameters = true) { declaration, body ->
        body == bodyRange && declaration.isTopLevelFunction && declaration.visibility == KotlinDeclarationVisibility.PRIVATE
    }

    private fun plan(
        snapshot: ProjectSnapshot,
        filePath: Path,
        methodName: String,
        analyze: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult?,
        invalidLineRange: Boolean = false,
        allowParameters: Boolean = false,
        selected: (KotlinCompilerDeclarationEvidence, SourceRange) -> Boolean,
    ): PatchPlan {
        val normalized = filePath.normalize()
        val source = snapshot.files.singleOrNull { it.path.normalize() == normalized }
            ?: return refused(snapshot, "kotlin.extractFileMissing", "File not found: $filePath")
        if (source.languageId != "kotlin") return refused(
            snapshot, "kotlin.extractUnsupported", "Kotlin extract requires one saved .kt file",
        )
        val ownership = snapshot.owningBuildSourceRoots(source.path)
        if (ownership.isEmpty() || ownership.map { it.root.normalize() }.distinct().size != 1 ||
            ownership.any { it.generated || it.modelStatus != BuildModelStatus.AVAILABLE }) return refused(
            snapshot, "kotlin.extractSourceOwnershipUnavailable",
            "Kotlin extract requires one authoritative non-generated source root",
        )
        if (!IDENTIFIER.matches(methodName) || methodName in KEYWORDS) return refused(
            snapshot, "kotlin.extractInvalidName", "Invalid Kotlin helper name: $methodName",
        )
        if (invalidLineRange) return refused(
            snapshot, "kotlin.extractInvalidRange", "Kotlin extract uses a non-empty one-based line range",
        )

        val before = available(analyze(snapshot)) ?: return refused(
            snapshot, "kotlin.extractEvidenceUnavailable",
            "Kotlin extract requires complete error-free K2 declaration and usage evidence",
        )
        val candidates = before.symbols.symbols.mapNotNull { symbol ->
            val evidence = before.declarations[symbol.id] ?: return@mapNotNull null
            val body = evidence.bodyRange ?: return@mapNotNull null
            if (symbol.location.path.normalize() == normalized &&
                (evidence.isSimpleIntegerExpressionBody || allowParameters && evidence.integerExpressionParameterReads != null) &&
                selected(evidence, body)) {
                symbol to evidence
            } else null
        }
        if (candidates.size != 1) return refused(
            snapshot, "kotlin.extractSelectionUnsupported",
            "Kotlin extract requires one complete supported top-level Int expression body",
        )
        if (before.symbols.symbols.any { it.name == methodName }) return refused(
            snapshot, "kotlin.extractNameConflict", "A Kotlin declaration already uses helper name '$methodName'",
        )
        val (target, evidence) = candidates.single()
        val bodyRange = requireNotNull(evidence.bodyRange)
        val declarationRange = evidence.declarationRange ?: return refused(
            snapshot, "kotlin.extractRangeUnavailable", "K2 omitted the exact enclosing declaration range",
        )
        val bodyStart = TextEdits.offsetOf(source.content, bodyRange.start)
        val bodyEnd = TextEdits.offsetOf(source.content, bodyRange.end)
        val declarationEnd = TextEdits.offsetOf(source.content, declarationRange.end)
        if (bodyStart !in 0 until bodyEnd || bodyEnd > source.content.length ||
            declarationEnd !in bodyEnd..source.content.length) return refused(
            snapshot, "kotlin.extractRangeUnavailable", "K2 returned an invalid extraction range",
        )
        val expression = source.content.substring(bodyStart, bodyEnd)
        val originalReads = usagesIn(before, source.path, bodyRange)
        val inputs = if (evidence.integerExpressionParameterReads != null) {
            val used = originalReads.map { it.targetId }.toSet()
            val declared = parameters(before, evidence)
            if (originalReads.size != evidence.integerExpressionParameterReads || !declared.map { it.id }.containsAll(used)) {
                return refused(snapshot, "kotlin.extractBindingChanged", "K2 could not bind every selected parameter read")
            }
            declared.filter { it.id in used }
        } else emptyList()
        val arguments = inputs.joinToString(", ") { it.name }
        val helperParameters = inputs.joinToString(", ") { "${it.name}: Int" }
        val invocation = "$methodName($arguments)"
        val newline = if ("\r\n" in source.content) "\r\n" else "\n"
        val helper = "$newline${newline}private fun $methodName($helperParameters) = $expression"
        val workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(source.path, listOf(
            TextEdit(bodyRange, invocation),
            TextEdit(SourceRange(declarationRange.end, declarationRange.end), helper),
        ))))
        val staged = runCatching { WorkspaceEditSimulator.apply(snapshot, workspaceEdit) }.getOrElse {
            return refused(snapshot, "kotlin.extractPreviewInvalid", it.message ?: "Invalid Kotlin extract preview")
        }
        val after = available(analyze(staged)) ?: return refused(
            snapshot, "kotlin.extractStagedEvidenceUnavailable",
            "K2 did not return complete error-free evidence for the extracted post-image",
        )
        val targetAfter = after.declarations.values.singleOrNull { it.jvmIdentity == evidence.jvmIdentity }
        val helperAfter = after.symbols.symbols.singleOrNull { symbol ->
            symbol.kind == Symbol.Kind.FUNCTION && symbol.name == methodName && symbol.location.path.normalize() == normalized
        }
        val helperEvidence = helperAfter?.let { after.declarations[it.id] }
        if (targetAfter == null || helperAfter == null || helperEvidence == null ||
            helperEvidence.jvmOwner != evidence.jvmOwner || helperEvidence.jvmDescriptor != "(${"I".repeat(inputs.size)})I" ||
            helperEvidence.visibility != KotlinDeclarationVisibility.PRIVATE ||
            !(helperEvidence.isSimpleIntegerExpressionBody || helperEvidence.integerExpressionParameterReads != null)) return refused(
            snapshot, "kotlin.extractPostImageIdentityMissing",
            "K2 did not prove retention of the original function and the new private helper",
        )
        val newParameters = parameters(after, helperEvidence)
        if (newParameters.map { it.name } != inputs.map { it.name } ||
            after.declarations.keys - helperAfter.id - newParameters.map { it.id }.toSet() != before.declarations.keys) return refused(
            snapshot, "kotlin.extractPostImageIdentityMissing",
            "K2 did not prove exact retention of old identities plus the helper and its inputs",
        )
        val targetBodyAfter = targetAfter.bodyRange ?: return refused(
            snapshot, "kotlin.extractPostImageIdentityMissing", "K2 omitted the extracted target call range",
        )
        val helperBody = helperEvidence.bodyRange ?: return refused(
            snapshot, "kotlin.extractPostImageIdentityMissing", "K2 omitted the extracted expression range",
        )
        val stagedSource = staged.files.single { it.path.normalize() == normalized }
        val targetBodyStart = TextEdits.offsetOf(stagedSource.content, targetBodyAfter.start)
        val callUsages = usagesIn(after, source.path, targetBodyAfter)
            .sortedBy { it.location.range.start }
        if (sourceText(stagedSource.content, targetBodyAfter) != invocation ||
            callUsages.map { it.targetId } != listOf(helperAfter.id) + inputs.map { it.id } ||
            callUsages.first().location.range.start != targetBodyAfter.start ||
            TextEdits.offsetOf(stagedSource.content, callUsages.first().location.range.end) != targetBodyStart + methodName.length) {
            return refused(
                snapshot, "kotlin.extractCallBindingChanged",
                "The new call does not bind the helper and its arguments in the verified order",
            )
        }
        val helperStart = helperEvidence.declarationRange?.start ?: return refused(
            snapshot, "kotlin.extractPostImageIdentityMissing", "K2 omitted the new helper declaration range",
        )
        val helperHeader = SourceRange(helperStart, helperBody.start)
        val introducedTypes = after.externalTypes.filter {
            it.location.path.normalize() == normalized &&
                it.location.range.start >= helperHeader.start && it.location.range.end <= helperHeader.end
        }
        val parameterTypes = introducedTypes.sortedBy { it.location.range.start }
        if (parameterTypes.size != newParameters.size || parameterTypes.zip(newParameters).any { (type, parameter) ->
                type.jvmBinaryName != "kotlin.Int" || type.location.range.start < parameter.location.range.end ||
                    sourceText(stagedSource.content, type.location.range) != "Int"
            }) return refused(
            snapshot, "kotlin.extractBindingChanged", "K2 did not prove the introduced helper parameter types",
        )
        val helperReads = usagesIn(after, source.path, helperBody)
        val movedBindings = inputs.map { it.id }.zip(newParameters.map { it.id }).toMap()
        val expectedReads = if (evidence.integerExpressionParameterReads != null) originalReads else emptyList()
        if (sourceText(stagedSource.content, helperBody) != expression ||
            relativeBindings(source.content, bodyRange, expectedReads, movedBindings) !=
                relativeBindings(stagedSource.content, helperBody, helperReads, emptyMap()) ||
            usageFingerprint(before, snapshot, expectedReads.toSet()) !=
                usageFingerprint(after, staged, (callUsages + helperReads).toSet(), introducedTypes.toSet())) {
            return refused(
                snapshot, "kotlin.extractBindingChanged",
                "Extracting changes a retained binding or a binding moved into the helper",
            )
        }
        return PatchPlan(
            operation = OPERATION,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.99,
            requiresUserApproval = true,
            summary = "Extract integer expression from '${target.name}' into private top-level '$methodName'.",
            affectedFiles = workspaceEdit.affectedFiles(),
            workspaceEdit = workspaceEdit,
            diagnosticsBefore = before.diagnostics,
            diagnosticsAfterPreview = after.diagnostics,
            warnings = listOf(
                "The helper receives the original Int parameters read by the selected expression.",
            ),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private fun parameters(evidence: Evidence, function: KotlinCompilerDeclarationEvidence): List<Symbol> {
        val parameterPrefix = "${function.jvmOwner}#parameter:${function.jvmName}${function.jvmDescriptor}@"
        return evidence.symbols.symbols.filter {
            it.kind == Symbol.Kind.PARAMETER && evidence.declarations[it.id]?.jvmIdentity?.startsWith(parameterPrefix) == true
        }.sortedBy { evidence.declarations.getValue(it.id).jvmIdentity.removePrefix(parameterPrefix).toInt() }
    }

    private fun usagesIn(evidence: Evidence, path: Path, range: SourceRange) = evidence.usages.filter {
        it.location.path.normalize() == path.normalize() &&
            it.location.range.start >= range.start && it.location.range.end <= range.end
    }

    private fun sourceText(content: String, range: SourceRange) =
        content.substring(TextEdits.offsetOf(content, range.start), TextEdits.offsetOf(content, range.end))

    private fun relativeBindings(
        content: String,
        body: SourceRange,
        reads: List<KotlinCompilerResolvedUsage>,
        replacements: Map<SymbolId, SymbolId>,
    ): List<Pair<IntRange, SymbolId>> {
        val base = TextEdits.offsetOf(content, body.start)
        return reads.sortedBy { it.location.range.start }.map { read ->
            val range = read.location.range
            val start = TextEdits.offsetOf(content, range.start) - base
            val end = TextEdits.offsetOf(content, range.end) - base
            (start until end) to (replacements[read.targetId] ?: read.targetId)
        }
    }

    private fun usageFingerprint(
        evidence: Evidence,
        snapshot: ProjectSnapshot,
        excluded: Set<KotlinCompilerResolvedUsage>,
        introducedTypes: Set<KotlinCompilerExternalTypeUsage> = emptySet(),
    ): List<String> {
        val sources = snapshot.files.associateBy { it.path.normalize() }
        fun selected(path: Path, range: SourceRange): String {
            val source = sources.getValue(path.normalize())
            return source.content.substring(
                TextEdits.offsetOf(source.content, range.start), TextEdits.offsetOf(source.content, range.end),
            )
        }
        return buildList {
            evidence.usages.filterNot { it in excluded }.forEach {
                add("I\u0000${it.location.path.normalize()}\u0000${it.targetId.value}\u0000${selected(it.location.path, it.location.range)}")
            }
            evidence.externalTypes.filterNot { it in introducedTypes }.forEach {
                add("T\u0000${it.location.path.normalize()}\u0000${it.jvmBinaryName}\u0000${selected(it.location.path, it.location.range)}")
            }
            evidence.externalCallables.forEach {
                add("C\u0000${it.location.path.normalize()}\u0000${it.jvmOwner}\u0000${it.callableName}\u0000${it.jvmDescriptor}\u0000${selected(it.location.path, it.location.range)}")
            }
        }.sorted()
    }

    private fun available(result: KotlinCompilerDiagnosticsResult?): Evidence? = when (result) {
        is KotlinCompilerDiagnosticsResult.Available -> if (
            result.symbolFailure == null && result.symbols != null &&
            result.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }
        ) Evidence(
            result.symbols, result.declarations, result.usages,
            result.externalTypeUsages, result.externalCallableUsages, result.diagnostics,
        ) else null
        is KotlinCompilerDiagnosticsResult.Refused -> null
        is KotlinCompilerDiagnosticsResult.Error, null -> null
    }

    private fun refused(
        snapshot: ProjectSnapshot,
        code: String,
        message: String,
        diagnostics: List<Diagnostic> = emptyList(),
    ) = PatchPlan(
        operation = OPERATION,
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = message,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        diagnosticsAfterPreview = diagnostics,
        warnings = listOf(message),
        riskLevel = RiskLevel.HIGH,
        evidence = RefactoringEvidence.NATIVE_AST,
        refusalCode = code,
    )

    private data class Evidence(
        val symbols: org.refactorkit.core.SymbolIndex,
        val declarations: Map<org.refactorkit.core.SymbolId, KotlinCompilerDeclarationEvidence>,
        val usages: List<KotlinCompilerResolvedUsage>,
        val externalTypes: List<KotlinCompilerExternalTypeUsage>,
        val externalCallables: List<KotlinCompilerExternalCallableUsage>,
        val diagnostics: List<Diagnostic>,
    )

    companion object {
        const val OPERATION = "extractMethod"
        private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]{0,511}")
        private val KEYWORDS = setOf(
            "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in",
            "interface", "is", "null", "object", "package", "return", "super", "this", "throw", "true",
            "try", "typealias", "typeof", "val", "var", "when", "while",
        )
    }
}

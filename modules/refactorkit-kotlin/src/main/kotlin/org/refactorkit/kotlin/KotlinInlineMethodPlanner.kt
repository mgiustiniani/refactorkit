package org.refactorkit.kotlin

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import java.util.TreeMap

/** Inline a private top-level Int expression at its compiler-resolved direct calls. */
class KotlinInlineMethodPlanner(
    private val kotlin: KotlinLanguageAdapter,
) {
    fun preview(snapshot: ProjectSnapshot, symbolId: SymbolId): PatchPlan =
        plan(snapshot, kotlin::compilerDiagnostics) { symbolId }

    fun previewAt(
        snapshot: ProjectSnapshot,
        cursor: SourceLocation,
        analyze: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult?,
    ): PatchPlan = plan(snapshot, analyze, requireCallableProof = true) { before ->
        fun selected(location: SourceLocation): Boolean = location.path.normalize() == cursor.path.normalize() &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val declarations = before.symbols.symbols.filter { it.kind == Symbol.Kind.FUNCTION && selected(it.location) }.map { it.id }
        val uses = before.usages.filter { selected(it.location) }.map { it.targetId }
        (declarations + uses).distinct().singleOrNull()
    }

    private fun plan(
        snapshot: ProjectSnapshot,
        analyze: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult?,
        requireCallableProof: Boolean = false,
        select: (Evidence) -> SymbolId?,
    ): PatchPlan {
        val before = available(analyze(snapshot)) ?: return refused(
            snapshot, "kotlin.inlineEvidenceUnavailable",
            "Kotlin inline requires complete error-free K2 declaration and usage evidence",
        )
        val symbolId = select(before)
        val target = before.symbols.symbols.singleOrNull { it.id == symbolId }
            ?: return refused(snapshot, "kotlin.inlineTargetMissing", "Kotlin inline target is absent")
        val declaration = before.declarations[target.id]
            ?: return refused(snapshot, "kotlin.inlineIdentityMissing", "Kotlin inline target lacks K2 evidence")
        val parameterized = requireCallableProof && declaration.integerExpressionParameterReads != null
        if ((!declaration.isSimpleIntegerExpressionBody && !parameterized) || !declaration.isTopLevelFunction ||
            declaration.visibility != KotlinDeclarationVisibility.PRIVATE) return refused(
            snapshot, "kotlin.inlineShapeUnsupported",
            "Kotlin inline requires a supported private top-level Int expression body",
        )
        val unsupportedCallable = if (requireCallableProof) {
            before.callableReferences?.any { it.targetId == null || it.targetId == target.id } != false ||
                snapshot.files.any { (it.languageId != "kotlin" || !it.path.toString().endsWith(".kt")) && "::" in it.content }
        } else snapshot.files.any { "::" in it.content }
        if (unsupportedCallable) return refused(
            snapshot, "kotlin.inlineCallableReferenceUnsupported",
            "Kotlin inline refuses a callable reference to the target or a callable reference without binding evidence",
        )
        val calls = before.usages.filter { it.targetId == target.id }.sortedBy { it.location.range.start }
        if (calls.isEmpty() || !requireCallableProof && calls.size != 1) return refused(
            snapshot, "kotlin.inlineUsageCardinalityUnsupported",
            if (requireCallableProof) "Kotlin inline requires at least one compiler-resolved direct call"
            else "Kotlin inline requires exactly one compiler-resolved direct call",
        )
        if (calls.any { it.location.path.normalize() != target.location.path.normalize() }) return refused(
            snapshot, "kotlin.inlineCrossFileUnsupported", "Every direct call to the private helper must be in the same file",
        )
        val source = snapshot.files.singleOrNull { it.path.normalize() == target.location.path.normalize() }
            ?: return refused(snapshot, "kotlin.inlineFileMissing", "Kotlin inline source file is absent")
        val ownership = snapshot.owningBuildSourceRoots(source.path)
        if (ownership.isEmpty() || ownership.map { it.root.normalize() }.distinct().size != 1 ||
            ownership.any { it.generated || it.modelStatus != BuildModelStatus.AVAILABLE }) return refused(
            snapshot, "kotlin.inlineSourceOwnershipUnavailable",
            "Kotlin inline requires one authoritative non-generated source root",
        )
        val bodyRange = declaration.bodyRange
            ?: return refused(snapshot, "kotlin.inlineRangeUnavailable", "K2 omitted the helper expression range")
        val declarationRange = declaration.declarationRange
            ?: return refused(snapshot, "kotlin.inlineRangeUnavailable", "K2 omitted the helper declaration range")
        val bodyStart = TextEdits.offsetOf(source.content, bodyRange.start)
        val bodyEnd = TextEdits.offsetOf(source.content, bodyRange.end)
        val declarationStart = TextEdits.offsetOf(source.content, declarationRange.start)
        var declarationEnd = TextEdits.offsetOf(source.content, declarationRange.end)
        if (bodyStart !in 0 until bodyEnd ||
            declarationStart !in 0 until declarationEnd || declarationEnd > source.content.length) {
            return refused(
                snapshot, "kotlin.inlineRangeUnavailable", "K2 returned an invalid inline range",
            )
        }
        if (declarationEnd + 2 <= source.content.length &&
            source.content.substring(declarationEnd, declarationEnd + 2) == "\r\n") declarationEnd += 2
        else if (declarationEnd < source.content.length && source.content[declarationEnd] == '\n') declarationEnd++
        val inlining = if (parameterized) {
            parameterizedInlining(source.content, target, declaration, bodyRange, calls, before)
                ?: return refused(
                    snapshot, "kotlin.inlineArgumentBindingUnavailable",
                    "K2 could not bind all call arguments and helper reads to supported Int parameters",
                )
        } else {
            val expression = "(${source.content.substring(bodyStart, bodyEnd)})"
            Inlining(calls.map { call ->
                val end = TextEdits.offsetOf(source.content, call.location.range.end)
                if (!source.content.startsWith("()", end)) return refused(
                    snapshot, "kotlin.inlineDirectCallUnsupported",
                    "A compiler-resolved use is not an exact no-whitespace zero-argument call",
                )
                Replacement(
                    SourceRange(call.location.range.start, TextEdits.positionForOffset(source.content, end + 2)),
                    expression,
                )
            })
        }
        val deleteRange = SourceRange(
            TextEdits.positionForOffset(source.content, declarationStart),
            TextEdits.positionForOffset(source.content, declarationEnd),
        )
        if (inlining.replacements.any { it.range.start >= deleteRange.start && it.range.start < deleteRange.end }) {
            return refused(snapshot, "kotlin.inlineDirectCallUnsupported", "The helper contains a recursive call")
        }
        val workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(source.path,
            inlining.replacements.map { TextEdit(it.range, it.text) } + TextEdit(deleteRange, ""),
        )))
        val staged = runCatching { WorkspaceEditSimulator.apply(snapshot, workspaceEdit) }.getOrElse {
            return refused(snapshot, "kotlin.inlinePreviewInvalid", it.message ?: "Invalid Kotlin inline preview")
        }
        val after = available(analyze(staged)) ?: return refused(
            snapshot, "kotlin.inlineStagedEvidenceUnavailable",
            "K2 did not return complete error-free evidence for the inlined post-image",
        )
        if (requireCallableProof && after.callableReferences?.any { it.targetId == null || it.targetId == target.id } != false) {
            return refused(snapshot, "kotlin.inlineCallableReferenceUnsupported", "The staged Kotlin source lacks complete callable-reference evidence")
        }
        val removed = inlining.parameters + target.id
        if (before.declarations.keys - removed != after.declarations.keys) return refused(
            snapshot, "kotlin.inlinePostImageIdentityMismatch",
            "K2 did not prove exact removal of the private helper and its parameters",
        )
        val introducedTypes = if (parameterized) {
            val current = staged.files.single { it.path == source.path }.content
            val original = source.content
            var delta = 0
            inlining.replacements.flatMap { replacement ->
                val start = TextEdits.offsetOf(original, replacement.range.start)
                val end = TextEdits.offsetOf(original, replacement.range.end)
                val removedPrefix = if (declarationEnd <= start) declarationEnd - declarationStart else 0
                val projected = start + delta - removedPrefix
                delta += replacement.text.length - (end - start)
                if (!current.startsWith(replacement.text, projected)) return refused(
                    snapshot, "kotlin.inlineBindingChanged", "The inlined call differs from the reviewed expression",
                )
                replacement.typeOffsets.map { offset ->
                    val range = TextEdits.rangeForOffset(current, projected + offset, "Int".length)
                    after.externalTypes.singleOrNull { type ->
                        type.jvmBinaryName == "kotlin.Int" && type.location == SourceLocation(source.path, range)
                    } ?: return refused(
                        snapshot, "kotlin.inlineBindingChanged", "K2 did not prove the generated Int argument bindings",
                    )
                }
            }.toSet()
        } else emptySet()
        val beforeBindings = usageFingerprint(
            before, snapshot, removed, Triple(target.location.path.normalize(), declarationRange, bodyRange),
        )
        // The body's bindings appear once per inlined call. Bindings outside it must keep their original count.
        val bodyBindings = usageFingerprint(before, snapshot, removed, null, onlyWithin = SourceLocation(source.path, bodyRange))
        val expectedBindings = (beforeBindings + List(calls.size - 1) { bodyBindings }.flatten()).sorted()
        val afterBindings = usageFingerprint(after, staged, removed, null, introducedTypes)
        if (expectedBindings != afterBindings) return refused(
            snapshot, "kotlin.inlineBindingChanged",
            "Inlining changes a non-target compiler-resolved binding",
        )
        return PatchPlan(
            operation = OPERATION,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.99,
            requiresUserApproval = true,
            summary = "Inline private integer-expression helper '${target.name}' at ${calls.size} verified ${if (calls.size == 1) "call" else "calls"}.",
            affectedFiles = workspaceEdit.affectedFiles(),
            workspaceEdit = workspaceEdit,
            diagnosticsBefore = before.diagnostics,
            diagnosticsAfterPreview = after.diagnostics,
            warnings = listOf("The inlined expression preserves the call's argument evaluation and all retained K2 bindings."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private data class Replacement(
        val range: SourceRange,
        val text: String,
        val typeOffsets: List<Int> = emptyList(),
    )

    private data class Inlining(val replacements: List<Replacement>, val parameters: Set<SymbolId> = emptySet())

    private fun parameterizedInlining(
        content: String,
        target: Symbol,
        declaration: KotlinCompilerDeclarationEvidence,
        bodyRange: SourceRange,
        calls: List<KotlinCompilerResolvedUsage>,
        evidence: Evidence,
    ): Inlining? {
        val descriptor = declaration.jvmDescriptor
        val parameterPrefix = "${declaration.jvmOwner}#parameter:${declaration.jvmName}$descriptor@"
        val formals = evidence.declarations.values.filter { it.jvmIdentity.startsWith(parameterPrefix) }
            .associate { it.jvmIdentity.removePrefix(parameterPrefix).toInt() to it.id }
        if (descriptor != "(${"I".repeat(formals.size)})I") return null
        val reads = evidence.usages.filter {
            it.location.path == target.location.path &&
                it.location.range.start >= bodyRange.start && it.location.range.end <= bodyRange.end
        }
        if (reads.size != declaration.integerExpressionParameterReads) return null

        var prefix = "inlinedArgument"
        while (prefix in content) prefix += "_"
        val replacements = TreeMap<SourcePosition, Replacement>()
        fun offset(position: SourcePosition) = TextEdits.offsetOf(content, position)
        val bodyStart = offset(bodyRange.start)
        val bodyEnd = offset(bodyRange.end)
        for (index in calls.indices.reversed()) {
            val call = calls[index].integerInlineCall ?: return null
            if (call.arguments.size != formals.size) return null
            val names = call.arguments.mapIndexed { position, argument ->
                val parameter = formals[argument.ordinal] ?: return null
                parameter to "$prefix${index * formals.size + position + 1}"
            }.toMap()
            val body = StringBuilder(content.substring(bodyStart, bodyEnd))
            for (read in reads.sortedByDescending { it.location.range.start }) {
                val name = names[read.targetId] ?: return null
                val range = read.location.range
                body.replace(offset(range.start) - bodyStart, offset(range.end) - bodyStart, name)
            }
            val typeOffsets = mutableListOf<Int>()
            val text = buildString {
                append('(')
                for (argument in call.arguments) {
                    append("when (val ").append(names.getValue(formals.getValue(argument.ordinal))).append(": kotlin.")
                    typeOffsets += length
                    append("Int = (")
                    val nested = replacements.subMap(argument.range.start, true, argument.range.end, false)
                    var cursor = offset(argument.range.start)
                    for (child in nested.values) {
                        if (child.range.end > argument.range.end) return null
                        append(content, cursor, offset(child.range.start))
                        typeOffsets += child.typeOffsets.map { length + it }
                        append(child.text)
                        cursor = offset(child.range.end)
                    }
                    append(content, cursor, offset(argument.range.end))
                    nested.clear()
                    append(")) { else -> ")
                }
                append(body)
                repeat(call.arguments.size) { append(" }") }
                append(')')
            }
            // Nested sites must be fully consumed by one compiler-resolved argument.
            if (replacements.ceilingKey(call.range.start)?.let { it < call.range.end } == true) return null
            replacements[call.range.start] = Replacement(call.range, text, typeOffsets)
        }
        return Inlining(replacements.values.toList(), formals.values.toSet())
    }

    private fun usageFingerprint(
        evidence: Evidence,
        snapshot: ProjectSnapshot,
        excluded: Set<SymbolId>,
        excludedDeclaration: Triple<java.nio.file.Path, SourceRange, SourceRange>?,
        introducedTypes: Set<KotlinCompilerExternalTypeUsage> = emptySet(),
        onlyWithin: SourceLocation? = null,
    ): List<String> {
        val sources = snapshot.files.associateBy { it.path.normalize() }
        fun selected(path: java.nio.file.Path, range: SourceRange): String {
            val source = sources.getValue(path.normalize())
            return source.content.substring(
                TextEdits.offsetOf(source.content, range.start), TextEdits.offsetOf(source.content, range.end),
            )
        }
        fun insideExcluded(location: org.refactorkit.core.SourceLocation): Boolean {
            val (path, declaration, body) = excludedDeclaration ?: return false
            if (location.path.normalize() != path) return false
            val source = sources.getValue(path)
            val declarationStart = TextEdits.offsetOf(source.content, declaration.start)
            val declarationEnd = TextEdits.offsetOf(source.content, declaration.end)
            val bodyStart = TextEdits.offsetOf(source.content, body.start)
            val bodyEnd = TextEdits.offsetOf(source.content, body.end)
            val usageStart = TextEdits.offsetOf(source.content, location.range.start)
            val usageEnd = TextEdits.offsetOf(source.content, location.range.end)
            val inDeclaration = usageStart >= declarationStart && usageEnd <= declarationEnd
            val inMovedBody = usageStart >= bodyStart && usageEnd <= bodyEnd
            return inDeclaration && !inMovedBody
        }
        fun included(location: SourceLocation) =
            !insideExcluded(location) && (onlyWithin == null || location.path == onlyWithin.path &&
                location.range.start >= onlyWithin.range.start && location.range.end <= onlyWithin.range.end)
        return buildList {
            evidence.usages.filter { it.targetId !in excluded && included(it.location) }.forEach {
                add("I\u0000${it.location.path.normalize()}\u0000${it.targetId.value}\u0000${selected(it.location.path, it.location.range)}")
            }
            evidence.externalTypes.filter { it !in introducedTypes && included(it.location) }.forEach {
                add("T\u0000${it.location.path.normalize()}\u0000${it.jvmBinaryName}\u0000${selected(it.location.path, it.location.range)}")
            }
            evidence.callableReferences.orEmpty().filter { included(it.location) }.forEach {
                add("R\u0000${it.location.path.normalize()}\u0000${it.targetId?.value}\u0000${selected(it.location.path, it.location.range)}")
            }
            evidence.externalFields.filter { included(it.location) }.forEach {
                add("F\u0000${it.location.path.normalize()}\u0000${it.jvmOwner}\u0000${it.fieldName}\u0000${it.jvmDescriptor}\u0000${selected(it.location.path, it.location.range)}")
            }
            evidence.externalCallables.filter { included(it.location) }.forEach {
                add("C\u0000${it.location.path.normalize()}\u0000${it.jvmOwner}\u0000${it.callableName}\u0000${it.jvmDescriptor}\u0000${selected(it.location.path, it.location.range)}")
            }
        }.sorted()
    }

    private fun available(result: KotlinCompilerDiagnosticsResult?): Evidence? = when (result) {
        is KotlinCompilerDiagnosticsResult.Available -> if (
            result.symbolFailure == null && result.symbols != null &&
            result.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }
        ) Evidence(
            result.symbols, result.declarations, result.usages, result.externalTypeUsages,
            result.externalCallableUsages, result.externalFieldUsages, result.diagnostics, result.callableReferences,
        ) else null
        is KotlinCompilerDiagnosticsResult.Refused -> null
        is KotlinCompilerDiagnosticsResult.Error, null -> null
    }

    private fun refused(snapshot: ProjectSnapshot, code: String, message: String) = PatchPlan(
        operation = OPERATION,
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = message,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        warnings = listOf(message),
        riskLevel = RiskLevel.HIGH,
        evidence = RefactoringEvidence.NATIVE_AST,
        refusalCode = code,
    )

    private data class Evidence(
        val symbols: org.refactorkit.core.SymbolIndex,
        val declarations: Map<SymbolId, KotlinCompilerDeclarationEvidence>,
        val usages: List<KotlinCompilerResolvedUsage>,
        val externalTypes: List<KotlinCompilerExternalTypeUsage>,
        val externalCallables: List<KotlinCompilerExternalCallableUsage>,
        val externalFields: List<KotlinCompilerExternalFieldUsage>,
        val diagnostics: List<Diagnostic>,
        val callableReferences: List<KotlinCompilerCallableReference>?,
    )

    companion object {
        const val OPERATION = "inlineMethod"
    }
}

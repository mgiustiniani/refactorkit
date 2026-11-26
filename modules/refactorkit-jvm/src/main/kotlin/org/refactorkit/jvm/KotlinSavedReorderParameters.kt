package org.refactorkit.jvm

import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Reorders a pair of explicit Int parameters only after proving every affected argument binding. */
object KotlinSavedReorderParameters {
    const val OPERATION = "changeSignature.reorderParameters"
    const val PARAMETERS_METHOD = "kotlin.changeSignatureParameters"
    const val PREVIEW_CAPABILITY = "kotlinSavedReorderIntParameters"
    const val REBIND_CAPABILITY = "kotlinSavedReorderIntParametersLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedReorderIntParametersVerifiedApply"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestReorderIntParameters"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestReorderIntParametersVerifiedApply"
    const val TEST_PARAMETERS_FEATURE = "declaredTestParameterOrder"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedReorderIntParametersToolchain"
    const val LEASE_KIND = "kotlin-saved-reorder-int-parameters-v1"
    const val STALE_CODE = "kotlin.reorderParametersAuthorityStale"

    data class Parameter(val name: String, val ordinal: Int, val range: SourceRange)
    data class Parameters(val function: Symbol, val parameters: List<Parameter>, val testJavaEvidence: String?)

    fun parameters(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Parameters {
        requireKotlinFile(path)
        val authority = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation)
        val compilation = authority.previewEvidence(context.snapshot) ?: evidenceUnavailable()
        val compiler = compilation.value ?: evidenceUnavailable()
        val target = resolveTarget(context.snapshot, path, cursor, compiler)
        val ordered = target.parameters.mapIndexed { ordinal, parameter ->
            Parameter(parameter.symbol.name, ordinal, parameter.symbol.location.range)
        }
        return Parameters(target.function, ordered, compilation.testEvidence?.protocolId)
    }

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        order: List<String>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate> {
        requireKotlinFile(path)
        val saved = context.snapshot
        val authority = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation)
        val before = authority.previewEvidence(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler)
        val originalOrder = target.parameters.map { it.symbol.name }
        if (order != originalOrder.reversed()) refuse("kotlin.reorderParametersOrderUnsupported",
            "Choose the reverse permutation of the two declared Kotlin parameters")
        val beforeCalls = calls(saved, target, compiler, cancellation)
        if (beforeCalls.isEmpty()) refuse("kotlin.reorderParametersReferencesIncomplete", "The private function has no proven direct call")
        val (first, second) = target.parameters.map(ParameterSite::chunk)
        val edits = swap(target.text, first, second) + beforeCalls.filter(Call::positional).flatMap { call ->
            swap(target.text, call.operands[0].range, call.operands[1].range)
        }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, edits)))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = authority.previewEvidence(staged) ?: evidenceUnavailable()
        val transformed = after.value ?: evidenceUnavailable()
        val stagedTarget = resolveTarget(staged, path, target.function.location.range.start, transformed)
        val stagedCalls = calls(staged, stagedTarget, transformed, cancellation)
        if (!after.sameClasspath(before) || stagedTarget.function.id != target.function.id ||
            stagedTarget.parameters.map { it.symbol.name } != order ||
            beforeCalls.associate { it.callee to it.bindings } != stagedCalls.associate { it.callee to it.bindings } ||
            unaffectedBindings(compiler, target, beforeCalls) != unaffectedBindings(transformed, stagedTarget, stagedCalls)
        ) refuse("kotlin.reorderParametersBindingChanged", "K2 could not prove the reordered parameters preserve the original argument and body bindings")

        val (lease, gate) = authority.authorize(OPERATION, LEASE_KIND, TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
        )
        return PatchPlan(
            operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Reorder the two Int parameters of '${target.function.name}'.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    private fun requireKotlinFile(path: Path) {
        if (!path.toString().endsWith(".kt")) unsupported()
    }

    private fun resolveTarget(
        snapshot: ProjectSnapshot,
        path: Path,
        cursor: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): Target {
        val source = snapshot.files.singleOrNull { it.path == path && it.languageId == "kotlin" } ?: unsupported()
        val symbols = compiler.symbols?.symbols ?: evidenceUnavailable()
        fun selected(location: SourceLocation): Boolean =
            location.path == path && cursor >= location.range.start && cursor < location.range.end
        val declarations = symbols.filter { it.kind == Symbol.Kind.FUNCTION && selected(it.location) }.map(Symbol::id)
        val uses = compiler.usages.filter { selected(it.location) }.map { it.targetId }
        val id = (declarations + uses).distinct().singleOrNull() ?: unsupported()
        val function = symbols.singleOrNull { it.id == id && it.kind == Symbol.Kind.FUNCTION && it.location.path == path }
            ?: unsupported()
        val declaration = compiler.declarations[function.id] ?: unsupported()
        if (declaration.visibility != KotlinDeclarationVisibility.PRIVATE || declaration.jvmDescriptor != "(II)I" ||
            !KotlinSavedPrivateRename.plainFunction(function, declaration, source.content)
        ) unsupported()
        val nameEnd = TextEdits.offsetOf(source.content, function.location.range.end)
        val header = PARAMETERS.matchAt(source.content, nameEnd) ?: unsupported()
        val parameters = symbols.filter { symbol ->
            symbol.kind == Symbol.Kind.PARAMETER && symbol.location.path == path && compiler.declarations[symbol.id]?.let {
                it.jvmOwner == declaration.jvmOwner && it.jvmName == declaration.jvmName &&
                    it.jvmDescriptor.substringBeforeLast('@', "") == declaration.jvmDescriptor
            } == true
        }
        val sites = listOf(1, 3).mapIndexed { index, group ->
            val chunk = checkNotNull(header.groups[group])
            val name = checkNotNull(header.groups[group + 1])
            val range = TextEdits.rangeForOffset(source.content, name.range.first, name.value.length)
            val parameter = parameters.singleOrNull { symbol ->
                symbol.name == name.value && symbol.location.range == range &&
                    compiler.declarations[symbol.id]?.jvmDescriptor?.substringAfterLast('@') == index.toString()
            } ?: unsupported()
            ParameterSite(parameter, chunk.range)
        }
        if (parameters.size != 2 || sites.map { it.symbol.name }.distinct().size != 2) unsupported()
        return Target(function, source.content, sites, TextEdits.rangeForOffset(source.content, header.range.first, header.value.length))
    }

    private fun calls(
        snapshot: ProjectSnapshot,
        target: Target,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cancellation: SemanticCancellationToken,
    ): List<Call> {
        val references = compiler.callableReferences
        if (references == null || references.any { it.targetId == target.function.id || it.targetId == null }) referenceUnavailable()
        val usages = compiler.usages.groupBy { it.location }
        val symbols = compiler.symbols?.symbols.orEmpty().associateBy(Symbol::id)
        val calls = compiler.usages.filter { it.targetId == target.function.id }.map { usage ->
            if (cancellation.isCancellationRequested()) refuse("intelligence.cancelled", "Kotlin parameter reorder was cancelled")
            if (usage.location.path != target.function.location.path) referenceUnavailable()
            val range = usage.location.range
            val start = TextEdits.offsetOf(target.text, range.start)
            val end = TextEdits.offsetOf(target.text, range.end)
            if (target.text.substring(start, end) != target.function.name ||
                target.text.getOrNull(start - 1) in setOf('.', ':', '?')) referenceUnavailable()
            val argumentList = ARGUMENTS.matchAt(target.text, end) ?: evaluationUnproven()
            val groups = listOf(1, 3)
            val names = groups.map { argumentList.groups[it]?.value }
            val positional = names.all { it == null }
            val orderedNames = if (positional) target.parameters.map { it.symbol.name } else names.filterNotNull()
            if (orderedNames.size != 2 || orderedNames.toSet() != target.parameters.map { it.symbol.name }.toSet()) {
                referenceUnavailable()
            }
            val operands = groups.mapIndexed { index, group ->
                val value = checkNotNull(argumentList.groups[group + 1])
                val operandRange = TextEdits.rangeForOffset(target.text, value.range.first, value.value.length)
                val location = SourceLocation(target.function.location.path, operandRange)
                val local = if (DECIMAL.matches(value.value)) null else {
                    val bound = usages[location]?.singleOrNull()?.targetId?.let(symbols::get) ?: evaluationUnproven()
                    if (bound.kind != Symbol.Kind.VARIABLE || bound.location.path != location.path) evaluationUnproven()
                    val nameStart = TextEdits.offsetOf(target.text, bound.location.range.start)
                    val lineStart = target.text.lastIndexOf('\n', nameStart - 1) + 1
                    if (!LOCAL_VAL.matches(target.text.substring(lineStart, nameStart))) evaluationUnproven()
                    bound.id
                }
                if (!positional) {
                    val label = checkNotNull(argumentList.groups[group])
                    val labelRange = TextEdits.rangeForOffset(target.text, label.range.first, label.value.length)
                    val expected = target.parameters.single { it.symbol.name == orderedNames[index] }.symbol.id
                    val labelLocation = SourceLocation(target.function.location.path, labelRange)
                    if (usages[labelLocation]?.singleOrNull()?.targetId != expected) referenceUnavailable()
                }
                Operand(value.range, location, ArgumentValue(value.value, local))
            }
            Call(usage.location, positional, operands, orderedNames.zip(operands.map(Operand::value)).toMap())
        }
        val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])" + Regex.escape(target.function.name) + "(?![\\p{L}\\p{M}\\p{N}_])")
        val accounted = (calls.map { it.callee.range } + target.function.location.range).toSet()
        if (token.findAll(target.text).any { match ->
                TextEdits.rangeForOffset(target.text, match.range.first, match.value.length) !in accounted
            }) referenceUnavailable()
        var inspected = 0L
        for (file in snapshot.trackedFiles) {
            if (file.languageId == "kotlin" && file.path.toString().endsWith(".kt")) continue
            inspected += file.content.length
            if (inspected > MAX_TRACKED_CHARACTERS || token.containsMatchIn(file.content)) referenceUnavailable()
        }
        return calls
    }

    private data class ParameterSite(val symbol: Symbol, val chunk: IntRange)
    private data class Target(val function: Symbol, val text: String, val parameters: List<ParameterSite>, val parameterList: SourceRange)
    private data class ArgumentValue(val text: String, val local: SymbolId?)
    private data class Operand(val range: IntRange, val location: SourceLocation, val value: ArgumentValue)
    private data class Call(
        val callee: SourceLocation,
        val positional: Boolean,
        val operands: List<Operand>,
        val bindings: Map<String, ArgumentValue>,
    )

    private data class OtherBindings(
        val symbols: Set<Symbol>,
        val usages: Set<Pair<SourceLocation, String>>,
        val types: Set<org.refactorkit.kotlin.KotlinCompilerExternalTypeUsage>,
        val callables: Set<org.refactorkit.kotlin.KotlinCompilerExternalCallableUsage>,
        val fields: Set<org.refactorkit.kotlin.KotlinCompilerExternalFieldUsage>,
        val references: List<org.refactorkit.kotlin.KotlinCompilerCallableReference>?,
    )

    private fun unaffectedBindings(compiler: KotlinCompilerDiagnosticsResult.Available, target: Target, calls: List<Call>): OtherBindings {
        val parameters = target.parameters.associate { it.symbol.id to it.symbol.name }
        val operands = calls.flatMap { call -> call.operands.map(Operand::location) }.toSet()
        return OtherBindings(
            compiler.symbols?.symbols.orEmpty().filter { it.id !in parameters }.toSet(),
            compiler.usages.filter { it.location !in operands }.map { usage ->
                usage.location to (parameters[usage.targetId]?.let { "parameter:$it" } ?: usage.targetId.value)
            }.toSet(),
            compiler.externalTypeUsages.filterNot { reference ->
                reference.location.path == target.function.location.path &&
                    reference.location.range.start >= target.parameterList.start && reference.location.range.end <= target.parameterList.end
            }.toSet(),
            compiler.externalCallableUsages.toSet(), compiler.externalFieldUsages.toSet(), compiler.callableReferences,
        )
    }

    private fun swap(text: String, first: IntRange, second: IntRange): List<TextEdit> = listOf(
        TextEdit(TextEdits.rangeForOffset(text, first.first, first.last - first.first + 1), text.substring(second)),
        TextEdit(TextEdits.rangeForOffset(text, second.first, second.last - second.first + 1), text.substring(first)),
    )

    private fun unsupported(): Nothing = refuse("kotlin.reorderParametersTargetUnsupported",
        "Select a saved private top-level Kotlin function with exactly two explicit Int parameters and an Int result")
    private fun evidenceUnavailable(): Nothing = refuse("kotlin.reorderParametersEvidenceUnavailable", "Complete K2 and JVM evidence is unavailable")
    private fun referenceUnavailable(): Nothing = refuse("kotlin.reorderParametersReferencesIncomplete",
        "A Kotlin call or reference could not be bound to the original parameter identities")
    private fun evaluationUnproven(): Nothing = refuse("kotlin.reorderParametersEvaluationOrderUnproven",
        "Kotlin reorder requires decimal Int literals or direct reads of proven local vals")
    private fun refuse(code: String, message: String): Nothing = throw JavaContextAuthorityException(code, message)

    private const val NAME = "[A-Za-z_][A-Za-z0-9_]*"
    private const val INT = "(?:0|[1-9][0-9]{0,9})"
    private const val MAX_TRACKED_CHARACTERS = 16L * 1024 * 1024
    private val DECIMAL = Regex(INT)
    private val LOCAL_VAL = Regex("[ \\t]*val[ \\t]+")
    private val PARAMETERS = Regex("[ \\t]*\\([ \\t]*(($NAME)[ \\t]*:[ \\t]*Int)[ \\t]*,[ \\t]*(($NAME)[ \\t]*:[ \\t]*Int)[ \\t]*\\)")
    private const val ARGUMENT = "(?:($NAME)[ \\t]*=[ \\t]*)?($NAME|$INT)"
    private val ARGUMENTS = Regex("[ \\t]*\\([ \\t]*$ARGUMENT[ \\t]*,[ \\t]*$ARGUMENT[ \\t]*\\)")
}

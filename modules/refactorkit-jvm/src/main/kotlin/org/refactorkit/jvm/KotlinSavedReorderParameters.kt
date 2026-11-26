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
import org.refactorkit.kotlin.KotlinCompilerExternalCallableUsage
import org.refactorkit.kotlin.KotlinCompilerExternalTypeUsage
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Changes explicit Int parameters only after proving every affected argument binding. */
object KotlinSavedReorderParameters {
    const val OPERATION = "changeSignature.reorderParameters"
    const val PARAMETERS_METHOD = "kotlin.changeSignatureParameters"
    const val PREVIEW_CAPABILITY = "kotlinSavedReorderIntParameters"
    const val REBIND_CAPABILITY = "kotlinSavedReorderIntParametersLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedReorderIntParametersVerifiedApply"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestReorderIntParameters"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestReorderIntParametersVerifiedApply"
    const val TEST_PARAMETERS_FEATURE = "declaredTestParameterOrder"
    const val ADD_OPERATION = "changeSignature.addParameter"
    const val ADD_PREVIEW_CAPABILITY = "kotlinSavedAddIntParameter"
    const val ADD_REBIND_CAPABILITY = "kotlinSavedAddIntParameterLeaseRebind"
    const val ADD_APPLY_CAPABILITY = "kotlinSavedAddIntParameterVerifiedApply"
    const val ADD_TARGET_FEATURE = "addIntParameterTargets"
    const val TEST_ADD_TARGET_FEATURE = "addTestIntParameterTargets"
    const val TEST_ADD_PREVIEW_CAPABILITY = "kotlinSavedTestAddIntParameter"
    const val TEST_ADD_APPLY_CAPABILITY = "kotlinSavedTestAddIntParameterVerifiedApply"
    const val ADD_TOOLCHAIN_ATTRIBUTE = "kotlinSavedAddIntParameterToolchain"
    const val ADD_LEASE_KIND = "kotlin-saved-add-int-parameter-v1"
    const val ADD_STALE_CODE = "kotlin.addIntParameterAuthorityStale"
    const val REMOVE_OPERATION = "changeSignature.removeParameter"
    const val REMOVE_PREVIEW_CAPABILITY = "kotlinSavedRemoveIntParameter"
    const val REMOVE_REBIND_CAPABILITY = "kotlinSavedRemoveIntParameterLeaseRebind"
    const val REMOVE_APPLY_CAPABILITY = "kotlinSavedRemoveIntParameterVerifiedApply"
    const val REMOVE_TARGET_FEATURE = "removeIntParameterTargets"
    const val TEST_REMOVE_TARGET_FEATURE = "removeTestIntParameterTargets"
    const val TEST_REMOVE_PREVIEW_CAPABILITY = "kotlinSavedTestRemoveIntParameter"
    const val TEST_REMOVE_APPLY_CAPABILITY = "kotlinSavedTestRemoveIntParameterVerifiedApply"
    const val REMOVE_TOOLCHAIN_ATTRIBUTE = "kotlinSavedRemoveIntParameterToolchain"
    const val REMOVE_LEASE_KIND = "kotlin-saved-remove-int-parameter-v1"
    const val REMOVE_STALE_CODE = "kotlin.removeIntParameterAuthorityStale"
    const val WIDEN_OPERATION = "changeSignature.changeParameterType"
    const val WIDEN_PREVIEW_CAPABILITY = "kotlinSavedChangeIntToLongParameterType"
    const val WIDEN_REBIND_CAPABILITY = "kotlinSavedChangeIntToLongParameterTypeLeaseRebind"
    const val WIDEN_APPLY_CAPABILITY = "kotlinSavedChangeIntToLongParameterTypeVerifiedApply"
    const val WIDEN_TARGET_FEATURE = "changeIntToLongParameterTargets"
    const val TEST_WIDEN_TARGET_FEATURE = "changeTestIntToLongParameterTargets"
    const val TEST_WIDEN_PREVIEW_CAPABILITY = "kotlinSavedTestChangeIntToLongParameterType"
    const val TEST_WIDEN_APPLY_CAPABILITY = "kotlinSavedTestChangeIntToLongParameterTypeVerifiedApply"
    const val WIDEN_TOOLCHAIN_ATTRIBUTE = "kotlinSavedChangeIntToLongParameterTypeToolchain"
    const val WIDEN_LEASE_KIND = "kotlin-saved-change-int-to-long-parameter-type-v1"
    const val WIDEN_STALE_CODE = "kotlin.changeIntToLongParameterAuthorityStale"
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
        val target = resolveTarget(context.snapshot, path, cursor, compiler, acceptedDescriptors = READ_DESCRIPTORS)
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
        val target = resolveTarget(saved, path, cursor, compiler, requiredArity = 2)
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
        val stagedTarget = resolveTarget(staged, path, target.function.location.range.start, transformed, requiredArity = 2)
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

    fun previewAddition(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        name: String,
        argument: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate> {
        requireKotlinFile(path)
        val saved = context.snapshot
        if (!Regex(NAME).matches(name) || name.length > 63 || name.all { it == '_' }) {
            refuse("kotlin.addIntParameterNameInvalid", "Choose a plain Kotlin parameter name")
        }
        val authority = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation)
        val before = authority.previewEvidence(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, requiredArity = 1)
        if (nameToken(name).containsMatchIn(target.text)) {
            refuse("kotlin.addIntParameterNameConflict", "The new parameter name already occurs in the selected file")
        }
        val beforeCalls = calls(saved, target, compiler, cancellation, signed = true)
        if (beforeCalls.isEmpty()) referenceUnavailable()
        val insertions = listOf(Insertion(target.parameters.single().chunk.last + 1, ", $name: Int")) +
            beforeCalls.map { call ->
                val text = if (call.positional) ", $argument" else ", $name = $argument"
                Insertion(call.operands.single().range.last + 1, text)
            }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, insertions.map {
            val range = TextEdits.rangeForOffset(target.text, it.offset, 0)
            TextEdit(range, it.text)
        })))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = authority.previewEvidence(staged) ?: evidenceUnavailable()
        val transformed = after.value ?: evidenceUnavailable()
        val projection = InsertionProjection(path, target.text, staged.files.single { it.path == path }.content, insertions)
        val stagedCursor = projection.location(target.function.location).range.start
        val stagedTarget = resolveTarget(staged, path, stagedCursor, transformed, requiredArity = 2)
        val added = stagedTarget.parameters.last().symbol
        val stagedCalls = calls(staged, stagedTarget, transformed, cancellation, signed = true)
        val expectedCalls = beforeCalls.associate { call ->
            projection.location(call.callee) to (call.bindings + (name to ArgumentValue(argument.toString(), null)))
        }
        val oldParameter = target.parameters.single().symbol
        val retainedParameter = stagedTarget.parameters.first().symbol
        val beforeDeclaration = compiler.declarations.getValue(target.function.id)
        val afterDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        val newNames = stagedTarget.parameters.map { it.symbol.name }
        val identities = mapOf(target.function.id to stagedTarget.function.id, oldParameter.id to retainedParameter.id)
        if (!after.sameClasspath(before) || beforeDeclaration.jvmOwner != afterDeclaration.jvmOwner ||
            beforeDeclaration.jvmName != afterDeclaration.jvmName || newNames != listOf(oldParameter.name, name) ||
            expectedCalls != stagedCalls.associate { it.callee to it.bindings } ||
            !preservesInsertionBindings(compiler, transformed, projection, identities, added.id)
        ) refuse("kotlin.addIntParameterBindingChanged", "K2 could not prove every existing argument and reference survives the new parameter")

        val (lease, gate) = authority.authorize(ADD_OPERATION, ADD_LEASE_KIND, ADD_TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
        )
        return PatchPlan(
            operation = ADD_OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Add Int parameter '$name' to '${target.function.name}'.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    fun previewRemoval(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        name: String,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate> {
        requireKotlinFile(path)
        val saved = context.snapshot
        val authority = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation)
        val before = authority.previewEvidence(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, requiredArity = 2)
        val removedIndex = target.parameters.indexOfFirst { it.symbol.name == name }
        if (removedIndex < 0) {
            refuse("kotlin.removeIntParameterNameUnknown", "Choose one of the declared parameter names")
        }
        val removed = target.parameters[removedIndex].symbol
        val retained = target.parameters[1 - removedIndex].symbol
        val declaration = compiler.declarations.getValue(target.function.id)
        val body = declaration.bodyRange ?: evidenceUnavailable()
        if (compiler.usages.any {
                it.targetId == removed.id && it.location.path == path &&
                    it.location.range.start >= body.start && it.location.range.end <= body.end
            }) {
            refuse("kotlin.removeIntParameterUsedInBody", "The selected parameter is used in the function body")
        }
        val beforeCalls = calls(saved, target, compiler, cancellation, signed = true, requirePlainLocals = true) {
            refuse("kotlin.removeIntParameterEvaluationOrderUnproven", "Argument evaluation is not proven side-effect free")
        }
        if (beforeCalls.isEmpty()) referenceUnavailable()
        val discarded = beforeCalls.map { call -> call.operands.single { it.parameterName == name } }
        val deletions = (listOf(removedItemRange(target.parameters.map(ParameterSite::chunk), removedIndex)) +
            beforeCalls.map { call ->
                val index = call.operands.indexOfFirst { it.parameterName == name }
                removedItemRange(call.operands.map { it.argumentStart..it.range.last }, index)
            }).sortedBy(IntRange::first)
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, deletions.map {
            TextEdit(TextEdits.rangeForOffset(target.text, it.first, it.count()), "")
        })))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = authority.previewEvidence(staged) ?: evidenceUnavailable()
        val transformed = after.value ?: evidenceUnavailable()

        // Project the surviving staged symbols and usages back onto their original ranges.
        val stagedText = staged.files.single { it.path == path }.content
        var deletedLength = 0
        val inverseInsertions = deletions.map { range ->
            Insertion(range.first - deletedLength, target.text.substring(range)).also { deletedLength += range.count() }
        }
        val projection = InsertionProjection(path, stagedText, target.text, inverseInsertions)
        val nameOffset = TextEdits.offsetOf(target.text, target.function.location.range.start)
        val stagedNameOffset = nameOffset - deletions.filter { it.last < nameOffset }.sumOf { it.count() }
        val stagedCursor = TextEdits.rangeForOffset(stagedText, stagedNameOffset, 0).start
        val stagedTarget = resolveTarget(staged, path, stagedCursor, transformed, requiredArity = 1)
        val stagedParameter = stagedTarget.parameters.single().symbol
        val stagedDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        val expectedCalls = beforeCalls.associate { it.callee to (it.bindings - name) }
        val stagedCalls = calls(staged, stagedTarget, transformed, cancellation, signed = true)
        val actualCalls = stagedCalls.associate { projection.location(it.callee) to it.bindings }
        val identities = mapOf(stagedTarget.function.id to target.function.id, stagedParameter.id to retained.id)
        if (!after.sameClasspath(before) || declaration.jvmOwner != stagedDeclaration.jvmOwner ||
            declaration.jvmName != stagedDeclaration.jvmName || stagedParameter.name != retained.name ||
            expectedCalls != actualCalls ||
            !preservesInsertionBindings(transformed, compiler, projection, identities, removed.id, discarded.map { it.location }.toSet())
        ) refuse("kotlin.removeIntParameterBindingChanged", "K2 could not prove all retained arguments and references are unchanged")

        val (lease, gate) = authority.authorize(REMOVE_OPERATION, REMOVE_LEASE_KIND, REMOVE_TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
        )
        return PatchPlan(
            operation = REMOVE_OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Remove unused Int parameter '$name' from '${target.function.name}'.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    fun previewWidening(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        name: String,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate> {
        requireKotlinFile(path)
        val saved = context.snapshot
        val authority = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation)
        val before = authority.previewEvidence(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, 1, WIDENING_INPUT_DESCRIPTORS)
        val parameter = target.parameters.single()
        if (name != parameter.symbol.name) {
            refuse("kotlin.changeIntToLongParameterNameUnknown", "Choose the declared parameter name")
        }
        val declaration = compiler.declarations.getValue(target.function.id)
        val intReturn = declaration.jvmDescriptor == "(I)I"
        val body = wideningBody(target, compiler, declaration.bodyRange, intReturn)
        val beforeCalls = calls(saved, target, compiler, cancellation, signed = true, requirePlainLocals = true) {
            refuse("kotlin.changeIntToLongParameterArgumentUnproven", "Call migration requires an Int literal or a plain local Int read")
        }
        if (beforeCalls.isEmpty()) referenceUnavailable()

        val typeChange = WideningEdit(parameter.typeToken.first, parameter.typeToken.count(), "Long")
        val checkedConversion = WideningEdit(body.parameterOffset, 0, "java.lang.Math.toIntExact(")
        val calleeEdits = if (intReturn) {
            listOf(checkedConversion, WideningEdit(body.parameterOffset + name.length, 0, ")"))
        } else {
            listOf(WideningEdit(body.parameterOffset + name.length, ".toLong()".length, ""))
        }
        val callerStarts = beforeCalls.map { call -> WideningEdit(call.operands.single().range.first, 0, "(") }
        val callerConversions = beforeCalls.map { call ->
            WideningEdit(call.operands.single().range.last + 1, 0, ").toLong()")
        }
        val changes = (listOf(typeChange) + calleeEdits + callerStarts + callerConversions).sortedBy(WideningEdit::offset)
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, changes.map {
            TextEdit(TextEdits.rangeForOffset(target.text, it.offset, it.length), it.text)
        })))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = authority.previewEvidence(staged) ?: evidenceUnavailable()
        val transformed = after.value ?: evidenceUnavailable()
        val stagedText = staged.files.single { it.path == path }.content
        val projection = WideningProjection(path, target.text, stagedText, changes)
        val stagedCursor = projection.location(target.function.location).range.start
        val descriptor = if (intReturn) "(J)I" else "(J)J"
        val stagedTarget = resolveTarget(staged, path, stagedCursor, transformed, 1, setOf(descriptor))
        val stagedDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        val stagedParameter = stagedTarget.parameters.single().symbol
        val identities = mapOf(target.function.id to stagedTarget.function.id, parameter.symbol.id to stagedParameter.id)
        val addedCallables = callerConversions.map {
            KotlinCompilerExternalCallableUsage("kotlin.Int", "toLong", projection.generated(it, "toLong"), "()J")
        }.toSet() + if (intReturn) {
            setOf(KotlinCompilerExternalCallableUsage(
                "java.lang.Math", "toIntExact", projection.generated(checkedConversion, "toIntExact"), "(J)I",
            ))
        } else emptySet()
        val addedTypes = setOf(KotlinCompilerExternalTypeUsage("kotlin.Long", projection.generated(typeChange, "Long"))) +
            if (intReturn) setOf(KotlinCompilerExternalTypeUsage("java.lang.Math", projection.generated(checkedConversion, "Math")))
            else emptySet()
        val oldTypeRange = TextEdits.rangeForOffset(target.text, parameter.typeToken.first, parameter.typeToken.count())
        val typeBefore = KotlinCompilerExternalTypeUsage("kotlin.Int", SourceLocation(path, oldTypeRange))
        if (!after.sameClasspath(before) || declaration.jvmOwner != stagedDeclaration.jvmOwner ||
            declaration.jvmName != stagedDeclaration.jvmName || stagedParameter.name != name ||
            !preservesWideningBindings(compiler, transformed, projection, identities, typeBefore, body.conversion, addedTypes, addedCallables)
        ) {
            refuse("kotlin.changeIntToLongParameterBindingChanged", "K2 could not prove the retained numeric operations and argument bindings")
        }

        val (lease, gate) = authority.authorize(WIDEN_OPERATION, WIDEN_LEASE_KIND, WIDEN_TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
        )
        return PatchPlan(
            operation = WIDEN_OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Widen parameter '$name' of '${target.function.name}' from Int to Long.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            warnings = if (intReturn) listOf(
                "The body uses Int arithmetic. New Long arguments outside -2147483648..2147483647 throw ArithmeticException.",
            ) else emptyList(),
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    private data class WideningBody(val parameterOffset: Int, val conversion: KotlinCompilerExternalCallableUsage?)

    private fun wideningBody(
        target: Target,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        range: SourceRange?,
        intReturn: Boolean,
    ): WideningBody {
        fun unsupportedBody(): Nothing = refuse(
            "kotlin.changeIntToLongParameterBodyUnsupported",
            "The body must read the selected Int or convert it directly to Long, optionally multiplying by a literal of the same type",
        )
        if (range == null) unsupportedBody()
        val file = target.function.location.path
        val text = target.text
        val bodyStart = TextEdits.offsetOf(text, range.start)
        val bodyEnd = TextEdits.offsetOf(text, range.end)
        val parameterEnd = TextEdits.offsetOf(text, target.parameterList.end)
        val returnType = if (intReturn) "Int" else "Long"
        if (!Regex("[ \\t]*:[ \\t]*$returnType[ \\t]*=[ \\t]*").matches(text.substring(parameterEnd, bodyStart))) unsupportedBody()
        val shape = (if (intReturn) WIDENING_INT_BODY else WIDENING_LONG_BODY)
            .matchEntire(text.substring(bodyStart, bodyEnd)) ?: unsupportedBody()
        val parameter = target.parameters.single().symbol
        val read = checkNotNull(shape.groups[1])
        val readOffset = bodyStart + read.range.first
        val readLocation = SourceLocation(file, TextEdits.rangeForOffset(text, readOffset, read.value.length))
        if (read.value != parameter.name || compiler.usages.none { it.targetId == parameter.id && it.location == readLocation }) {
            unsupportedBody()
        }
        if (intReturn) return WideningBody(readOffset, null)
        val callLocation = SourceLocation(file, TextEdits.rangeForOffset(text, readOffset + read.value.length + 1, "toLong".length))
        val conversion = KotlinCompilerExternalCallableUsage("kotlin.Int", "toLong", callLocation, "()J")
        if (conversion !in compiler.externalCallableUsages) unsupportedBody()
        return WideningBody(readOffset, conversion)
    }

    private data class WideningEdit(val offset: Int, val length: Int, val text: String) {
        val delta: Int get() = text.length - length
    }

    private class WideningProjection(
        private val file: Path,
        private val before: String,
        private val after: String,
        private val changes: List<WideningEdit>,
    ) {
        fun location(location: SourceLocation): SourceLocation {
            if (location.path != file) return location
            val start = TextEdits.offsetOf(before, location.range.start)
            val end = TextEdits.offsetOf(before, location.range.end)
            val projectedStart = start + changes.filter { it.offset + it.length <= start }.sumOf(WideningEdit::delta)
            val projectedEnd = end + changes.filter { it.offset < end && it.offset + it.length <= end }.sumOf(WideningEdit::delta)
            return SourceLocation(file, TextEdits.rangeForOffset(after, projectedStart, projectedEnd - projectedStart))
        }

        fun generated(edit: WideningEdit, token: String): SourceLocation {
            val start = edit.offset + changes.takeWhile { it !== edit }.sumOf(WideningEdit::delta) + edit.text.indexOf(token)
            return SourceLocation(file, TextEdits.rangeForOffset(after, start, token.length))
        }
    }

    private fun preservesWideningBindings(
        before: KotlinCompilerDiagnosticsResult.Available,
        after: KotlinCompilerDiagnosticsResult.Available,
        projection: WideningProjection,
        identities: Map<SymbolId, SymbolId>,
        oldType: KotlinCompilerExternalTypeUsage,
        oldConversion: KotlinCompilerExternalCallableUsage?,
        addedTypes: Set<KotlinCompilerExternalTypeUsage>,
        addedCallables: Set<KotlinCompilerExternalCallableUsage>,
    ): Boolean {
        fun mapped(id: SymbolId) = identities[id] ?: id
        val symbols = before.symbols?.symbols.orEmpty().map { it.copy(id = mapped(it.id), location = projection.location(it.location)) }
        val usages = before.usages.map { it.copy(targetId = mapped(it.targetId), location = projection.location(it.location)) }
        val types = before.externalTypeUsages.filterNot { it == oldType }.map { it.copy(location = projection.location(it.location)) }
        val calls = before.externalCallableUsages.filterNot { it == oldConversion }.map { it.copy(location = projection.location(it.location)) }
        return oldType in before.externalTypeUsages &&
            symbols.toSet() == after.symbols?.symbols.orEmpty().toSet() &&
            usages.toSet() == after.usages.toSet() &&
            (types.toSet() + addedTypes) == after.externalTypeUsages.toSet() &&
            (calls.toSet() + addedCallables) == after.externalCallableUsages.toSet() &&
            before.externalFieldUsages.map { it.copy(location = projection.location(it.location)) }.toSet() ==
                after.externalFieldUsages.toSet() &&
            before.callableReferences?.map { it.copy(location = projection.location(it.location)) }?.toSet() ==
                after.callableReferences?.toSet()
    }

    private fun removedItemRange(items: List<IntRange>, index: Int): IntRange =
        if (index == 0) items.first().first until items.last().first
        else (items.first().last + 1)..items.last().last

    private data class Insertion(val offset: Int, val text: String)

    private class InsertionProjection(
        private val path: Path,
        private val before: String,
        private val after: String,
        insertions: List<Insertion>,
    ) {
        private val ordered = insertions.sortedBy(Insertion::offset)
        private val addedRanges = ordered.mapIndexed { index, insertion ->
            val start = insertion.offset + ordered.take(index).sumOf { it.text.length }
            start until (start + insertion.text.length)
        }

        fun location(old: SourceLocation): SourceLocation {
            if (old.path != path) return old
            val start = TextEdits.offsetOf(before, old.range.start)
            val end = TextEdits.offsetOf(before, old.range.end)
            val projectedStart = start + ordered.filter { it.offset <= start }.sumOf { it.text.length }
            val projectedEnd = end + ordered.filter { it.offset < end }.sumOf { it.text.length }
            return SourceLocation(path, TextEdits.rangeForOffset(after, projectedStart, projectedEnd - projectedStart))
        }

        fun inserted(location: SourceLocation): Boolean {
            if (location.path != path) return false
            val start = TextEdits.offsetOf(after, location.range.start)
            val end = TextEdits.offsetOf(after, location.range.end)
            return addedRanges.any { start >= it.first && end <= it.last + 1 }
        }
    }

    private fun preservesInsertionBindings(
        before: KotlinCompilerDiagnosticsResult.Available,
        after: KotlinCompilerDiagnosticsResult.Available,
        projection: InsertionProjection,
        identities: Map<SymbolId, SymbolId>,
        added: SymbolId,
        discardedOperands: Set<SourceLocation> = emptySet(),
    ): Boolean {
        fun mapped(id: SymbolId) = identities[id] ?: id
        val symbols = before.symbols?.symbols.orEmpty().map { it.copy(id = mapped(it.id), location = projection.location(it.location)) }
        if (symbols.toSet() != after.symbols?.symbols.orEmpty().filter { it.id != added }.toSet()) return false
        val usages = before.usages.map { it.copy(targetId = mapped(it.targetId), location = projection.location(it.location)) }
        val retainedUses = after.usages.filterNot {
            projection.inserted(it.location) && (it.targetId == added || it.location in discardedOperands)
        }
        return usages.toSet() == retainedUses.toSet() &&
            before.externalTypeUsages.map { it.copy(location = projection.location(it.location)) }.toSet() ==
                after.externalTypeUsages.filterNot { it.jvmBinaryName == "kotlin.Int" && projection.inserted(it.location) }.toSet() &&
            before.externalCallableUsages.map { it.copy(location = projection.location(it.location)) }.toSet() ==
                after.externalCallableUsages.toSet() &&
            before.externalFieldUsages.map { it.copy(location = projection.location(it.location)) }.toSet() ==
                after.externalFieldUsages.toSet() &&
            before.callableReferences?.map { it.copy(location = projection.location(it.location)) }?.toSet() ==
                after.callableReferences?.toSet()
    }

    private fun requireKotlinFile(path: Path) {
        if (!path.toString().endsWith(".kt")) unsupported()
    }

    private fun resolveTarget(
        snapshot: ProjectSnapshot,
        path: Path,
        cursor: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        requiredArity: Int? = null,
        acceptedDescriptors: Set<String> = INT_PARAMETER_DESCRIPTORS,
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
        val descriptor = declaration.jvmDescriptor
        if (descriptor !in acceptedDescriptors) unsupported()
        val arity = if (descriptor == "(II)I") 2 else 1
        val parameterType = if (descriptor.startsWith("(J)")) "Long" else "Int"
        if ((requiredArity != null && requiredArity != arity) || declaration.visibility != KotlinDeclarationVisibility.PRIVATE ||
            !KotlinSavedPrivateRename.plainFunction(function, declaration, source.content)
        ) unsupported()
        val nameEnd = TextEdits.offsetOf(source.content, function.location.range.end)
        val grammar = when {
            arity == 2 -> PARAMETERS
            parameterType == "Long" -> SINGLE_LONG_PARAMETER
            else -> SINGLE_PARAMETER
        }
        val header = grammar.matchAt(source.content, nameEnd) ?: unsupported()
        val parameters = symbols.filter { symbol ->
            symbol.kind == Symbol.Kind.PARAMETER && symbol.location.path == path && compiler.declarations[symbol.id]?.let {
                it.jvmOwner == declaration.jvmOwner && it.jvmName == declaration.jvmName &&
                    it.jvmDescriptor.substringBeforeLast('@', "") == declaration.jvmDescriptor
            } == true
        }
        val sites = (if (arity == 1) listOf(1) else listOf(1, 3)).mapIndexed { index, group ->
            val chunk = checkNotNull(header.groups[group])
            val name = checkNotNull(header.groups[group + 1])
            val range = TextEdits.rangeForOffset(source.content, name.range.first, name.value.length)
            val parameter = parameters.singleOrNull { symbol ->
                symbol.name == name.value && symbol.location.range == range &&
                    compiler.declarations[symbol.id]?.jvmDescriptor?.substringAfterLast('@') == index.toString()
            } ?: unsupported()
            ParameterSite(parameter, chunk.range, (chunk.range.last + 1 - parameterType.length)..chunk.range.last)
        }
        if (parameters.size != arity || sites.map { it.symbol.name }.distinct().size != arity) unsupported()
        return Target(function, source.content, sites, TextEdits.rangeForOffset(source.content, header.range.first, header.value.length))
    }

    private fun calls(
        snapshot: ProjectSnapshot,
        target: Target,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cancellation: SemanticCancellationToken,
        signed: Boolean = false,
        requirePlainLocals: Boolean = false,
        onUnknownEvaluation: () -> Nothing = ::evaluationUnproven,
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
            val arity = target.parameters.size
            val grammar = if (signed) {
                if (arity == 1) SIGNED_SINGLE_ARGUMENT else SIGNED_ARGUMENTS
            } else ARGUMENTS
            val argumentList = grammar.matchAt(target.text, end) ?: onUnknownEvaluation()
            val groups = if (arity == 1) listOf(1) else listOf(1, 3)
            val names = groups.map { argumentList.groups[it]?.value }
            val positional = names.all { it == null }
            val orderedNames = if (positional) target.parameters.map { it.symbol.name } else names.filterNotNull()
            if (orderedNames.size != arity || orderedNames.toSet() != target.parameters.map { it.symbol.name }.toSet()) {
                referenceUnavailable()
            }
            val operands = groups.mapIndexed { index, group ->
                val value = checkNotNull(argumentList.groups[group + 1])
                val operandRange = TextEdits.rangeForOffset(target.text, value.range.first, value.value.length)
                val location = SourceLocation(target.function.location.path, operandRange)
                val local = if ((if (signed) SIGNED_DECIMAL else DECIMAL).matches(value.value)) null else {
                    val bound = usages[location]?.singleOrNull()?.targetId?.let(symbols::get) ?: onUnknownEvaluation()
                    if (bound.kind != Symbol.Kind.VARIABLE || bound.location.path != location.path) onUnknownEvaluation()
                    val nameStart = TextEdits.offsetOf(target.text, bound.location.range.start)
                    val lineStart = target.text.lastIndexOf('\n', nameStart - 1) + 1
                    if (!LOCAL_VAL.matches(target.text.substring(lineStart, nameStart))) onUnknownEvaluation()
                    val nameEnd = TextEdits.offsetOf(target.text, bound.location.range.end)
                    if (requirePlainLocals && PLAIN_LOCAL_INITIALIZER.matchAt(target.text, nameEnd) == null) {
                        onUnknownEvaluation()
                    }
                    bound.id
                }
                if (!positional) {
                    val label = checkNotNull(argumentList.groups[group])
                    val labelRange = TextEdits.rangeForOffset(target.text, label.range.first, label.value.length)
                    val expected = target.parameters.single { it.symbol.name == orderedNames[index] }.symbol.id
                    val labelLocation = SourceLocation(target.function.location.path, labelRange)
                    if (usages[labelLocation]?.singleOrNull()?.targetId != expected) referenceUnavailable()
                }
                Operand(value.range, location, ArgumentValue(value.value, local), orderedNames[index],
                    argumentList.groups[group]?.range?.first ?: value.range.first)
            }
            Call(usage.location, positional, operands, orderedNames.zip(operands.map(Operand::value)).toMap())
        }
        val token = nameToken(target.function.name)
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

    private data class ParameterSite(val symbol: Symbol, val chunk: IntRange, val typeToken: IntRange)
    private data class Target(val function: Symbol, val text: String, val parameters: List<ParameterSite>, val parameterList: SourceRange)
    private data class ArgumentValue(val text: String, val local: SymbolId?)
    private data class Operand(
        val range: IntRange, val location: SourceLocation, val value: ArgumentValue,
        val parameterName: String, val argumentStart: Int,
    )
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

    private fun nameToken(name: String): Regex =
        Regex("(?<![\\p{L}\\p{M}\\p{N}_])" + Regex.escape(name) + "(?![\\p{L}\\p{M}\\p{N}_])")

    private const val NAME = "[A-Za-z_][A-Za-z0-9_]*"
    private const val INT = "(?:0|[1-9][0-9]{0,9})"
    private const val MAX_TRACKED_CHARACTERS = 16L * 1024 * 1024
    private val DECIMAL = Regex(INT)
    private const val SIGNED_INT = "-?$INT"
    private val SIGNED_DECIMAL = Regex(SIGNED_INT)
    private val LOCAL_VAL = Regex("[ \\t]*val[ \\t]+")
    private val PLAIN_LOCAL_INITIALIZER = Regex("[ \t]*(?::[ \t]*(?:kotlin\\.)?Int[ \t]*)?=")
    private val INT_PARAMETER_DESCRIPTORS = setOf("(I)I", "(II)I")
    private val WIDENING_INPUT_DESCRIPTORS = setOf("(I)I", "(I)J")
    private val READ_DESCRIPTORS = INT_PARAMETER_DESCRIPTORS + WIDENING_INPUT_DESCRIPTORS
    private val WIDENING_INT_BODY = Regex("($NAME)(?:[ \t]*\\*[ \t]*$SIGNED_INT)?")
    private val WIDENING_LONG_BODY = Regex("($NAME)\\.toLong\\(\\)(?:[ \t]*\\*[ \t]*-?(?:0|[1-9][0-9]{0,18})L)?")
    private val SINGLE_PARAMETER = Regex("[ \\t]*\\([ \\t]*(($NAME)[ \\t]*:[ \\t]*Int)[ \\t]*\\)")
    private val SINGLE_LONG_PARAMETER = Regex("[ \t]*\\([ \t]*(($NAME)[ \t]*:[ \t]*Long)[ \t]*\\)")
    private val PARAMETERS = Regex("[ \\t]*\\([ \\t]*(($NAME)[ \\t]*:[ \\t]*Int)[ \\t]*,[ \\t]*(($NAME)[ \\t]*:[ \\t]*Int)[ \\t]*\\)")
    private const val ARGUMENT = "(?:($NAME)[ \\t]*=[ \\t]*)?($NAME|$INT)"
    private const val SIGNED_ARGUMENT = "(?:($NAME)[ \\t]*=[ \\t]*)?($NAME|$SIGNED_INT)"
    private val SIGNED_SINGLE_ARGUMENT = Regex("[ \\t]*\\([ \\t]*$SIGNED_ARGUMENT[ \\t]*\\)")
    private val SIGNED_ARGUMENTS = Regex("[ \\t]*\\([ \\t]*$SIGNED_ARGUMENT[ \\t]*,[ \\t]*$SIGNED_ARGUMENT[ \\t]*\\)")
    private val ARGUMENTS = Regex("[ \\t]*\\([ \\t]*$ARGUMENT[ \\t]*,[ \\t]*$ARGUMENT[ \\t]*\\)")
}

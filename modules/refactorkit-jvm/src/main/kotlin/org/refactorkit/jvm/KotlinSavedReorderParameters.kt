package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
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
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinCompilerExternalCallableUsage
import org.refactorkit.kotlin.KotlinCompilerExternalTypeUsage
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinCompilerPropertyUpdate
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinCompilerResolvedUsage
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Changes supported Kotlin parameters only after proving every affected argument binding. */
object KotlinSavedReorderParameters {
    const val MAX_REORDER_PARAMETERS = 16
    const val OPERATION = "changeSignature.reorderParameters"
    const val PARAMETERS_METHOD = "kotlin.changeSignatureParameters"
    const val PREVIEW_CAPABILITY = "kotlinSavedReorderIntParameters"
    const val REBIND_CAPABILITY = "kotlinSavedReorderIntParametersLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedReorderIntParametersVerifiedApply"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestReorderIntParameters"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestReorderIntParametersVerifiedApply"
    const val CONSTRUCTOR_REORDER_FEATURE = "kotlinSavedConstructorParameterOrder"
    const val OVERLOADED_CONSTRUCTOR_EDITS_FEATURE = "kotlinSavedOverloadedConstructorParameterEdits"
    const val PRIVATE_JVM_NAME_EDITS_FEATURE = "kotlinSavedPrivateJvmNameParameterEdits"
    const val PRIVATE_SUSPEND_EDITS_FEATURE = "kotlinSavedPrivateSuspendParameterEdits"
    const val PRIVATE_EXTENSION_EDITS_FEATURE = "kotlinSavedPrivateExtensionParameterEdits"
    const val PRIVATE_MEMBER_EDITS_FEATURE = "kotlinSavedPrivateMemberParameterEdits"
    const val CONSTRUCTOR_ADD_REMOVE_FEATURE = "kotlinSavedConstructorParameterAddRemove"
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
    const val RETURN_OPERATION = "changeSignature.changeReturnType"
    const val RETURN_PREVIEW_CAPABILITY = "kotlinSavedChangeIntToLongReturnType"
    const val RETURN_NARROW_PREVIEW_CAPABILITY = "kotlinSavedChangeLongToIntReturnType"
    const val RETURN_INFERRED_PREVIEW_CAPABILITY = "kotlinSavedInferredNumericReturnType"
    const val RETURN_NULLABLE_PREVIEW_CAPABILITY = "kotlinSavedNullableNumericReturnType"
    const val PUBLIC_RETURN_PREVIEW_CAPABILITY = "kotlinSavedPublicJvmReturnTypeJavaCallers"
    const val PUBLIC_RETURN_NARROW_CAPABILITY = "kotlinSavedPublicJvmChangeLongToIntReturnType"
    const val PUBLIC_RETURN_BLOCK_BODY_CAPABILITY = "kotlinSavedPublicJvmBlockReturnType"
    const val PUBLIC_EXTENSION_RETURN_CAPABILITY = "kotlinSavedPublicJvmExtensionReturnType"
    const val PUBLIC_MEMBER_RETURN_CAPABILITY = "kotlinSavedPublicJvmMemberReturnType"
    const val PUBLIC_JVM_NAME_RETURN_CAPABILITY = "kotlinSavedPublicJvmNamedReturnType"
    const val PUBLIC_SUSPEND_RETURN_CAPABILITY = "kotlinSavedPublicJvmSuspendReturnType"
    const val PUBLIC_NULLABLE_RETURN_CAPABILITY = "kotlinSavedPublicJvmNullableReturnType"
    const val PUBLIC_DOWNSTREAM_RETURN_CAPABILITY = "kotlinSavedDownstreamPublicJvmReturnType"
    const val PUBLIC_RETURN_WITH_PREREQUISITES_CAPABILITY = "kotlinSavedPublicJvmReturnTypeWithPrerequisites"
    const val PUBLIC_RETURN_AT_DOWNSTREAM_CALL_CAPABILITY = "kotlinSavedPublicJvmReturnTypeAtDownstreamCall"
    const val PUBLIC_DOWNSTREAM_SUSPEND_RETURN_CAPABILITY = "kotlinSavedDownstreamPublicJvmSuspendReturnType"
    const val PUBLIC_DOWNSTREAM_MEMBER_RETURN_CAPABILITY = "kotlinSavedDownstreamPublicJvmMemberReturnType"
    const val PUBLIC_DOWNSTREAM_JVM_NAME_RETURN_CAPABILITY = "kotlinSavedDownstreamPublicJvmNamedReturnType"
    const val PUBLIC_DOWNSTREAM_EXTENSION_RETURN_CAPABILITY = "kotlinSavedDownstreamPublicJvmExtensionReturnType"
    const val PUBLIC_DOWNSTREAM_NULLABLE_RETURN_CAPABILITY = "kotlinSavedDownstreamPublicJvmNullableReturnType"
    const val PUBLIC_RETURN_LOCAL_CALLERS_CAPABILITY = "kotlinSavedPublicJvmReturnTypeLocalKotlinCallers"
    const val RETURN_REBIND_CAPABILITY = "kotlinSavedChangeIntToLongReturnTypeLeaseRebind"
    const val RETURN_APPLY_CAPABILITY = "kotlinSavedChangeIntToLongReturnTypeVerifiedApply"
    const val TEST_RETURN_PREVIEW_CAPABILITY = "kotlinSavedTestChangeIntToLongReturnType"
    const val TEST_RETURN_APPLY_CAPABILITY = "kotlinSavedTestChangeIntToLongReturnTypeVerifiedApply"
    const val RETURN_TOOLCHAIN_ATTRIBUTE = "kotlinSavedChangeIntToLongReturnTypeToolchain"
    const val RETURN_LEASE_KIND = "kotlin-saved-change-int-to-long-return-type-v1"
    const val RETURN_STALE_CODE = "kotlin.changeIntToLongReturnAuthorityStale"
    const val WIDEN_OPERATION = "changeSignature.changeParameterType"
    const val WIDEN_PREVIEW_CAPABILITY = "kotlinSavedChangeIntToLongParameterType"
    const val WIDEN_JAVA_CALLERS_CAPABILITY = "kotlinSavedConstructorParameterTypeJavaCallers"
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

    data class Parameter(
        val name: String, val ordinal: Int, val range: SourceRange, val type: String,
        val defaultValue: Int?, val defaultExpressionRange: SourceRange?,
    )
    data class Parameters(val function: Symbol, val parameters: List<Parameter>, val testJavaEvidence: String?)

    fun parameters(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        allowConstructor: Boolean = false,
        allowConstructorEdits: Boolean = false,
    ): Parameters {
        requireKotlinFile(path)
        val authority = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation,
            captureJavaBindings = allowConstructor)
        val compilation = authority.previewEvidence(context.snapshot) ?: evidenceUnavailable()
        val compiler = compilation.value ?: evidenceUnavailable()
        val target = resolveTarget(context.snapshot, path, cursor, compiler,
            allowConstructor = allowConstructor || allowConstructorEdits, allowParameterless = true)
        if (allowConstructorEdits) verifyPrivateConstructor(target, compiler)
        val ordered = target.parameters.mapIndexed { ordinal, parameter ->
            val literal = parameter.literalDefault?.toInt()?.takeIf { parameter.type == "Int" }
            Parameter(parameter.symbol.name, ordinal, parameter.symbol.location.range, "kotlin.${parameter.type}", literal,
                parameter.defaultRange.takeIf { literal == null })
        }
        return Parameters(target.constructorType ?: target.function, ordered, compilation.testEvidence?.protocolId)
    }

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        order: List<String>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate> = KotlinSavedLocalInitializerAuthority(
        context, path, toolchain, cancellation,
    ).withPreviewEvidence { authority, analyze ->
        requireKotlinFile(path)
        val saved = context.snapshot
        val before = analyze(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, allowConstructor = true)
        verifyPrivateConstructor(target, compiler)
        if (target.parameters.size < 2) unsupported()
        val originalOrder = target.parameters.map { it.symbol.name }
        if (order == originalOrder || order.size != originalOrder.size || order.toSet() != originalOrder.toSet()) {
            refuse("kotlin.reorderParametersOrderUnsupported", "Choose a different order containing every declared Kotlin parameter once")
        }
        val slots = target.parameters.associateBy { it.symbol.name }
        val originalDeclaration = compiler.declarations.getValue(target.function.id)
        val reorderedDescriptor = target.jvmDescriptor(
            order.map { JVM_BY_TYPE.getValue(slots.getValue(it).type) }, originalDeclaration.jvmDescriptor,
        )
        requireNewCallableDescriptor(target, compiler, reorderedDescriptor)
        val simpleCalls = if (target.constructorType != null || target.requiresOverloadProof || originalOrder.size != 2 ||
            target.parameters.any { it.type != "Int" }) null else try {
            simpleCalls(saved, target, compiler, cancellation)
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code != EVALUATION_UNPROVEN) throw failure
            null
        }
        val orderedCalls = if (simpleCalls == null) orderedCalls(saved, target, compiler, cancellation) else emptyMap()
        if (simpleCalls.orEmpty().isEmpty() && orderedCalls.isEmpty()) referenceUnavailable()

        val defaultOrder = target.parameters.filter { it.defaultRange != null && !it.nonThrowingDefault }
            .map { it.symbol.name }
        if (defaultOrder.isNotEmpty()) {
            val reordered = order.filter { it in defaultOrder }
            val supplied = simpleCalls?.map { it.bindings.keys }
                ?: orderedCalls.values.map { args -> args.map(OrderedArgument::name).toSet() }
            if (supplied.any { provided -> defaultOrder.filterNot { it in provided } != reordered.filterNot { it in provided } }) {
                refuse("kotlin.reorderParametersDefaultOrderUnproven",
                    "An existing call would evaluate its omitted default expressions in a different order")
            }
            val names = target.parameters.associate { it.symbol.id to it.symbol.name }
            val indices = order.withIndex().associate { (index, name) -> name to index }
            for (parameter in target.parameters) {
                val default = parameter.defaultRange ?: continue
                if (compiler.usages.any { use ->
                        use.location.path == path && use.location.range.within(default) &&
                            names[use.targetId]?.let { indices.getValue(it) >= indices.getValue(parameter.symbol.name) } == true
                    }) {
                    refuse("kotlin.reorderParametersDefaultDependencyChanged",
                        "A default expression would no longer have access to an earlier parameter")
                }
            }
        }
        if ((simpleCalls?.map(Call::callee) ?: orderedCalls.keys).any { it.range.within(target.parameterList) }) {
            referenceUnavailable()
        }

        val parameterEdits = target.parameters.zip(order).mapNotNull { (original, replacementName) ->
            val replacement = slots.getValue(replacementName)
            if (original == replacement) null else TextEdit(
                TextEdits.rangeForOffset(target.text, original.chunk.first, original.chunk.count()),
                target.text.substring(replacement.chunk),
            )
        }
        val swappable = simpleCalls.orEmpty().filter { it.positional && it.operands.size == 2 }
        val positionalSwaps = swappable.flatMap { call -> swap(target.text, call.operands[0].range, call.operands[1].range) }
        val labels = if (simpleCalls != null) {
            (simpleCalls - swappable.toSet()).flatMap { call ->
                call.operands.filter { it.argumentStart == it.range.first }.map {
                    Insertion(it.range.first, "${it.parameterName} = ")
                }
            }
        } else {
            // Kotlin evaluates supplied arguments in their source order, including named arguments.
            orderedCalls.values.flatten().filter { it.label == null }.map {
                Insertion(TextEdits.offsetOf(target.text, it.expression.range.start), "${it.name} = ")
            }
        }
        val edits = parameterEdits + positionalSwaps + labels.map {
            TextEdit(TextEdits.rangeForOffset(target.text, it.offset, 0), it.text)
        }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, edits)))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = analyze(staged) ?: evidenceUnavailable()
        val transformed = after.value ?: evidenceUnavailable()
        val projection = InsertionProjection(path, target.text, staged.files.single { it.path == path }.content, labels)
        val stagedCursor = projection.location(target.function.location).range.start
        val stagedTarget = resolveTarget(staged, path, stagedCursor, transformed, originalOrder.size,
            setOf(reorderedDescriptor), allowConstructor = target.constructorType != null)
        verifyPrivateConstructor(stagedTarget, transformed)
        val stagedDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        val functionIds = mapOf(target.function.id to stagedTarget.function.id)
        val stagedSlots = stagedTarget.parameters.associateBy { it.symbol.name }
        fun movedLocation(location: SourceLocation): SourceLocation {
            // The implicit primary constructor is anchored at the opening parenthesis.
            if (location == target.function.location || location.path != path ||
                !location.range.within(target.parameterList)
            ) return projection.location(location)
            val start = TextEdits.offsetOf(target.text, location.range.start)
            val end = TextEdits.offsetOf(target.text, location.range.end)
            val original = target.parameters.singleOrNull { start in it.chunk && end <= it.chunk.last + 1 }
                ?: referenceUnavailable()
            val replacement = stagedSlots.getValue(original.symbol.name)
            return SourceLocation(path, TextEdits.rangeForOffset(stagedTarget.text,
                replacement.chunk.first + start - original.chunk.first, end - start))
        }
        val originalDefaults = target.parameters.associate { it.symbol.name to it.defaultValue }
        val stagedDefaults = stagedTarget.parameters.associate { it.symbol.name to it.defaultValue }
        val bindingsPreserved = if (simpleCalls != null) {
            val stagedCalls = simpleCalls(staged, stagedTarget, transformed, cancellation)
            simpleCalls.associate { projection.location(it.callee) to it.bindings } == stagedCalls.associate { it.callee to it.bindings } &&
                unaffectedBindings(compiler, target, simpleArgumentBindings(target, simpleCalls), ::movedLocation, functionIds) ==
                unaffectedBindings(transformed, stagedTarget, simpleArgumentBindings(stagedTarget, stagedCalls))
        } else {
            val stagedCalls = orderedCalls(staged, stagedTarget, transformed, cancellation)
            val expected = orderedCalls.map { (callee, arguments) ->
                projection.location(callee) to arguments.map { it.name to projection.location(it.expression) }
            }.toMap()
            val actual = stagedCalls.mapValues { (_, arguments) -> arguments.map { it.name to it.expression } }
            val oldLabels = orderedCalls.values.flatten().mapNotNull(OrderedArgument::label).toSet()
            val newLabels = stagedCalls.values.flatten().mapNotNull(OrderedArgument::label).toSet()
            expected == actual && stagedCalls.values.flatten().all { it.label != null } &&
                unaffectedBindings(compiler, target, oldLabels, ::movedLocation, functionIds) ==
                unaffectedBindings(transformed, stagedTarget, newLabels)
        }
        if (!after.sameClasspath(before) || stagedDeclaration.jvmOwner != originalDeclaration.jvmOwner ||
            stagedDeclaration.jvmName != originalDeclaration.jvmName ||
            stagedTarget.parameters.map { it.symbol.name } != order || originalDefaults != stagedDefaults || !bindingsPreserved
        ) refuse("kotlin.reorderParametersBindingChanged", "K2 could not prove the reordered parameters preserve the original argument, default and body bindings")

        val (lease, gate) = authority.authorize(OPERATION, LEASE_KIND, TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) &&
                it.parameterReorderCalls == compiler.parameterReorderCalls },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) &&
                it.parameterReorderCalls == transformed.parameterReorderCalls },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
            reuseTestMainImage = true,
        )
        PatchPlan(
            operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = if (target.parameters.all { it.type == "Int" }) {
                "Reorder the ${target.parameters.size} Int parameters of '${target.function.name}'."
            } else "Reorder the ${target.parameters.size} parameters of '${target.function.name}'.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    private fun verifyPrivateConstructor(target: Target, compiler: KotlinCompilerDiagnosticsResult.Available) {
        val type = target.constructorType ?: return
        val declaration = compiler.declarations[type.id] ?: evidenceUnavailable()
        val range = declaration.declarationRange ?: evidenceUnavailable()
        val start = TextEdits.offsetOf(target.text, range.start)
        val name = TextEdits.offsetOf(target.text, type.location.range.start)
        if (name <= start || !Regex("private\\s+class\\s+").matches(target.text.substring(start, name))) unsupported()

        val constructors = compiler.symbols?.symbols.orEmpty().filter {
            it.kind == Symbol.Kind.CONSTRUCTOR && compiler.declarations[it.id]?.jvmOwner == declaration.jvmOwner
        }
        if (constructors.size == 1) return
        val primary = constructors.singleOrNull { compiler.declarations[it.id]?.declarationRange == it.location.range }
            ?: unsupported()
        val typeEnd = TextEdits.offsetOf(target.text, type.location.range.end)
        val primaryStart = TextEdits.offsetOf(target.text, primary.location.range.start)
        val primaryToken = spelling(target.text, primary.location.range)
        if (primaryStart < typeEnd || primaryToken !in setOf("(", "constructor") ||
            !CONSTRUCTOR_VISIBILITY_PREFIX.matches(target.text.substring(typeEnd, primaryStart))
        ) unsupported()
        for (secondary in constructors.filterNot { it.id == primary.id }) {
            val secondaryRange = compiler.declarations[secondary.id]?.declarationRange ?: unsupported()
            val secondaryStart = TextEdits.offsetOf(target.text, secondaryRange.start)
            val keywordStart = TextEdits.offsetOf(target.text, secondary.location.range.start)
            if (secondary.location.path != type.location.path || keywordStart < secondaryStart ||
                spelling(target.text, secondary.location.range) != "constructor" ||
                !CONSTRUCTOR_VISIBILITY_PREFIX.matches(target.text.substring(secondaryStart, keywordStart))
            ) unsupported()
        }
    }

    private fun spelling(text: String, range: SourceRange): String =
        text.substring(TextEdits.offsetOf(text, range.start), TextEdits.offsetOf(text, range.end))

    private fun requireNewCallableDescriptor(
        target: Target,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        descriptor: String,
        constructorConflictCode: String = "kotlin.changeSignatureConstructorConflict",
    ) {
        if (target.constructorType == null && !target.requiresOverloadProof) return
        val declaration = compiler.declarations.getValue(target.function.id)
        if (compiler.declarations.values.any {
                it.id != target.function.id && it.jvmOwner == declaration.jvmOwner &&
                    it.jvmName == declaration.jvmName && it.jvmDescriptor == descriptor
            }) {
            val code = when {
                target.memberFunction -> "kotlin.changeSignatureMemberConflict"
                target.receiverDescriptor.isNotEmpty() -> "kotlin.changeSignatureExtensionConflict"
                target.fixedJvmName != null -> "kotlin.changeSignatureJvmNameConflict"
                target.suspendReturnType != null -> "kotlin.changeSignatureSuspendConflict"
                else -> constructorConflictCode
            }
            refuse(code, "An overload of '${target.function.name}' already has JVM descriptor $descriptor")
        }
    }

    fun previewAddition(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        name: String,
        argument: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate> = KotlinSavedLocalInitializerAuthority(
        context, path, toolchain, cancellation,
    ).withPreviewEvidence { authority, analyze ->
        requireKotlinFile(path)
        val saved = context.snapshot
        if (!Regex(NAME).matches(name) || name.length > 63 || name.all { it == '_' }) {
            refuse("kotlin.addIntParameterNameInvalid", "Choose a plain Kotlin parameter name")
        }
        val before = analyze(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, allowConstructor = true, allowParameterless = true)
        verifyPrivateConstructor(target, compiler)
        if (target.parameters.size >= MAX_REORDER_PARAMETERS) {
            refuse("kotlin.addIntParameterTargetUnsupported", "The function already declares sixteen parameters")
        }
        val beforeDeclaration = compiler.declarations.getValue(target.function.id)
        val addedDescriptor = target.jvmDescriptor(target.parameters.map { JVM_BY_TYPE.getValue(it.type) } + "I", beforeDeclaration.jvmDescriptor)
        requireNewCallableDescriptor(target, compiler, addedDescriptor)
        if (nameToken(name).containsMatchIn(target.text)) {
            refuse("kotlin.addIntParameterNameConflict", "The new parameter name already occurs in the selected file")
        }
        // A parameterless private top-level function can only be referenced from its own file.
        val privateFileScope = target.parameters.isEmpty() && target.fixedJvmName == null
        val beforeCalls = orderedCalls(saved, target, compiler, cancellation, privateFileScope = privateFileScope)
        if (beforeCalls.isEmpty()) referenceUnavailable()
        val lastParameter = target.parameters.lastOrNull()
        val declarationInsertion = if (lastParameter == null) {
            Insertion(TextEdits.offsetOf(target.text, target.parameterList.start) + 1, "$name: Int")
        } else {
            Insertion(lastParameter.chunk.last + 1, ", $name: Int")
        }
        val insertions = listOf(declarationInsertion) +
            beforeCalls.map { (callee, arguments) ->
                val positional = arguments.size == target.parameters.size && arguments.all { it.label == null }
                val newArgument = if (positional) argument.toString() else "$name = $argument"
                val last = arguments.lastOrNull()
                if (last != null) {
                    Insertion(TextEdits.offsetOf(target.text, last.expression.range.end), ", $newArgument")
                } else {
                    val calleeEnd = TextEdits.offsetOf(target.text, callee.range.end)
                    val opening = CALL_OPENING.matchAt(target.text, calleeEnd) ?: referenceUnavailable()
                    Insertion(opening.range.last + 1, newArgument)
                }
            }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, insertions.map {
            val range = TextEdits.rangeForOffset(target.text, it.offset, 0)
            TextEdit(range, it.text)
        })))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = analyze(staged) ?: evidenceUnavailable()
        val transformed = after.value ?: evidenceUnavailable()
        val projection = InsertionProjection(path, target.text, staged.files.single { it.path == path }.content, insertions)
        val stagedCursor = projection.location(target.function.location).range.start
        val stagedTarget = resolveTarget(staged, path, stagedCursor, transformed, target.parameters.size + 1,
            setOf(addedDescriptor), allowConstructor = target.constructorType != null)
        verifyPrivateConstructor(stagedTarget, transformed)
        val added = stagedTarget.parameters.last().symbol
        val retained = stagedTarget.parameters.dropLast(1)
        val stagedCalls = orderedCalls(staged, stagedTarget, transformed, cancellation, privateFileScope = privateFileScope)
        val expectedCalls = beforeCalls.map { (callee, arguments) ->
            projection.location(callee) to arguments.map {
                it.copy(expression = projection.location(it.expression), label = it.label?.let(projection::location))
            }
        }.toMap()
        val argumentBindingsPreserved = stagedCalls.size == expectedCalls.size && stagedCalls.all { (callee, arguments) ->
            val newArgument = arguments.lastOrNull() ?: return@all false
            val range = newArgument.expression.range
            val start = TextEdits.offsetOf(stagedTarget.text, range.start)
            val end = TextEdits.offsetOf(stagedTarget.text, range.end)
            newArgument.name == name && projection.inserted(newArgument.expression) &&
                stagedTarget.text.substring(start, end) == argument.toString() &&
                arguments.dropLast(1) == expectedCalls[callee]
        }
        val afterDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        val identities = target.parameters.zip(retained).associate { (old, new) -> old.symbol.id to new.symbol.id } +
            (target.function.id to stagedTarget.function.id)
        if (!after.sameClasspath(before) || beforeDeclaration.jvmOwner != afterDeclaration.jvmOwner ||
            beforeDeclaration.jvmName != afterDeclaration.jvmName || added.name != name ||
            stagedTarget.parameters.last().defaultValue != null ||
            target.parameters.map { it.symbol.name to it.defaultValue } != retained.map { it.symbol.name to it.defaultValue } ||
            !argumentBindingsPreserved || !preservesInsertionBindings(compiler, transformed, projection, identities, added.id)
        ) refuse("kotlin.addIntParameterBindingChanged", "K2 could not prove every existing argument and reference survives the new parameter")

        val (lease, gate) = authority.authorize(ADD_OPERATION, ADD_LEASE_KIND, ADD_TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) &&
                it.parameterReorderCalls == compiler.parameterReorderCalls },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) &&
                it.parameterReorderCalls == transformed.parameterReorderCalls },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
            reuseTestMainImage = true,
        )
        PatchPlan(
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
    ): Pair<PatchPlan, DiagnosticsGate> = KotlinSavedLocalInitializerAuthority(
        context, path, toolchain, cancellation,
    ).withPreviewEvidence { authority, analyze ->
        requireKotlinFile(path)
        val saved = context.snapshot
        val before = analyze(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, allowConstructor = true)
        verifyPrivateConstructor(target, compiler)
        val removesLastParameter = target.parameters.size == 1
        if (removesLastParameter && (target.constructorType != null || target.requiresOverloadProof)) unsupported()
        val removedIndex = target.parameters.indexOfFirst { it.symbol.name == name }
        if (removedIndex < 0) {
            refuse("kotlin.removeIntParameterNameUnknown", "Choose one of the declared parameter names")
        }
        val removedParameter = target.parameters[removedIndex]
        if (removedParameter.property != null) {
            refuse("kotlin.removeIntParameterPropertyUnsupported",
                "Removing a primary constructor property also removes its field and accessors")
        }
        val removed = removedParameter.symbol
        val retained = target.parameters.filterIndexed { index, _ -> index != removedIndex }
        val declaration = compiler.declarations.getValue(target.function.id)
        val retainedDescriptor = target.jvmDescriptor(retained.map { JVM_BY_TYPE.getValue(it.type) }, declaration.jvmDescriptor)
        requireNewCallableDescriptor(target, compiler, retainedDescriptor)
        val body = target.constructorType?.let { type ->
            val ownerRange = compiler.declarations[type.id]?.declarationRange ?: evidenceUnavailable()
            SourceRange(target.parameterList.end, ownerRange.end)
        } ?: declaration.bodyRange ?: evidenceUnavailable()
        if (compiler.usages.any { it.targetId == removed.id && it.location.path == path && it.location.range.within(body) }) {
            refuse("kotlin.removeIntParameterUsedInBody", "The selected parameter is still used by the declaration")
        }
        val beforeCalls = orderedCalls(saved, target, compiler, cancellation, privateFileScope = removesLastParameter)
        if (beforeCalls.isEmpty()) referenceUnavailable()
        if (beforeCalls.keys.any { it.range.within(target.parameterList) }) referenceUnavailable()
        val removedDefault = removedParameter.defaultRange
        if (removedDefault != null && !removedParameter.nonThrowingDefault && beforeCalls.values.any { args -> args.none { it.name == name } }) {
            refuse("kotlin.removeIntParameterDefaultEvaluationUnproven",
                "Removing this parameter would discard the evaluation of a default expression")
        }
        val discarded = mutableSetOf<SourceLocation>()
        val argumentDeletions = beforeCalls.mapNotNull { (callee, arguments) ->
            val index = arguments.indexOfFirst { it.name == name }
            if (index < 0) return@mapNotNull null
            val argument = arguments[index]
            if (compiler.parameterReorderCalls[callee]?.arguments?.getOrNull(index)?.discardable != true) refuse(
                "kotlin.removeIntParameterEvaluationOrderUnproven", "Argument evaluation is not proven side-effect free",
            )
            discarded += argument.expression
            val ranges = arguments.map { argument ->
                val start = TextEdits.offsetOf(target.text, (argument.label ?: argument.expression).range.start)
                val end = TextEdits.offsetOf(target.text, argument.expression.range.end)
                start until end
            }
            removedItemRange(target.text, ranges, index)
        }
        val parameterDeletion = removedItemRange(target.text, target.parameters.map(ParameterSite::chunk), removedIndex)
        val deletions = (argumentDeletions + listOf(parameterDeletion)).sortedBy(IntRange::first)
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, deletions.map {
            TextEdit(TextEdits.rangeForOffset(target.text, it.first, it.count()), "")
        })))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = analyze(staged) ?: evidenceUnavailable()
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
        val stagedTarget = resolveTarget(staged, path, stagedCursor, transformed, retained.size,
            setOf(retainedDescriptor), allowConstructor = target.constructorType != null,
            allowParameterless = removesLastParameter)
        verifyPrivateConstructor(stagedTarget, transformed)
        val stagedDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        val expectedCalls = beforeCalls.mapValues { (_, arguments) -> arguments.filter { it.name != name } }
        val stagedCalls = orderedCalls(staged, stagedTarget, transformed, cancellation, privateFileScope = removesLastParameter)
        val actualCalls = stagedCalls.map { (callee, arguments) ->
            projection.location(callee) to arguments.map {
                it.copy(expression = projection.location(it.expression), label = it.label?.let(projection::location))
            }
        }.toMap()
        val identities = stagedTarget.parameters.zip(retained).associate { (new, old) -> new.symbol.id to old.symbol.id } +
            (stagedTarget.function.id to target.function.id)
        if (!after.sameClasspath(before) || declaration.jvmOwner != stagedDeclaration.jvmOwner ||
            declaration.jvmName != stagedDeclaration.jvmName ||
            stagedTarget.parameters.map { it.symbol.name to it.defaultValue } != retained.map { it.symbol.name to it.defaultValue } ||
            expectedCalls != actualCalls ||
            !preservesInsertionBindings(transformed, compiler, projection, identities, removed.id, discarded,
                removedDefault?.let { SourceLocation(path, it) },
                SourceLocation(path, TextEdits.rangeForOffset(target.text, removedParameter.typeToken.first, removedParameter.typeToken.count())))
        ) refuse("kotlin.removeIntParameterBindingChanged", "K2 could not prove all retained arguments and references are unchanged")

        val (lease, gate) = authority.authorize(REMOVE_OPERATION, REMOVE_LEASE_KIND, REMOVE_TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) &&
                it.parameterReorderCalls == compiler.parameterReorderCalls },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) &&
                it.parameterReorderCalls == transformed.parameterReorderCalls },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
            reuseTestMainImage = true,
        )
        PatchPlan(
            operation = REMOVE_OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Remove unused ${removedParameter.type} parameter '$name' from '${target.function.name}'.",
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
        includeJavaCallers: Boolean = false,
    ): Pair<PatchPlan, DiagnosticsGate> = KotlinSavedLocalInitializerAuthority(
        context, path, toolchain, cancellation, captureJavaBindings = includeJavaCallers,
    ).withPreviewEvidence { authority, analyze ->
        requireKotlinFile(path)
        val saved = context.snapshot
        val before = analyze(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, allowConstructor = true)
        val index = target.parameters.indexOfFirst { it.symbol.name == name }
        if (index < 0) refuse("kotlin.changeIntToLongParameterNameUnknown", "Choose a declared parameter name")
        val parameter = target.parameters[index]
        val declaration = compiler.declarations.getValue(target.function.id)
        if (parameter.type != "Int") {
            refuse("kotlin.changeIntToLongParameterTargetUnsupported", "Choose an Int parameter")
        }
        val returnDescriptor = declaration.jvmDescriptor.substringAfter(')')
        val descriptor = target.jvmDescriptor(target.parameters.mapIndexed { ordinal, site ->
            if (ordinal == index) "J" else JVM_BY_TYPE.getValue(site.type)
        }, declaration.jvmDescriptor)
        requireNewCallableDescriptor(target, compiler, descriptor, "kotlin.changeIntToLongParameterSignatureConflict")
        val resultType = target.suspendReturnType ?: if (returnDescriptor == "V") "Unit" else TYPE_BY_JVM.getValue(returnDescriptor)
        val javaPlan = if (includeJavaCallers && target.constructorType != null) {
            KotlinSavedConstructorJavaCallers.plan(saved, before, path, target.function.name,
                declaration.jvmOwner, declaration.jvmDescriptor, index, parameter.property != null)
        } else null
        val javaFiles = javaPlan?.files.orEmpty()
        val beforeCalls = orderedCalls(saved, target, compiler, cancellation,
            allowImmediateConstructorReferences = true, verifiedJavaFiles = javaFiles)
        if (beforeCalls.isEmpty() && javaPlan == null) referenceUnavailable()
        val namedLabels = beforeCalls.values.flatten().mapNotNull(OrderedArgument::label).toSet()
        val body = target.constructorType?.let { type ->
            val end = declaration.declarationRange?.end?.takeIf { it >= target.parameterList.end }
                ?: compiler.declarations.getValue(type.id).declarationRange?.end ?: evidenceUnavailable()
            val reads = wideningReads(target, parameter.symbol, compiler,
                SourceRange(target.parameterList.end, end), namedLabels)
            WideningBody(reads, emptyList(), emptySet())
        } ?: wideningBody(target, parameter.symbol, compiler, declaration.bodyRange, resultType, namedLabels)
        fun longConversion(range: SourceRange): Pair<WideningEdit, WideningEdit> {
            val start = TextEdits.offsetOf(target.text, range.start)
            val end = TextEdits.offsetOf(target.text, range.end)
            return WideningEdit(start, 0, "(") to WideningEdit(end, 0, ").toLong()")
        }
        val typeChange = WideningEdit(parameter.typeToken.first, parameter.typeToken.count(), "Long")
        val defaultSuffix = parameter.literalDefault?.let { WideningEdit(parameter.chunk.last + 1, 0, "L") }
        val defaultConversion = parameter.defaultRange?.takeIf { defaultSuffix == null }?.let(::longConversion)
        val dependentDefaultReads = target.parameters.flatMap { other ->
            val range = other.defaultRange
            if (other === parameter || range == null) emptyList()
            else wideningReads(target, parameter.symbol, compiler, range, namedLabels)
        }
        val propertyAccesses = parameter.property?.let { property ->
            compiler.usages.filter { it.targetId == property.id }.onEach {
                if (it.location.path != path || (it.constructorPropertyOperand == null && it.constructorPropertyUpdate == null)) {
                    refuse("kotlin.changeIntToLongParameterPropertyAccessUnsupported",
                        "K2 could not prove the property read, assignment or built-in Int update")
                }
            }
        }.orEmpty()
        val propertyReads = propertyAccesses.filter { it.propertyAccess in setOf(null, KotlinCompilerPropertyAccess.READ) }.map {
            val range = checkNotNull(it.constructorPropertyOperand)
            TextEdits.offsetOf(target.text, range.start) to TextEdits.offsetOf(target.text, range.end)
        }
        val checkedRanges = (dependentDefaultReads + body.checkedReads).map { it to it + name.length } + propertyReads
        val checkedStarts = checkedRanges.associate { (start, _) -> start to WideningEdit(start, 0, "java.lang.Math.toIntExact(") }
        val checkedEnds = checkedRanges.associate { (_, end) -> end to WideningEdit(end, 0, ")") }
        if (checkedStarts.size != checkedRanges.size || checkedEnds.size != checkedRanges.size) evidenceUnavailable()
        val checkedConversions = checkedStarts.values
        val directLongReads = body.directLongReads.map {
            WideningEdit(it + name.length, ".toLong()".length, "")
        }
        val callerEdits = beforeCalls.values.flatten().filter { it.name == name }.associate { argument ->
            argument.expression to longConversion(argument.expression.range)
        }
        val propertyWrites = propertyAccesses.filter { it.propertyAccess == KotlinCompilerPropertyAccess.WRITE }
            .map { longConversion(checkNotNull(it.constructorPropertyOperand)) }
        val conversions = callerEdits.values + listOfNotNull(defaultConversion) + propertyWrites
        val updates = planPropertyUpdates(target.text, name, propertyAccesses)
        val assignments = updates.filter { it.expressionStart == null }
        val unary = updates.filter { it.expressionStart != null }
        // A recursive operand can start or end at a checked read. At a shared
        // offset the call-site wrapper encloses the conversion inside the body.
        val changes = (listOfNotNull(typeChange, defaultSuffix) + conversions.map { it.first } +
            assignments.flatMap(PropertyUpdateEdit::prefixEdits) + unary.flatMap(PropertyUpdateEdit::prefixEdits) +
            checkedConversions + checkedEnds.values + directLongReads + unary.map(PropertyUpdateEdit::end) +
            conversions.map { it.second } + assignments.map(PropertyUpdateEdit::end))
            .sortedBy(WideningEdit::offset)
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, changes.groupBy(WideningEdit::offset).map { (offset, parts) ->
            val length = parts.singleOrNull { it.length != 0 }?.length
                ?: if (parts.all { it.length == 0 }) 0 else evidenceUnavailable()
            TextEdit(TextEdits.rangeForOffset(target.text, offset, length), parts.joinToString("") { it.text })
        })) + javaPlan?.edits.orEmpty())
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = analyze(staged) ?: evidenceUnavailable()
        val transformed = after.value ?: evidenceUnavailable()
        val stagedText = staged.files.single { it.path == path }.content
        val projection = WideningProjection(path, target.text, stagedText, changes)
        val stagedCursor = projection.location(target.function.location).range.start
        val stagedTarget = resolveTarget(staged, path, stagedCursor, transformed, target.parameters.size,
            setOf(descriptor), allowConstructor = true)
        val stagedDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        val propertyIds = if (parameter.property != null) {
            val stagedProperty = stagedTarget.parameters[index].property ?: evidenceUnavailable()
            mapOf(parameter.property.id to stagedProperty.id)
        } else emptyMap()
        val updateBindings = if (updates.isEmpty()) PropertyUpdateBindings() else
            verifyPropertyUpdates(updates, checkNotNull(parameter.property), propertyIds, compiler, transformed, projection)
        val unaryStarts = unary.associate {
            it.update.range.start to projection.generated(checkNotNull(it.expressionStart), "when").range.start
        }
        val unaryEnds = unary.associate {
            it.update.range.end to projection.generated(it.end, "}", it.end.text.lastIndex).range.end
        }
        val identities = target.parameters.zip(stagedTarget.parameters).associate { (old, new) -> old.symbol.id to new.symbol.id } +
            (target.function.id to stagedTarget.function.id) + propertyIds + updateBindings.localIds
        val expectedCalls = beforeCalls.map { (callee, arguments) ->
            projection.location(callee) to arguments.map { argument ->
                val edits = callerEdits[argument.expression]
                val expression = if (edits == null) {
                    val originalRange = argument.expression.range
                    val projected = projection.argument(argument.expression, checkedStarts, checkedEnds)
                    SourceLocation(projected.path, SourceRange(
                        unaryStarts[originalRange.start] ?: projected.range.start,
                        unaryEnds[originalRange.end] ?: projected.range.end,
                    ))
                } else {
                    val start = projection.generated(edits.first, "(").range.start
                    val end = projection.generated(edits.second, ").toLong()").range.end
                    SourceLocation(path, SourceRange(start, end))
                }
                argument.copy(expression = expression, label = argument.label?.let(projection::location))
            }
        }.toMap()
        val actualCalls = orderedCalls(staged, stagedTarget, transformed, cancellation,
            allowImmediateConstructorReferences = true, verifiedJavaFiles = javaFiles)
        val javaReview = javaPlan?.let {
            it.verify(staged, descriptor, before, after) ?: refuse("kotlin.changeIntToLongParameterBindingChanged",
                "JDT could not prove the widened Java constructions and retained bindings")
        }
        val originalInvocations = immediateConstructorInvocations(target, declaration.jvmOwner, declaration.jvmDescriptor, compiler)
        val migratedInvocations = originalInvocations.map { invocation ->
            invocation.copy(location = projection.location(invocation.location),
                jvmDescriptor = descriptor.dropLast(1) + invocation.jvmDescriptor.substringAfter(')'))
        }
        // K2 may represent the sign of a decimal default as a unary call or fold it into the literal.
        // Match only the built-in operator at the exact sign of the verified default.
        val defaultSign = parameter.literalDefault?.takeIf { it.startsWith("-") }?.let {
            val start = parameter.chunk.last + 1 - it.length
            SourceLocation(path, TextEdits.rangeForOffset(target.text, start, 1))
        }
        val oldDefaultSign = defaultSign?.let {
            KotlinCompilerExternalCallableUsage("kotlin.Int", "unaryMinus", it, "()I")
        }
        val newDefaultSign = defaultSign?.let {
            KotlinCompilerExternalCallableUsage("kotlin.Long", "unaryMinus", projection.location(it), "()J")
        }?.takeIf { it in transformed.externalCallableUsages }
        val addedCallables = listOfNotNull(newDefaultSign).toSet() + conversions.map { (_, end) ->
            KotlinCompilerExternalCallableUsage("kotlin.Int", "toLong", projection.generated(end, "toLong"), "()J")
        }.toSet() + checkedConversions.map {
            KotlinCompilerExternalCallableUsage("java.lang.Math", "toIntExact", projection.generated(it, "toIntExact"), "(J)I")
        } + updateBindings.callables + migratedInvocations
        val addedTypes = setOf(KotlinCompilerExternalTypeUsage("kotlin.Long", projection.generated(typeChange, "Long"))) +
            checkedConversions.map { KotlinCompilerExternalTypeUsage("java.lang.Math", projection.generated(it, "Math")) } +
            updateBindings.types
        val oldTypeRange = TextEdits.rangeForOffset(target.text, parameter.typeToken.first, parameter.typeToken.count())
        val typeBefore = KotlinCompilerExternalTypeUsage("kotlin.Int", SourceLocation(path, oldTypeRange))
        val expectedDefaults = target.parameters.map { original ->
            original.symbol.name to original.defaultRange?.let { range ->
                projection.editedExpression(range)
            }
        }
        if ((javaReview == null && !after.sameClasspath(before)) || declaration.jvmOwner != stagedDeclaration.jvmOwner ||
            declaration.jvmName != stagedDeclaration.jvmName ||
            expectedDefaults != stagedTarget.parameters.map { it.symbol.name to it.defaultValue } ||
            expectedCalls != actualCalls ||
            !preservesWideningBindings(compiler, transformed, projection, identities, typeBefore,
                body.conversions + listOfNotNull(oldDefaultSign) + updateBindings.replacedCallables + originalInvocations,
                addedTypes, addedCallables,
                checkedRanges.associate { (start, end) -> end to start }, updateBindings)
        ) {
            refuse("kotlin.changeIntToLongParameterBindingChanged", "K2 could not prove the retained numeric operations and argument bindings")
        }

        val (lease, gate) = authority.authorize(WIDEN_OPERATION, WIDEN_LEASE_KIND, WIDEN_TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) &&
                it.parameterReorderCalls == compiler.parameterReorderCalls },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) &&
                it.parameterReorderCalls == transformed.parameterReorderCalls },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
            verifiedJavaChange = javaReview,
            reuseTestMainImage = true,
        )
        PatchPlan(
            operation = WIDEN_OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Widen parameter '$name' of '${target.function.name}' from Int to Long.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            warnings = if (checkedConversions.isNotEmpty() || updates.isNotEmpty()) listOf(
                "Existing Int expressions use a checked conversion. Reads of new Long arguments outside -2147483648..2147483647 throw ArithmeticException.",
            ) else emptyList(),
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    fun previewReturnChange(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        resultTypeName: String,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        acceptExternalConsumerRisk: Boolean = false,
    ): Pair<PatchPlan, DiagnosticsGate> {
        requireKotlinFile(path)
        try {
            return previewReturnChangeAtOwner(context, path, cursor, resultTypeName, toolchain, cancellation,
                acceptExternalConsumerRisk)
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code !in setOf("kotlin.reorderParametersTargetUnsupported", "kotlin.reorderParametersEvidenceUnavailable"))
                throw failure
            val selection = KotlinDownstreamPublicTypeRename.returnChangeSelection(
                context, SourceLocation(path, SourceRange(cursor, cursor)), toolchain, cancellation,
            ) ?: throw failure
            return previewReturnChangeAtOwner(context, selection.declaration.path, selection.declaration.range.start,
                resultTypeName, toolchain, cancellation, acceptExternalConsumerRisk, selection)
        }
    }

    private fun previewReturnChangeAtOwner(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        resultTypeName: String,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        acceptExternalConsumerRisk: Boolean,
        selection: KotlinDownstreamPublicTypeRename.ReturnChangeSelection? = null,
    ): Pair<PatchPlan, DiagnosticsGate> = KotlinSavedLocalInitializerAuthority(
        context, path, toolchain, cancellation, captureJavaBindings = acceptExternalConsumerRisk,
        captureConsumerKotlin = true,
    ).withPreviewEvidence { authority, analyze ->
        val narrowing = resultTypeName == "Int"
        val originalTypeName = if (narrowing) "Long" else "Int"
        val originalJvmType = if (narrowing) "J" else "I"
        val resultJvmType = if (narrowing) "I" else "J"
        val boxedOriginal = if (narrowing) "Ljava/lang/Long;" else "Ljava/lang/Integer;"
        val boxedResult = if (narrowing) "Ljava/lang/Integer;" else "Ljava/lang/Long;"
        val safeConversion = if (narrowing) "widenedResult.toLong()" else "java.lang.Math.toIntExact(widenedResult)"
        fun unsuitable(): Nothing = refuse(
            "kotlin.changeIntToLongReturnTargetUnsupported",
            "Choose a supported saved Kotlin function with a verified $originalTypeName return type",
        )
        fun bindingChanged(): Nothing = refuse(
            "kotlin.changeIntToLongReturnBindingChanged",
            "K2 could not verify the new result and all retained caller bindings",
        )

        val saved = context.snapshot
        val before = selection?.compilation ?: analyze(saved) ?: evidenceUnavailable()
        val compiler = before.value ?: evidenceUnavailable()
        val target = resolveTarget(saved, path, cursor, compiler, allowParameterless = true,
            forReturnChange = true)
        val declaration = compiler.declarations.getValue(target.function.id)
        val declarationPath = target.function.location.path
        val publicFunction = declaration.visibility == KotlinDeclarationVisibility.PUBLIC
        if (!publicFunction && declaration.visibility != KotlinDeclarationVisibility.PRIVATE ||
            !(declaration.isTopLevelFunction || target.memberFunction) ||
            declaration.hasJvmNameEffect && target.fixedJvmName == null
        ) unsuitable()
        if (publicFunction && !acceptExternalConsumerRisk) {
            refuse("jvm.renameExternalConsumerApprovalRequired",
                "Changing a public Kotlin return type requires approval for external JVM callers")
        }
        fun javaEvidenceUnavailable(): Nothing = refuse("kotlin.changeReturnTypeJavaCallersUnavailable",
            "Complete bindings for the Kotlin and Java callers in the owning production module are required")
        val suspendFunction = declaration.isSuspendFunction
        val nullable = if (suspendFunction) {
            when (target.suspendReturnType) {
                originalTypeName -> false
                "$originalTypeName?" -> true
                else -> unsuitable()
            }
        } else {
            when (declaration.jvmDescriptor.substringAfter(')')) {
                originalJvmType -> false
                boxedOriginal -> true
                else -> unsuitable()
            }
        }
        val nullableSuffix = if (nullable) "?" else ""
        val bodyPrefix = if (narrowing && !nullable) "java.lang.Math.toIntExact(" else "("
        val bodySuffix = when {
            nullable && narrowing -> ")?.let { result -> java.lang.Math.toIntExact(result) }"
            nullable -> ")?.let { result -> result.toLong() }"
            narrowing -> ")"
            else -> ").toLong()"
        }
        val callPrefix = if (narrowing || nullable) "(" else "java.lang.Math.toIntExact("
        val callSuffix = when {
            nullable -> ")?.let { widenedResult -> $safeConversion }"
            narrowing -> ").toLong()"
            else -> ")"
        }
        val body = declaration.bodyRange ?: unsuitable()
        val headerStart = TextEdits.offsetOf(target.text, target.parameterList.end)
        val bodyStart = TextEdits.offsetOf(target.text, body.start)
        val blockBody = target.text.getOrNull(bodyStart) == '{'
        val resultRanges = if (blockBody) declaration.blockReturnValues ?: unsuitable() else listOf(body)
        val typeAnnotation = """\s*:\s*($originalTypeName)"""+ Regex.escape(nullableSuffix)
        val typePattern = Regex(typeAnnotation + if (blockBody) """\s*""" else """\s*=\s*""")
        val header = target.text.substring(headerStart, bodyStart)
        val typeToken = typePattern.matchEntire(header)?.groups?.get(1)
        val resultType = if (typeToken != null) {
            WideningEdit(headerStart + typeToken.range.first, typeToken.value.length, resultTypeName)
        } else {
            if (blockBody || declaration.inferredIntegerReturnType != "$originalTypeName$nullableSuffix" ||
                !Regex("""\s*=\s*""").matches(header)
            ) unsuitable()
            WideningEdit(headerStart, 0, ": $resultTypeName$nullableSuffix")
        }
        val resultEdits = resultRanges.map { range ->
            if (nullable && spelling(target.text, range) == "null") null else
                WideningEdit(TextEdits.offsetOf(target.text, range.start), 0, bodyPrefix) to
                    WideningEdit(TextEdits.offsetOf(target.text, range.end), 0, bodySuffix)
        }
        val convertedResults = resultEdits.filterNotNull()
        // The JVM result for a suspend function travels through the continuation.
        val descriptor = if (suspendFunction) declaration.jvmDescriptor
            else declaration.jvmDescriptor.substringBeforeLast(')') + ")" + if (nullable) boxedResult else resultJvmType
        requireNewCallableDescriptor(target, compiler, descriptor, "kotlin.changeIntToLongReturnSignatureConflict")

        val name = nameToken(target.function.name)
        val downstream = before.downstreamScopes.isNotEmpty()
        if (downstream && (!publicFunction ||
                (target.fixedJvmName != null || suspendFunction) && target.receiverDescriptor.isNotEmpty())) unsuitable()
        val kotlinPaths = if (publicFunction) {
            if (before.testEvidence != null) unsuitable()
            fun owner(source: Path) = saved.owningBuildSourceRoots(source).singleOrNull {
                it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && !it.generated &&
                    it.modelStatus == BuildModelStatus.AVAILABLE
            }
            val declarationOwner = owner(declarationPath) ?: javaEvidenceUnavailable()
            val candidates = saved.trackedFiles.filter { it.languageId == "kotlin" && name.containsMatchIn(it.content) }
            val paths = candidates.map { file ->
                val candidateOwner = owner(file.path) ?: javaEvidenceUnavailable()
                val ownerSourceSet = candidateOwner.module.id == declarationOwner.module.id &&
                    candidateOwner.sourceSet.id == declarationOwner.sourceSet.id
                if (!file.path.toString().endsWith(".kt") ||
                    !ownerSourceSet && file.path !in before.consumerKotlinPaths) javaEvidenceUnavailable()
                file.path
            }.toSet()
            if (path !in paths || declarationPath !in paths || !saved.files.map { it.path }.containsAll(paths))
                javaEvidenceUnavailable()
            paths
        } else setOf(declarationPath)
        val libraryPaths = kotlinPaths - before.consumerKotlinPaths
        fun targetCall(use: KotlinCompilerExternalCallableUsage) =
            use.jvmOwner == declaration.jvmOwner && use.callableName == declaration.jvmName &&
                use.jvmDescriptor == declaration.jvmDescriptor
        fun downstreamCallUnavailable(message: String): Nothing =
            refuse("kotlin.changeReturnTypeDownstreamCallUnavailable", message)
        val downstreamCalls = before.consumerKotlin.flatMap { (consumer, paths) ->
            val selected = consumer.externalCallableUsages.filter(::targetCall)
            val files = kotlinPaths intersect paths
            val references = consumer.callableReferences ?: evidenceUnavailable()
            if (references.any {
                    it.binaryFunction?.let(::targetCall) == true ||
                        it.binaryFunction == null && it.targetId == null && it.location.path in files
                }) downstreamCallUnavailable("A downstream callable reference cannot be adapted to a new result type")
            for (file in saved.files.filter { it.path in files }) {
                val ranges = consumer.symbols?.symbols.orEmpty().map { it.location } + consumer.usages.map { it.location } +
                    consumer.externalCallableUsages.map { it.location } + references.map { it.location }
                val proven = ranges.filter { it.path == file.path }.map { it.range }.toSet()
                val imports = consumer.importDirectives?.get(file.path).orEmpty()
                if (name.findAll(file.content).any { match ->
                        TextEdits.rangeForOffset(file.content, match.range.first, match.value.length) !in proven &&
                            imports.none { match.range.first in it && match.range.last in it }
                    }) downstreamCallUnavailable("A downstream Kotlin use of the target name has no proven binding")
            }
            selected.map { use ->
                val location = use.location
                if (location.path !in files || target.memberFunction != (use.kotlinImportName == null) ||
                    use.kotlinImportHasReceiver != target.receiverDescriptor.isNotEmpty() ||
                    spelling(saved.files.single { it.path == location.path }.content, location.range) != target.function.name)
                    downstreamCallUnavailable("The downstream Kotlin call does not use the target's bound source name and receiver")
                location to (consumer.directExternalCalls[location]
                    ?: downstreamCallUnavailable("The compiler could not prove the downstream Kotlin call range"))
            }
        }.toMap()
        if (selection != null && selection.call !in downstreamCalls)
            downstreamCallUnavailable("The selected call does not belong to the verified Kotlin consumer bindings")
        val jvmName = nameToken(declaration.jvmName)
        val javaPlan = if (publicFunction && saved.trackedFiles.any { it.languageId == "java" && jvmName.containsMatchIn(it.content) }) {
            // A Java call has an explicit continuation. A conversion of its immediate Object result
            // would miss a suspended result delivered later to that continuation.
            if (suspendFunction) javaEvidenceUnavailable()
            KotlinSavedPublicJavaReturnCallers.plan(saved, before, declarationPath, JdtJavaJvmIdentity(
                JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName,
                declaration.jvmDescriptor,
            )) ?: javaEvidenceUnavailable()
        } else null
        val calls = orderedCalls(saved, target, compiler, cancellation, verifiedJavaFiles = javaPlan?.files.orEmpty(),
            privateFileScope = !downstream, verifiedKotlinFiles = libraryPaths)
        val sourceText = saved.files.filter { it.path in kotlinPaths }.associate { it.path to it.content }
        data class CallEdit(val range: SourceRange, val prefix: WideningEdit?, val suffix: WideningEdit, val safeCall: Boolean)
        val wrappers = (calls.keys + downstreamCalls.keys).associateWith { callee ->
            val proof = compiler.parameterReorderCalls[callee]
            val external = downstreamCalls[callee]
            val callEnd = external?.range?.end ?: proof?.end ?: unsuitable()
            val startPosition = external?.range?.start ?: if (target.acceptsQualifiedCalls) {
                proof?.callStart ?: unsuitable()
            } else callee.range.start
            val text = sourceText.getValue(callee.path)
            val start = TextEdits.offsetOf(text, startPosition)
            val end = TextEdits.offsetOf(text, callEnd)
            val range = SourceRange(startPosition, callEnd)
            if (external?.safeCall == true || proof?.safeCall == true) {
                val checkedResult = "?.let { widenedResult -> $safeConversion }"
                CallEdit(range, null, WideningEdit(end, 0, checkedResult), safeCall = true)
            } else {
                CallEdit(range, WideningEdit(start, 0, callPrefix), WideningEdit(end, 0, callSuffix), safeCall = false)
            }
        }
        val byFile = wrappers.entries.groupBy { it.key.path }
        val changes = (byFile.keys + setOf(declarationPath)).associateWith { file ->
            val starts = if (file == declarationPath) listOf(resultType) + convertedResults.map { it.first } else emptyList()
            val ends = if (file == declarationPath) convertedResults.map { it.second } else emptyList()
            // A recursive call may form the whole return expression. Its conversion
            // stays inside the conversion of the surrounding return value.
            (starts + byFile[file].orEmpty().flatMap { listOfNotNull(it.value.prefix, it.value.suffix) } + ends)
                .sortedBy(WideningEdit::offset)
        }
        val kotlinEdits = changes.map { (file, edits) ->
            if (edits.zipWithNext().any { (left, right) -> left.offset + left.length > right.offset }) unsuitable()
            FileEdit.Modify(file, edits.groupBy(WideningEdit::offset).map { (offset, atOffset) ->
                if (atOffset.size > 1 && atOffset.any { it.length != 0 }) unsuitable()
                TextEdit(TextEdits.rangeForOffset(sourceText.getValue(file), offset, atOffset.singleOrNull()?.length ?: 0),
                    atOffset.joinToString("") { it.text })
            })
        }
        val edit = WorkspaceEdit(kotlinEdits + javaPlan?.edits.orEmpty())
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val after = analyze(staged) ?: bindingChanged()
        val transformed = after.value ?: bindingChanged()
        val projections = changes.mapValues { (file, edits) ->
            WideningProjection(file, sourceText.getValue(file), staged.files.single { it.path == file }.content, edits)
        }
        val projection = projections.getValue(declarationPath)
        val stagedCursor = projection.location(target.function.location).range.start
        val stagedTarget = resolveTarget(
            staged, declarationPath, stagedCursor, transformed, target.parameters.size, setOf(descriptor),
            allowParameterless = true, forReturnChange = true,
        )
        val stagedDeclaration = transformed.declarations.getValue(stagedTarget.function.id)
        if (suspendFunction != stagedDeclaration.isSuspendFunction || suspendFunction && stagedTarget.suspendReturnType != "$resultTypeName$nullableSuffix") {
            bindingChanged()
        }
        val identities = target.parameters.zip(stagedTarget.parameters).associate { (old, new) -> old.symbol.id to new.symbol.id } +
            (target.function.id to stagedTarget.function.id)
        val expectedCalls = calls.map { (callee, arguments) ->
            val projected = projections.getValue(callee.path)
            projected.location(callee) to arguments.map { argument ->
                val expression = argument.expression.range
                val nested = byFile[callee.path].orEmpty().map { it.value }
                    .filter { it.range.start >= expression.start && it.range.end <= expression.end }
                val starts = nested.mapNotNull { it.prefix }.associateBy(WideningEdit::offset)
                val ends = nested.map { it.suffix }.associateBy(WideningEdit::offset)
                argument.copy(expression = projected.argument(argument.expression, starts, ends),
                    label = argument.label?.let(projected::location))
            }
        }.toMap()
        val actualCalls = orderedCalls(staged, stagedTarget, transformed, cancellation,
            verifiedJavaFiles = javaPlan?.files.orEmpty(), privateFileScope = !downstream, verifiedKotlinFiles = libraryPaths)
        val javaReview = javaPlan?.let { it.verify(staged, descriptor, before, after) ?: javaEvidenceUnavailable() }
        val callRangesPreserved = wrappers.all { (callee, bounds) ->
            val projected = projections.getValue(callee.path)
            val projectedCallee = projected.location(callee)
            val projectedCall = projected.location(SourceLocation(callee.path, bounds.range)).range
            if (callee in downstreamCalls) {
                val proof = after.consumerKotlin.mapNotNull { it.model.directExternalCalls[projectedCallee] }.singleOrNull()
                return@all proof?.range == projectedCall && proof.safeCall == bounds.safeCall
            }
            val proof = transformed.parameterReorderCalls[projectedCallee] ?: return@all false
            val startPosition = if (target.acceptsQualifiedCalls) proof.callStart else projectedCallee.range.start
            projectedCall.start == startPosition && projectedCall.end == proof.end &&
                proof.safeCall == bounds.safeCall
        }
        val returnsPreserved = !blockBody || stagedDeclaration.blockReturnValues == resultRanges.zip(resultEdits).map { (range, edits) ->
            if (edits == null) projection.location(SourceLocation(declarationPath, range)).range else {
                val (start, end) = edits
                SourceRange(projection.generated(start, bodyPrefix).range.start, projection.generated(end, bodySuffix).range.end)
            }
        }
        val oldType = typeToken?.let {
            KotlinCompilerExternalTypeUsage(
                "kotlin.$originalTypeName",
                SourceLocation(declarationPath, TextEdits.rangeForOffset(target.text, resultType.offset, resultType.length)),
            )
        }
        val checkedConversions = if (narrowing) {
            convertedResults.map { declarationPath to if (nullable) it.second else it.first }
        } else {
            wrappers.map { (callee, call) -> callee.path to if (nullable || call.safeCall) call.suffix else checkNotNull(call.prefix) }
        }
        val nullableConversions = convertedResults.filter { nullable }.map { declarationPath to it.second } +
            wrappers.filterValues { nullable || it.safeCall }.map { (callee, call) -> callee.path to call.suffix }
        val toLongConversions = if (narrowing) wrappers.map { (callee, call) -> callee.path to call.suffix }
            else convertedResults.map { declarationPath to it.second }
        val addedTypes = setOf(KotlinCompilerExternalTypeUsage("kotlin.$resultTypeName",
            projection.generated(resultType, resultTypeName))) +
            checkedConversions.map { (file, conversion) ->
                KotlinCompilerExternalTypeUsage("java.lang.Math", projections.getValue(file).generated(conversion, "Math"))
            }
        val addedCallables = toLongConversions.map { (file, conversion) ->
            KotlinCompilerExternalCallableUsage("kotlin.Int", "toLong", projections.getValue(file).generated(conversion, "toLong"), "()J")
        } + checkedConversions.map { (file, conversion) ->
            KotlinCompilerExternalCallableUsage("java.lang.Math", "toIntExact", projections.getValue(file).generated(conversion, "toIntExact"), "(J)I")
        } + nullableConversions.map { (file, conversion) ->
            KotlinCompilerExternalCallableUsage(
                "kotlin.StandardKt", "let", projections.getValue(file).generated(conversion, "let"),
                "(Ljava/lang/Object;Lkotlin/jvm/functions/Function1;)Ljava/lang/Object;",
                kotlinImportName = "kotlin.let", kotlinImportHasReceiver = true,
            )
        }
        val consumersPreserved = before.downstreamScopes == after.downstreamScopes &&
            before.consumerKotlinPaths == after.consumerKotlinPaths &&
            before.consumerKotlin.size == after.consumerKotlin.size &&
            before.consumerKotlin.zip(after.consumerKotlin).all { (old, new) ->
                val tracked = old.paths
                val original = old.model.copy(externalCallableUsages = old.model.externalCallableUsages.map { use ->
                    if (targetCall(use)) use.copy(jvmDescriptor = descriptor) else use
                })
                old.paths == new.paths && preservesWideningBindings(original, new.model, projection, emptyMap(), null, emptySet(),
                    addedTypes.filter { it.location.path in tracked }.toSet(),
                    addedCallables.filter { it.location.path in tracked }.toSet(),
                    emptyMap(), PropertyUpdateBindings(), projections)
            }
        if (!consumersPreserved || !downstream && javaReview == null && !after.sameClasspath(before) ||
            declaration.jvmOwner != stagedDeclaration.jvmOwner ||
            declaration.jvmName != stagedDeclaration.jvmName || target.fixedJvmName != stagedTarget.fixedJvmName ||
            expectedCalls != actualCalls || !callRangesPreserved || !returnsPreserved ||
            !preservesWideningBindings(compiler, transformed, projection, identities, oldType, emptySet(),
                addedTypes.filterNot { it.location.path in before.consumerKotlinPaths }.toSet(),
                addedCallables.filterNot { it.location.path in before.consumerKotlinPaths }.toSet(),
                emptyMap(), PropertyUpdateBindings(), projections)
        ) bindingChanged()

        val (lease, gate) = authority.authorize(RETURN_OPERATION, RETURN_LEASE_KIND, RETURN_TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, compiler) &&
                it.parameterReorderCalls == compiler.parameterReorderCalls },
            verifiesAfter = { KotlinSavedMethodAuthority.sameCompilerEvidence(it, transformed) &&
                it.parameterReorderCalls == transformed.parameterReorderCalls },
            additionalAttributes = if (before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, compiler.diagnostics.isEmpty())
            } else emptyMap(),
            verifiedJavaChange = javaReview,
            reuseTestMainImage = true,
            verifiesConsumers = if (downstream) { stagedImage, replay ->
                val reviewed = if (stagedImage) after else before
                replay.sameClasspath(reviewed) && replay.consumerKotlinPaths == reviewed.consumerKotlinPaths &&
                    replay.consumerKotlin.size == reviewed.consumerKotlin.size &&
                    replay.consumerKotlin.zip(reviewed.consumerKotlin).all { (observed, expected) ->
                        observed.paths == expected.paths &&
                            KotlinSavedMethodAuthority.sameCompilerEvidence(observed.model, expected.model) &&
                            observed.model.parameterReorderCalls == expected.model.parameterReorderCalls &&
                            observed.model.directExternalCalls == expected.model.directExternalCalls
                    }
            } else null,
        )
        PatchPlan(
            operation = RETURN_OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Change the return type of '${target.function.name}' from $originalTypeName to $resultTypeName.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            warnings = when {
                publicFunction -> listOf(
                    if (suspendFunction) "The public Kotlin result changes. External callers may need to be updated and recompiled."
                    else "The public JVM descriptor changes. External callers may need to be updated and recompiled.",
                    if (narrowing) "The function throws ArithmeticException if a return value is outside the Int range. Existing callers still receive $originalTypeName$nullableSuffix for in-range results."
                    else "Existing callers still receive $originalTypeName$nullableSuffix through a checked conversion. A future result outside the Int range throws ArithmeticException.",
                ) + if (nullable) listOf("A null result stays null.") else emptyList()
                narrowing -> listOf(
                    "The function throws ArithmeticException if a return value is outside the Int range. Existing callers still receive Long for in-range results.",
                )
                calls.isNotEmpty() -> listOf(
                    "Existing callers still receive Int through a checked conversion. A future result outside the Int range throws ArithmeticException.",
                )
                else -> emptyList()
            },
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    private data class GeneratedToken(val edit: WideningEdit, val text: String, val searchFrom: Int = 0)

    private data class GeneratedLocal(
        val name: String,
        val declaration: WideningEdit,
        val reads: List<WideningEdit>,
    )

    private data class PropertyUpdateEdit(
        val originalUsage: SourceLocation,
        val update: KotlinCompilerPropertyUpdate,
        val intMethod: String,
        val intDescriptor: String,
        val intCall: GeneratedToken,
        val getter: GeneratedToken,
        val toLong: GeneratedToken,
        val checkedRead: WideningEdit,
        val locals: List<GeneratedLocal>,
        val prefixEdits: List<WideningEdit>,
        val end: WideningEdit,
        val expressionStart: WideningEdit? = null,
    )

    private fun planPropertyUpdates(
        text: String, propertyName: String, usages: List<KotlinCompilerResolvedUsage>,
    ): List<PropertyUpdateEdit> {
        var receiverIndex = 0
        var valueIndex = 0
        return usages.filter { it.constructorPropertyUpdate != null }.sortedBy { it.location.range.start }.map { usage ->
            val update = checkNotNull(usage.constructorPropertyUpdate)
            fun offset(position: SourcePosition) = TextEdits.offsetOf(text, position)
            val operatorStart = offset(update.operator.start)
            val operatorEnd = offset(update.operator.end)
            val operator = text.substring(operatorStart, operatorEnd)
            val receiverName = update.receiver?.let {
                generateSequence { "refactorReceiver${++receiverIndex}" }.first { name -> !nameToken(name).containsMatchIn(text) }
            }
            // A when subject is evaluated once without introducing a lambda
            // or changing the scope of the original receiver or operand.
            val receiverDeclaration = update.receiver?.let { receiver ->
                WideningEdit(offset(receiver.start), 0, "when (val $receiverName = ")
            }
            val property = if (receiverName == null) propertyName else "$receiverName.$propertyName"
            val getter = "java.lang.Math.toIntExact($property)"
            fun getterToken(edit: WideningEdit): GeneratedToken {
                val argument = edit.text.indexOf("toIntExact(") + "toIntExact(".length
                return GeneratedToken(edit, propertyName, argument + (receiverName?.let { it.length + 1 } ?: 0))
            }
            val receiverEnd = update.receiver?.let { offset(it.end) }
            val receiverClose = if (receiverName == null) "" else " }"
            val operand = update.operand
            if (operand != null) {
                val infix = operator.dropLast(1)
                val intMethod = COMPOUND_INT_OPERATORS[infix] ?: evidenceUnavailable()
                val receiverUse = receiverEnd?.let { WideningEdit(it, 0, ") { else -> { $receiverName") }
                val replacement = WideningEdit(operatorStart, operatorEnd - operatorStart, "= ($getter $infix")
                val right = WideningEdit(offset(operand.start), 0, "(")
                val end = WideningEdit(offset(operand.end), 0, ")).toLong()" + if (receiverName == null) "" else " } }")
                val locals = if (receiverName == null) emptyList() else listOf(GeneratedLocal(receiverName,
                    checkNotNull(receiverDeclaration), listOf(checkNotNull(receiverUse), replacement)))
                PropertyUpdateEdit(usage.location, update, intMethod, "(I)I", GeneratedToken(replacement, infix),
                    getterToken(replacement), GeneratedToken(end, "toLong"), replacement, locals,
                    listOfNotNull(receiverDeclaration, receiverUse, replacement, right), end)
            } else {
                val intMethod = when (operator) {
                    "++" -> "inc"
                    "--" -> "dec"
                    else -> evidenceUnavailable()
                }
                val prefix = update.operator.start == update.range.start
                val valueName = generateSequence { "refactorValue${++valueIndex}" }
                    .first { name -> !nameToken(name).containsMatchIn(text) }
                // Bind the value returned by the original expression. For
                // prefix operators it is also the value passed to the setter.
                val savedValue = if (prefix) "$getter.$intMethod()" else getter
                val writerValue = if (prefix) valueName else "$valueName.$intMethod()"
                val valueDeclaration = WideningEdit(receiverEnd ?: offset(usage.location.range.start), 0,
                    (if (receiverName == null) "" else ") { else -> ") +
                        "when (val $valueName = $savedValue) { else -> { " + receiverName.orEmpty())
                val end = WideningEdit(if (prefix) offset(update.range.end) else operatorStart,
                    if (prefix) 0 else operatorEnd - operatorStart, " = $writerValue.toLong(); $valueName } }$receiverClose")
                val remover = if (prefix) WideningEdit(operatorStart, operatorEnd - operatorStart, "") else null
                val receiverLocal = if (receiverName == null) emptyList() else listOf(GeneratedLocal(receiverName,
                    checkNotNull(receiverDeclaration), listOf(valueDeclaration, valueDeclaration)))
                val valueLocal = GeneratedLocal(valueName, valueDeclaration, listOf(end, end))
                PropertyUpdateEdit(usage.location, update, intMethod, "()I",
                    GeneratedToken(if (prefix) valueDeclaration else end, intMethod,
                        (if (prefix) valueDeclaration else end).text.lastIndexOf(".$intMethod()") + 1),
                    getterToken(valueDeclaration), GeneratedToken(end, "toLong"), valueDeclaration, receiverLocal + valueLocal,
                    listOfNotNull(remover, receiverDeclaration, valueDeclaration), end, receiverDeclaration ?: valueDeclaration)
            }
        }
    }

    private data class PropertyUpdateBindings(
        val writerLocations: Set<SourceLocation> = emptySet(),
        val symbols: Set<Symbol> = emptySet(),
        val usages: Set<KotlinCompilerResolvedUsage> = emptySet(),
        val localIds: Map<SymbolId, SymbolId> = emptyMap(),
        val callables: Set<KotlinCompilerExternalCallableUsage> = emptySet(),
        val replacedCallables: Set<KotlinCompilerExternalCallableUsage> = emptySet(),
        val types: Set<KotlinCompilerExternalTypeUsage> = emptySet(),
    )

    private fun verifyPropertyUpdates(
        changes: List<PropertyUpdateEdit>,
        property: Symbol,
        propertyIds: Map<SymbolId, SymbolId>,
        before: KotlinCompilerDiagnosticsResult.Available,
        after: KotlinCompilerDiagnosticsResult.Available,
        projection: WideningProjection,
    ): PropertyUpdateBindings {
        val propertyId = propertyIds.getValue(property.id)
        val locals = after.symbols?.symbols.orEmpty().filter { it.kind == Symbol.Kind.VARIABLE }.associateBy(Symbol::location)
        val localIds = before.symbols?.symbols.orEmpty().filter { it.kind == Symbol.Kind.VARIABLE }.associate { local ->
            val moved = locals[projection.location(local.location)]?.takeIf { it.name == local.name } ?: evidenceUnavailable()
            local.id to moved.id
        }
        val addedSymbols = mutableSetOf<Symbol>()
        val addedUsages = mutableSetOf<KotlinCompilerResolvedUsage>()
        val addedCalls = mutableSetOf<KotlinCompilerExternalCallableUsage>()
        val removedCalls = mutableSetOf<KotlinCompilerExternalCallableUsage>()
        val addedTypes = mutableSetOf<KotlinCompilerExternalTypeUsage>()
        fun location(token: GeneratedToken) = projection.generated(token.edit, token.text, token.searchFrom)
        for (change in changes) {
            addedUsages += KotlinCompilerResolvedUsage(propertyId, location(change.getter), KotlinCompilerPropertyAccess.READ)
            for (local in change.locals) {
                val declared = projection.generated(local.declaration, local.name)
                val observed = locals[declared]?.takeIf { it.name == local.name } ?: evidenceUnavailable()
                addedSymbols += observed
                val previouslyReadAt = mutableMapOf<WideningEdit, Int>()
                for (edit in local.reads) {
                    val from = previouslyReadAt.getOrDefault(edit, 0)
                    val start = edit.text.indexOf(local.name, from)
                    if (start < 0) evidenceUnavailable()
                    previouslyReadAt[edit] = start + local.name.length
                    addedUsages += KotlinCompilerResolvedUsage(observed.id, projection.generated(edit, local.name, start))
                }
            }
            val path = change.originalUsage.path
            removedCalls += before.externalCallableUsages.filter {
                it.jvmOwner == "kotlin.Int" && it.callableName == change.intMethod && it.jvmDescriptor == change.intDescriptor &&
                    it.location.path == path && it.location.range in setOf(change.update.range, change.update.operator)
            }
            addedCalls += KotlinCompilerExternalCallableUsage("kotlin.Int", change.intMethod,
                location(change.intCall), change.intDescriptor)
            addedCalls += KotlinCompilerExternalCallableUsage("kotlin.Int", "toLong", location(change.toLong), "()J")
            addedCalls += KotlinCompilerExternalCallableUsage("java.lang.Math", "toIntExact",
                projection.generated(change.checkedRead, "toIntExact"), "(J)I")
            addedTypes += KotlinCompilerExternalTypeUsage("java.lang.Math", projection.generated(change.checkedRead, "Math"))
        }
        return PropertyUpdateBindings(changes.map { it.originalUsage }.toSet(), addedSymbols, addedUsages,
            localIds, addedCalls, removedCalls, addedTypes)
    }

    private data class WideningBody(
        val checkedReads: List<Int>,
        val directLongReads: List<Int>,
        val conversions: Set<KotlinCompilerExternalCallableUsage>,
    )

    private fun wideningBody(
        target: Target,
        parameter: Symbol,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        range: SourceRange?,
        returnType: String,
        namedLabels: Set<SourceLocation>,
    ): WideningBody {
        fun unsupportedBody(): Nothing = refuse(
            "kotlin.changeIntToLongParameterBodyUnsupported",
            "Widening requires a verified expression or block body and a supported return type.",
        )
        if (range == null) unsupportedBody()
        val file = target.function.location.path
        val text = target.text
        val bodyStart = TextEdits.offsetOf(text, range.start)
        val bodyEnd = TextEdits.offsetOf(text, range.end)
        val parameterEnd = TextEdits.offsetOf(text, target.parameterList.end)
        val header = text.substring(parameterEnd, bodyStart).trim()
        val explicitReturnType = Regex(":[ \t]*$returnType")
        val expression = header.endsWith("=") && explicitReturnType.matches(header.dropLast(1).trimEnd())
        val block = text.getOrNull(bodyStart) == '{' && text.getOrNull(bodyEnd - 1) == '}' &&
            (explicitReturnType.matches(header) || returnType == "Unit" && header.isEmpty())
        if (!expression && !block) unsupportedBody()
        val reads = wideningReads(target, parameter, compiler, range, namedLabels)
        if (returnType != "Long") return WideningBody(reads, emptyList(), emptySet())
        val conversions = reads.mapNotNull { offset ->
            val end = offset + parameter.name.length
            if (!text.startsWith(".toLong()", end)) return@mapNotNull null
            val call = SourceLocation(file, TextEdits.rangeForOffset(text, end + 1, "toLong".length))
            val conversion = KotlinCompilerExternalCallableUsage("kotlin.Int", "toLong", call, "()J")
            (offset to conversion).takeIf { conversion in compiler.externalCallableUsages }
        }.toMap()
        return WideningBody(reads.filterNot(conversions::containsKey), conversions.keys.toList(), conversions.values.toSet())
    }

    private fun wideningReads(
        target: Target,
        parameter: Symbol,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        range: SourceRange,
        namedLabels: Set<SourceLocation> = emptySet(),
    ): List<Int> {
        val file = target.function.location.path
        val text = target.text
        val reads = compiler.usages.filter {
            it.targetId == parameter.id && it.location.path == file && it.location !in namedLabels &&
                it.location.range.start >= range.start && it.location.range.end <= range.end
        }
        return reads.map { usage ->
            val start = TextEdits.offsetOf(text, usage.location.range.start)
            val end = TextEdits.offsetOf(text, usage.location.range.end)
            if (text.substring(start, end) != parameter.name) {
                refuse("kotlin.changeIntToLongParameterBodyUnsupported", "K2 could not identify an exact read of the parameter")
            }
            start
        }.distinct()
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

        fun editedExpression(range: SourceRange): String {
            val start = TextEdits.offsetOf(before, range.start)
            val end = TextEdits.offsetOf(before, range.end)
            val projectedStart = start + changes.filter { it.offset < start && it.offset + it.length <= start }
                .sumOf(WideningEdit::delta)
            val projectedEnd = end + changes.filter { it.offset + it.length <= end }.sumOf(WideningEdit::delta)
            return after.substring(projectedStart, projectedEnd)
        }

        fun argument(
            location: SourceLocation,
            checkedStarts: Map<Int, WideningEdit>,
            checkedEnds: Map<Int, WideningEdit>,
        ): SourceLocation {
            val projected = location(location)
            val start = TextEdits.offsetOf(before, location.range.start)
            val end = TextEdits.offsetOf(before, location.range.end)
            val startEdit = checkedStarts[start]
            val endEdit = checkedEnds[end]
            return SourceLocation(location.path, SourceRange(
                startEdit?.let { generated(it, it.text).range.start } ?: projected.range.start,
                endEdit?.let { generated(it, it.text).range.end } ?: projected.range.end,
            ))
        }

        fun enclosingCheckedRead(location: SourceLocation, readStartByEnd: Map<Int, Int>): SourceLocation? {
            if (location.path != file) return null
            val start = TextEdits.offsetOf(before, location.range.start)
            val end = TextEdits.offsetOf(before, location.range.end)
            val readStart = readStartByEnd[end] ?: return null
            if (start >= readStart) return null
            val projected = location(location)
            val projectedStart = TextEdits.offsetOf(after, projected.range.start)
            val projectedEnd = TextEdits.offsetOf(after, projected.range.end)
            if (after.getOrNull(projectedEnd) != ')') return null
            return SourceLocation(file, TextEdits.rangeForOffset(after, projectedStart, projectedEnd - projectedStart + 1))
        }

        fun generated(edit: WideningEdit, token: String, from: Int = 0): SourceLocation {
            val tokenOffset = edit.text.indexOf(token, from)
            if (tokenOffset < 0) evidenceUnavailable()
            val start = edit.offset + changes.takeWhile { it !== edit }.sumOf(WideningEdit::delta) + tokenOffset
            return SourceLocation(file, TextEdits.rangeForOffset(after, start, token.length))
        }
    }

    // Inline Method records expression ranges and parameter ordinals for its own rewrite.
    // Change Signature verifies arguments separately and compares resolved reference bindings here.
    private fun KotlinCompilerResolvedUsage.signatureBinding(
        targetId: SymbolId = this.targetId,
        location: SourceLocation = this.location,
    ): KotlinCompilerResolvedUsage = copy(targetId = targetId, location = location, integerInlineCall = null,
        constructorPropertyOperand = null, constructorPropertyUpdate = null)

    private fun immediateConstructorInvocations(
        target: Target,
        owner: String,
        descriptor: String,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): Set<KotlinCompilerExternalCallableUsage> {
        val arity = target.parameters.size
        val invokeOwners = setOf("kotlin.Function$arity", "kotlin.reflect.KFunction$arity")
        val invokeDescriptor = descriptor.dropLast(1) + "L${owner.replace('.', '/')};"
        return compiler.callableReferences.orEmpty().filter { it.targetId == target.function.id }.map { reference ->
            val proof = compiler.parameterReorderCalls[reference.location] ?: referenceUnavailable()
            compiler.externalCallableUsages.singleOrNull {
                it.location.path == reference.location.path && it.location.range.start < reference.location.range.start &&
                    it.location.range.end == proof.end && it.callableName == "invoke" &&
                    it.jvmOwner in invokeOwners && it.jvmDescriptor == invokeDescriptor
            } ?: referenceUnavailable()
        }.toSet()
    }

    private fun preservesWideningBindings(
        before: KotlinCompilerDiagnosticsResult.Available,
        after: KotlinCompilerDiagnosticsResult.Available,
        projection: WideningProjection,
        identities: Map<SymbolId, SymbolId>,
        oldType: KotlinCompilerExternalTypeUsage?,
        oldConversions: Set<KotlinCompilerExternalCallableUsage>,
        addedTypes: Set<KotlinCompilerExternalTypeUsage>,
        addedCallables: Set<KotlinCompilerExternalCallableUsage>,
        checkedReadStartByEnd: Map<Int, Int>,
        updateBindings: PropertyUpdateBindings,
        projections: Map<Path, WideningProjection> = emptyMap(),
    ): Boolean {
        fun location(site: SourceLocation) = (projections[site.path] ?: projection).location(site)
        fun mapped(id: SymbolId) = identities[id] ?: id
        val symbols = before.symbols?.symbols.orEmpty().map { it.copy(id = mapped(it.id), location = location(it.location)) }
        val usages = before.usages.map {
            val moved = it.signatureBinding(mapped(it.targetId), location(it.location))
            if (it.location in updateBindings.writerLocations && it.constructorPropertyUpdate != null)
                moved.copy(propertyAccess = KotlinCompilerPropertyAccess.WRITE) else moved
        }
        val types = before.externalTypeUsages.filterNot { it == oldType }.map { it.copy(location = location(it.location)) }
        val actualCalls = after.externalCallableUsages.toSet()
        val calls = before.externalCallableUsages.filterNot { it in oldConversions }.map { original ->
            val projected = original.copy(location = location(original.location))
            if (projected in actualCalls) projected else {
                // FIR can report a desugared compound operator on the whole assignment.
                // Its range then includes the closing parenthesis of a wrapped RHS read.
                val enclosing = projection.enclosingCheckedRead(original.location, checkedReadStartByEnd)
                if (enclosing == null) projected else original.copy(location = enclosing)
            }
        }
        return (oldType == null || oldType in before.externalTypeUsages) &&
            (symbols.toSet() + updateBindings.symbols) == after.symbols?.symbols.orEmpty().toSet() &&
            (usages.toSet() + updateBindings.usages) == after.usages.map { it.signatureBinding() }.toSet() &&
            (types.toSet() + addedTypes) == after.externalTypeUsages.toSet() &&
            (calls.toSet() + addedCallables) == actualCalls &&
            before.externalFieldUsages.map { it.copy(location = location(it.location)) }.toSet() ==
                after.externalFieldUsages.toSet() &&
            before.callableReferences?.map {
                it.copy(targetId = it.targetId?.let(::mapped), location = location(it.location))
            }?.toSet() ==
                after.callableReferences?.toSet()
    }

    private fun removedItemRange(text: String, items: List<IntRange>, index: Int): IntRange {
        val item = items[index]
        if (items.size == 1) {
            val comma = TRAILING_COMMA.matchAt(text, item.last + 1)
            return item.first..(comma?.range?.last ?: item.last)
        }
        val separator = if (index < items.lastIndex) {
            (item.last + 1) until items[index + 1].first
        } else {
            (items[index - 1].last + 1) until item.first
        }
        if (!TRAILING_COMMA_WITH_PADDING.matches(text.substring(separator))) {
            refuse("kotlin.removeIntParameterSeparatorUnsupported", "The parameter or argument separator contains comments or unsupported syntax")
        }
        return if (index < items.lastIndex) item.first..separator.last else separator.first..item.last
    }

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
        discardedDefault: SourceLocation? = null,
        discardedParameterType: SourceLocation? = null,
    ): Boolean {
        fun mapped(id: SymbolId) = identities[id] ?: id
        val discardedExpressions = discardedOperands + listOfNotNull(discardedDefault)
        fun survives(location: SourceLocation): Boolean = discardedExpressions.none {
            location.path == it.path && location.range.within(it.range)
        }
        val symbols = before.symbols?.symbols.orEmpty().map { it.copy(id = mapped(it.id), location = projection.location(it.location)) }
        if (symbols.toSet() != after.symbols?.symbols.orEmpty().filter { it.id != added && survives(it.location) }.toSet()) return false
        val usages = before.usages.map { it.signatureBinding(mapped(it.targetId), projection.location(it.location)) }
        val retainedUses = after.usages.filterNot {
            !survives(it.location) || projection.inserted(it.location) && it.targetId == added
        }.map { it.signatureBinding() }
        return usages.toSet() == retainedUses.toSet() &&
            before.externalTypeUsages.map { it.copy(location = projection.location(it.location)) }.toSet() ==
                after.externalTypeUsages.filterNot {
                    !survives(it.location) || if (discardedParameterType != null) {
                        it.location == discardedParameterType
                    } else it.jvmBinaryName == "kotlin.Int" && projection.inserted(it.location)
                }.toSet() &&
            before.externalCallableUsages.map { it.copy(location = projection.location(it.location)) }.toSet() ==
                after.externalCallableUsages.filter { survives(it.location) }.toSet() &&
            before.externalFieldUsages.map { it.copy(location = projection.location(it.location)) }.toSet() ==
                after.externalFieldUsages.filter { survives(it.location) }.toSet() &&
            before.callableReferences?.map { it.copy(location = projection.location(it.location)) }?.toSet() ==
                after.callableReferences?.filter { survives(it.location) }?.toSet()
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
        acceptedDescriptors: Set<String>? = null,
        allowConstructor: Boolean = false,
        allowParameterless: Boolean = false,
        forReturnChange: Boolean = false,
    ): Target {
        if (snapshot.files.none { it.path == path && it.languageId == "kotlin" }) unsupported()
        val symbols = compiler.symbols?.symbols ?: evidenceUnavailable()
        fun selected(location: SourceLocation): Boolean =
            location.path == path && cursor >= location.range.start && cursor < location.range.end
        val constructors = if (allowConstructor) symbols.filter {
            it.kind == Symbol.Kind.CONSTRUCTOR && it.location.path == path
        } else emptyList()
        val typeAtCursor = symbols.singleOrNull { it.kind == Symbol.Kind.CLASS && selected(it.location) }
        val primaryAtCursor = typeAtCursor?.let { type ->
            val owner = compiler.declarations[type.id]?.jvmOwner
            constructors.filter { compiler.declarations[it.id]?.jvmOwner == owner }.minByOrNull { it.location.range.start }
        }
        val declarations = symbols.filter { it.kind == Symbol.Kind.FUNCTION && selected(it.location) } +
            constructors.filter { selected(it.location) || it.id == primaryAtCursor?.id }
        val uses = compiler.usages.filter { selected(it.location) }.map { it.targetId }
        val candidates = (declarations.map(Symbol::id) + uses).distinct()
        val constructorOwners = constructors.filter { it.id in candidates }
            .mapNotNull { compiler.declarations[it.id]?.jvmOwner }.toSet()
        val typeIds = if (constructorOwners.isEmpty()) emptySet() else symbols.filter {
            it.kind == Symbol.Kind.CLASS && compiler.declarations[it.id]?.jvmOwner in constructorOwners
        }.map(Symbol::id).toSet()
        val id = candidates.singleOrNull { it !in typeIds } ?: unsupported()
        val function = symbols.singleOrNull { it.id == id &&
            (it.kind == Symbol.Kind.FUNCTION || allowConstructor && it.kind == Symbol.Kind.CONSTRUCTOR)
        } ?: unsupported()
        val declaration = compiler.declarations[function.id] ?: unsupported()
        val declarationPath = function.location.path
        if (declarationPath != path && !(forReturnChange && declaration.visibility == KotlinDeclarationVisibility.PUBLIC))
            unsupported()
        val source = snapshot.files.singleOrNull { it.path == declarationPath && it.languageId == "kotlin" } ?: unsupported()
        val constructorType = if (function.kind == Symbol.Kind.CONSTRUCTOR) {
            symbols.singleOrNull {
                val type = compiler.declarations[it.id]
                it.kind == Symbol.Kind.CLASS && it.location.path == path && it.name == function.name &&
                    type?.jvmOwner == declaration.jvmOwner && type.isTopLevelDeclaration &&
                    type.visibility == KotlinDeclarationVisibility.PRIVATE
            } ?: unsupported()
        } else null
        val descriptor = declaration.jvmDescriptor
        if (acceptedDescriptors != null && descriptor !in acceptedDescriptors) unsupported()
        val receiverDescriptor = if (declaration.hasExtensionReceiver) {
            val publicReturn = forReturnChange && declaration.visibility == KotlinDeclarationVisibility.PUBLIC
            KotlinSavedPrivateRename.extensionReceiverDescriptor(function, declaration, source.content,
                allowSuspend = forReturnChange,
                visibility = if (publicReturn) KotlinDeclarationVisibility.PUBLIC else KotlinDeclarationVisibility.PRIVATE,
            ) ?: unsupported()
        } else ""
        val annotatedVisibility = if (forReturnChange && declaration.visibility == KotlinDeclarationVisibility.PUBLIC)
            KotlinDeclarationVisibility.PUBLIC else KotlinDeclarationVisibility.PRIVATE
        val fixedJvmName = declaration.jvmName.takeIf {
            KotlinSavedPrivateRename.fixedJvmNameFunction(function, declaration, source.content, annotatedVisibility)
        }
        val suspendFunction = declaration.isSuspendFunction
        if (suspendFunction && !descriptor.endsWith("$CONTINUATION_PARAMETER)Ljava/lang/Object;")) unsupported()
        val jvmParameters = descriptor.substringBefore(')').drop(1 + receiverDescriptor.length)
        val valueParameters = if (suspendFunction) jvmParameters.removeSuffix(CONTINUATION_PARAMETER) else jvmParameters
        val emptyParameters = jvmParameters.isEmpty() || forReturnChange && valueParameters.isEmpty()
        val parameterless = allowParameterless && emptyParameters && constructorType == null &&
            (declaration.isTopLevelFunction || forReturnChange) && (declaration.visibility == KotlinDeclarationVisibility.PRIVATE ||
                forReturnChange && declaration.visibility == KotlinDeclarationVisibility.PUBLIC)
        if (!(parameterless || REORDER_PARAMETER_TYPES.matches(valueParameters)) ||
            !suspendFunction && !REORDER_RETURN_TYPE.matches(descriptor.substringAfter(')')) &&
                !(forReturnChange && descriptor.substringAfter(')') in setOf("Ljava/lang/Integer;", "Ljava/lang/Long;"))) unsupported()
        val parameterTypes = REORDER_TYPE_TOKEN.findAll(valueParameters)
            .map { TYPE_BY_JVM.getValue(it.value) }.toList()
        val arity = parameterTypes.size
        if (requiredArity != null && requiredArity != arity) unsupported()
        val memberFunction = constructorType == null && !declaration.isTopLevelFunction
        if (constructorType == null) {
            val supported = if (memberFunction) {
                if (forReturnChange && declaration.visibility == KotlinDeclarationVisibility.PUBLIC) {
                    val owner = symbols.singleOrNull {
                        it.kind == Symbol.Kind.CLASS && it.location.path == declarationPath &&
                            compiler.declarations[it.id]?.jvmIdentity == declaration.jvmOwner
                    } ?: unsupported()
                    KotlinJavaPublicTypeRenamePlanner(org.refactorkit.kotlin.KotlinLanguageAdapter())
                        .isOrdinaryPublicMember(source.content, owner, compiler.declarations.getValue(owner.id),
                            function, declaration, allowSuspend = false)
                } else {
                    KotlinSavedPrivateRename.plainMemberFunction(compiler, function, declaration, source.content,
                        allowSuspend = forReturnChange)
                }
            } else if (receiverDescriptor.isNotEmpty() || fixedJvmName != null) {
                true
            } else if (forReturnChange && declaration.visibility == KotlinDeclarationVisibility.PUBLIC) {
                val identity = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE,
                    declaration.jvmOwner, declaration.jvmName, descriptor)
                KotlinJavaPublicTypeRenamePlanner(org.refactorkit.kotlin.KotlinLanguageAdapter())
                    .plainPublicFunctionDeclaration(source.content, function, declaration, identity, allowSuspend = true)
            } else if (suspendFunction) {
                KotlinSavedPrivateRename.plainSuspendFunction(function, declaration, source.content)
            } else {
                declaration.visibility == KotlinDeclarationVisibility.PRIVATE &&
                    KotlinSavedPrivateRename.plainFunction(function, declaration, source.content)
            }
            if (!supported) unsupported()
        }
        val nameEnd = TextEdits.offsetOf(source.content, function.location.range.end)
        val openingEnd = if (constructorType != null && source.content.getOrNull(nameEnd - 1) == '(') nameEnd - 1
            else CALL_OPENING.matchAt(source.content, nameEnd)?.range?.last ?: unsupported()
        val parameters = symbols.filter { symbol ->
            symbol.kind == Symbol.Kind.PARAMETER && symbol.location.path == declarationPath && compiler.declarations[symbol.id]?.let {
                it.jvmOwner == declaration.jvmOwner && it.jvmName == declaration.jvmName &&
                    it.jvmDescriptor.substringBeforeLast('@', "") == declaration.jvmDescriptor
            } == true
        }
        val sites = parameterTypes.mapIndexed { index, type ->
            val parameter = parameters.singleOrNull { compiler.declarations[it.id]?.jvmDescriptor?.substringAfterLast('@') == index.toString() }
                ?: unsupported()
            val syntax = compiler.declarations.getValue(parameter.id).parameterSyntax ?: unsupported()
            val start = TextEdits.offsetOf(source.content, syntax.declaration.start)
            val end = TextEdits.offsetOf(source.content, syntax.declaration.end)
            val nameEnd = TextEdits.offsetOf(source.content, parameter.location.range.end)
            val nameStart = TextEdits.offsetOf(source.content, parameter.location.range.start)
            if (start <= openingEnd || nameStart < start) unsupported()
            val property = if (start == nameStart) null else {
                if (constructorType == null) unsupported()
                val modifier = CONSTRUCTOR_PROPERTY_PREFIX.matchEntire(source.content.substring(start, nameStart))
                    ?.groupValues?.get(1) ?: unsupported()
                val expectedKind = if (modifier == "var") KotlinPlainPropertyKind.MUTABLE_CONSTRUCTOR
                    else KotlinPlainPropertyKind.CONSTRUCTOR
                symbols.singleOrNull {
                    val evidence = compiler.declarations[it.id]
                    it.kind == Symbol.Kind.PROPERTY && it.location == parameter.location && it.name == parameter.name &&
                        evidence?.jvmOwner == declaration.jvmOwner && evidence.jvmDescriptor == JVM_BY_TYPE.getValue(type) &&
                        evidence.plainPropertyKind == expectedKind
                } ?: unsupported()
            }
            val annotation = Regex("[ \t]*:[ \t]*$type").matchAt(source.content, nameEnd) ?: unsupported()
            if (syntax.defaultExpression?.end?.let { it != syntax.declaration.end } == true) unsupported()
            val defaultStart = syntax.defaultExpression?.let { TextEdits.offsetOf(source.content, it.start) }
            if (defaultStart == null) {
                if (annotation.range.last + 1 != end) unsupported()
            } else if (defaultStart <= annotation.range.last ||
                !DEFAULT_SEPARATOR.matches(source.content.substring(annotation.range.last + 1, defaultStart))) unsupported()
            val default = defaultStart?.let { source.content.substring(it, end) }
            ParameterSite(parameter, start until end, annotation.range.last - type.length + 1..annotation.range.last,
                default, syntax.defaultExpression, type, syntax.nonThrowingDefault, property)
        }
        if (parameters.size != arity || sites.map { it.symbol.name }.distinct().size != arity) unsupported()
        val closing = if (sites.isEmpty()) {
            EMPTY_PARAMETER_LIST_END.matchAt(source.content, openingEnd + 1) ?: unsupported()
        } else {
            if (!PARAMETER_PADDING.matches(source.content.substring(openingEnd + 1, sites.first().chunk.first)) ||
                sites.zipWithNext().any { (left, right) -> left.chunk.last >= right.chunk.first ||
                    !TRAILING_COMMA_WITH_PADDING.matches(source.content.substring(left.chunk.last + 1, right.chunk.first)) }
            ) unsupported()
            PARAMETER_LIST_END.matchAt(source.content, sites.last().chunk.last + 1) ?: unsupported()
        }
        val parameterList = TextEdits.rangeForOffset(source.content, openingEnd, closing.range.last - openingEnd + 1)
        val suspendReturnType = if (suspendFunction) {
            val end = TextEdits.offsetOf(source.content, declaration.bodyRange?.start ?: unsupported())
            val headerStart = closing.range.last + 1
            if (end < headerStart) unsupported()
            val returnType = if (forReturnChange) SUSPEND_NUMERIC_RETURN_TYPE else SUSPEND_RETURN_TYPE
            returnType.matchEntire(source.content.substring(headerStart, end))?.groupValues?.get(1)
                ?: declaration.inferredIntegerReturnType.takeIf { forReturnChange }
                ?: unsupported()
        } else null
        return Target(function, source.content, sites, parameterList, constructorType, memberFunction,
            receiverDescriptor, suspendReturnType, fixedJvmName, forReturnChange)
    }

    private fun SourceRange.within(container: SourceRange): Boolean = start >= container.start && end <= container.end

    private fun simpleCalls(
        snapshot: ProjectSnapshot,
        target: Target,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cancellation: SemanticCancellationToken,
    ): List<Call> {
        val usages = compiler.usages.groupBy { it.location }
        val symbols = compiler.symbols?.symbols.orEmpty().associateBy(Symbol::id)
        return closedCallLocations(snapshot, target, compiler, cancellation).map { callee ->
            val end = TextEdits.offsetOf(target.text, callee.range.end)
            val argumentList = REORDER_ARGUMENTS.matchAt(target.text, end) ?: evaluationUnproven()
            val groups = listOf(1, 3).filter { argumentList.groups[it + 1] != null }
            val names = groups.map { argumentList.groups[it]?.value }
            val positional = names.all { it == null }
            val parameterNames = target.parameters.map { it.symbol.name }
            val orderedNames = names.mapIndexed { index, name ->
                name ?: parameterNames[index]
            }
            if (orderedNames.distinct().size != groups.size || orderedNames.any { it !in parameterNames } ||
                target.parameters.any { it.symbol.name !in orderedNames && it.defaultValue == null }
            ) referenceUnavailable()
            val operands = groups.mapIndexed { index, group ->
                val value = checkNotNull(argumentList.groups[group + 1])
                val operandRange = TextEdits.rangeForOffset(target.text, value.range.first, value.value.length)
                val location = SourceLocation(target.function.location.path, operandRange)
                val local = if (SIGNED_DECIMAL.matches(value.value)) null else {
                    val bound = usages[location]?.singleOrNull()?.targetId?.let(symbols::get) ?: evaluationUnproven()
                    if (bound.kind != Symbol.Kind.VARIABLE || bound.location.path != location.path) evaluationUnproven()
                    val nameStart = TextEdits.offsetOf(target.text, bound.location.range.start)
                    val lineStart = target.text.lastIndexOf('\n', nameStart - 1) + 1
                    if (!LOCAL_VAL.matches(target.text.substring(lineStart, nameStart))) evaluationUnproven()
                    val nameEnd = TextEdits.offsetOf(target.text, bound.location.range.end)
                    if (PLAIN_LOCAL_INITIALIZER.matchAt(target.text, nameEnd) == null) {
                        evaluationUnproven()
                    }
                    bound.id
                }
                argumentList.groups[group]?.let { label ->
                    val labelRange = TextEdits.rangeForOffset(target.text, label.range.first, label.value.length)
                    val expected = target.parameters.single { it.symbol.name == orderedNames[index] }.symbol.id
                    val labelLocation = SourceLocation(target.function.location.path, labelRange)
                    if (usages[labelLocation]?.singleOrNull()?.targetId != expected) referenceUnavailable()
                }
                Operand(value.range, location, ArgumentValue(value.value, local), orderedNames[index],
                    argumentList.groups[group]?.range?.first ?: value.range.first)
            }
            Call(callee, positional, operands, orderedNames.zip(operands.map(Operand::value)).toMap())
        }
    }

    private data class OrderedArgument(val name: String, val expression: SourceLocation, val label: SourceLocation?)

    private fun orderedCalls(
        snapshot: ProjectSnapshot,
        target: Target,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cancellation: SemanticCancellationToken,
        allowImmediateConstructorReferences: Boolean = false,
        verifiedJavaFiles: Set<Path> = emptySet(),
        privateFileScope: Boolean = false,
        verifiedKotlinFiles: Set<Path> = setOf(target.function.location.path),
    ): Map<SourceLocation, List<OrderedArgument>> {
        val usages = compiler.usages.groupBy { it.location }
        return closedCallLocations(snapshot, target, compiler, cancellation,
            allowImmediateConstructorReferences, verifiedJavaFiles, privateFileScope, verifiedKotlinFiles).associateWith { callee ->
            val proof = compiler.parameterReorderCalls[callee]?.takeIf { it.targetId == target.function.id }
                ?: evaluationUnproven()
            val supplied = proof.arguments.map { argument ->
                val parameter = target.parameters.getOrNull(argument.ordinal)?.symbol ?: referenceUnavailable()
                val label = argument.labelStart?.let {
                    val text = snapshot.files.single { file -> file.path == callee.path }.content
                    val offset = TextEdits.offsetOf(text, it)
                    val range = TextEdits.rangeForOffset(text, offset, parameter.name.length)
                    SourceLocation(callee.path, range).also { location ->
                        if (usages[location]?.singleOrNull()?.targetId != parameter.id) referenceUnavailable()
                    }
                }
                OrderedArgument(parameter.name, SourceLocation(callee.path, argument.expression), label)
            }
            if (target.parameters.any { parameter ->
                    parameter.defaultValue == null && supplied.none { it.name == parameter.symbol.name }
                }) referenceUnavailable()
            supplied
        }
    }

    private fun closedCallLocations(
        snapshot: ProjectSnapshot,
        target: Target,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cancellation: SemanticCancellationToken,
        allowImmediateConstructorReferences: Boolean = false,
        verifiedJavaFiles: Set<Path> = emptySet(),
        privateFileScope: Boolean = false,
        verifiedKotlinFiles: Set<Path> = setOf(target.function.location.path),
    ): List<SourceLocation> {
        val references = compiler.callableReferences ?: referenceUnavailable()
        // Once the caller proves file-private visibility, an unresolved reference in another file
        // cannot reach the target. Staged binding checks still compare references in every file.
        if (references.any { reference ->
                val id = reference.targetId
                if (id == null) !privateFileScope || reference.location.path == target.function.location.path
                else id == target.constructorType?.id
            }) referenceUnavailable()
        val constructorReferences = references.filter { it.targetId == target.function.id }.map { it.location }
        if (constructorReferences.isNotEmpty() &&
            (!allowImmediateConstructorReferences || target.constructorType == null || constructorReferences.any {
                it.path != target.function.location.path || compiler.parameterReorderCalls[it]?.targetId != target.function.id
            })) referenceUnavailable()
        val calls = compiler.usages.filter { it.targetId == target.function.id }.map { usage ->
            if (cancellation.isCancellationRequested()) refuse("intelligence.cancelled", "Kotlin Change Signature was cancelled")
            if (usage.location in constructorReferences) return@map usage.location
            if (usage.location.path !in verifiedKotlinFiles) referenceUnavailable()
            val text = snapshot.files.single { it.path == usage.location.path }.content
            val range = usage.location.range
            val start = TextEdits.offsetOf(text, range.start)
            val end = TextEdits.offsetOf(text, range.end)
            val spelling = text.substring(start, end)
            val delegation = target.constructorType != null && spelling == "this"
            val unsupportedReceiver = !target.acceptsQualifiedCalls && text.getOrNull(start - 1) in setOf('.', ':', '?')
            if (!delegation && (spelling != target.function.name || unsupportedReceiver)) referenceUnavailable()
            usage.location
        }
        val token = nameToken(target.function.name)
        val fixedNameToken = target.fixedJvmName?.let(::nameToken)
        val fixedNameLiteral = target.fixedJvmName?.let { Regex("\"" + Regex.escape(it) + "\"") }
        val kotlinText = if (fixedNameToken != null) snapshot.files.filter { it.languageId == "kotlin" }
            .associate { it.path to it.content } else emptyMap()
        val annotationLiterals = if (target.fixedJvmName != null) compiler.symbols?.symbols.orEmpty().mapNotNull { function ->
            val evidence = compiler.declarations[function.id] ?: return@mapNotNull null
            val source = kotlinText[function.location.path] ?: return@mapNotNull null
            if (function.kind != Symbol.Kind.FUNCTION || evidence.jvmName != target.fixedJvmName) return@mapNotNull null
            KotlinSavedPrivateRename.fixedJvmNameLocation(function, evidence, source, evidence.visibility)
        }.toSet() else emptySet()
        val callLocations = (calls + constructorReferences).distinct()
        val accounted = (callLocations.filter { it.path == target.function.location.path }.map { it.range } + target.function.location.range).toMutableSet()
        annotationLiterals.filter { it.path == target.function.location.path }.mapTo(accounted) { it.range }
        if (target.requiresOverloadProof) {
            val known = KotlinSavedPrivateRename.bindings(
                snapshot, compiler, target.function.name, target.function.location.path,
                normalizedParameter = null, includeCallableReferences = true, annotationLiterals = annotationLiterals,
            ) ?: referenceUnavailable()
            if (known.filterValues { target.function.id in it }.keys !=
                (callLocations.filter { it.path == target.function.location.path } + target.function.location).toSet()
            ) referenceUnavailable()
            known.keys.mapTo(accounted) { it.range }
            for (file in verifiedKotlinFiles.filter { it != target.function.location.path }) {
                val callerBindings = KotlinSavedPrivateRename.bindings(
                    snapshot, compiler, target.function.name, file, normalizedParameter = null, includeCallableReferences = true,
                ) ?: referenceUnavailable()
                if (callerBindings.filterValues { target.function.id in it }.keys !=
                    callLocations.filter { it.path == file }.toSet()) referenceUnavailable()
            }
        }
        target.constructorType?.let { type ->
            accounted.add(type.location.range)
            val owner = compiler.declarations.getValue(type.id).jvmOwner
            val retained = compiler.declarations.values.filter { it.jvmOwner == owner && it.jvmName == "<init>" }
                .map { it.id }.toSet()
            compiler.usages.filter { (it.targetId == type.id || it.targetId in retained) && it.location.path == type.location.path }
                .mapTo(accounted) { it.location.range }
            references.filter { it.targetId in retained && it.location.path == type.location.path }
                .mapTo(accounted) { it.location.range }
        }
        if (token.findAll(target.text).any { match ->
                TextEdits.rangeForOffset(target.text, match.range.first, match.value.length) !in accounted
            }) referenceUnavailable()
        val subject = target.function.location.path
        if (fixedNameToken != null && target.fixedJvmName != target.function.name &&
            fixedNameToken.findAll(target.text).any { match ->
                SourceLocation(subject, TextEdits.rangeForOffset(target.text, match.range.first, match.value.length)) !in annotationLiterals
            }
        ) referenceUnavailable()
        var inspected = 0L
        for (file in snapshot.trackedFiles) {
            if (file.path in verifiedJavaFiles) continue
            if (file.languageId == "kotlin" && file.path.toString().endsWith(".kt")) {
                if (fixedNameLiteral != null && file.path != subject) {
                    inspected += file.content.length
                    if (inspected > MAX_TRACKED_CHARACTERS || fixedNameLiteral.findAll(file.content).any { match ->
                            SourceLocation(file.path, TextEdits.rangeForOffset(file.content, match.range.first + 1,
                                checkNotNull(target.fixedJvmName).length)) !in annotationLiterals
                        }
                    ) referenceUnavailable()
                }
                continue
            }
            inspected += file.content.length
            if (inspected > MAX_TRACKED_CHARACTERS || token.containsMatchIn(file.content) ||
                fixedNameToken?.containsMatchIn(file.content) == true) referenceUnavailable()
        }
        return callLocations
    }

    private data class ParameterSite(
        val symbol: Symbol, val chunk: IntRange, val typeToken: IntRange,
        val defaultValue: String?, val defaultRange: SourceRange?, val type: String, val constantDefault: Boolean,
        val property: Symbol?,
    ) {
        val literalDefault: String? = defaultValue?.let { value ->
            val number = when (type) {
                "Int" -> value
                "Long" -> value.takeIf { it.endsWith("L") }?.dropLast(1)
                else -> null
            }
            number?.takeIf { SIGNED_DECIMAL.matches(it) && it.toIntOrNull() != null }
        }
        val nonThrowingDefault: Boolean get() = literalDefault != null || constantDefault
    }
    private data class Target(
        val function: Symbol, val text: String, val parameters: List<ParameterSite>,
        val parameterList: SourceRange, val constructorType: Symbol?, val memberFunction: Boolean,
        val receiverDescriptor: String, val suspendReturnType: String?, val fixedJvmName: String?,
        val forReturnChange: Boolean,
    ) {
        val acceptsQualifiedCalls: Boolean get() = memberFunction || receiverDescriptor.isNotEmpty()
        val requiresOverloadProof: Boolean get() =
            forReturnChange || acceptsQualifiedCalls || suspendReturnType != null || fixedJvmName != null

        fun jvmDescriptor(parameters: List<String>, original: String): String {
            val suffix = if (suspendReturnType == null) "" else CONTINUATION_PARAMETER
            return parameters.joinToString("", "($receiverDescriptor", "$suffix)") + original.substringAfter(')')
        }
    }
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
        val references: Set<org.refactorkit.kotlin.KotlinCompilerCallableReference>?,
    )

    private fun simpleArgumentBindings(target: Target, calls: List<Call>): Set<SourceLocation> = calls.flatMap { call ->
        call.operands.flatMap { operand ->
            val label = if (operand.argumentStart < operand.range.first) {
                val location = TextEdits.rangeForOffset(target.text, operand.argumentStart, operand.parameterName.length)
                listOf(SourceLocation(operand.location.path, location))
            } else emptyList()
            label + operand.location
        }
    }.toSet()

    private fun unaffectedBindings(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        target: Target,
        argumentBindings: Set<SourceLocation>,
        project: (SourceLocation) -> SourceLocation = { it },
        functionIds: Map<SymbolId, SymbolId> = emptyMap(),
    ): OtherBindings {
        val parameters = target.parameters.associate { it.symbol.id to it.symbol.name }
        return OtherBindings(
            compiler.symbols?.symbols.orEmpty().filter { it.id !in parameters }.map {
                it.copy(id = functionIds[it.id] ?: it.id, location = project(it.location))
            }.toSet(),
            compiler.usages.filter { it.location !in argumentBindings }.map { usage ->
                project(usage.location) to (parameters[usage.targetId]?.let { "parameter:$it" } ?: (functionIds[usage.targetId] ?: usage.targetId).value)
            }.toSet(),
            compiler.externalTypeUsages.map { it.copy(location = project(it.location)) }.toSet(),
            compiler.externalCallableUsages.map { it.copy(location = project(it.location)) }.toSet(),
            compiler.externalFieldUsages.map { it.copy(location = project(it.location)) }.toSet(),
            compiler.callableReferences?.map { it.copy(location = project(it.location)) }?.toSet(),
        )
    }

    private fun swap(text: String, first: IntRange, second: IntRange): List<TextEdit> = listOf(
        TextEdit(TextEdits.rangeForOffset(text, first.first, first.last - first.first + 1), text.substring(second)),
        TextEdit(TextEdits.rangeForOffset(text, second.first, second.last - second.first + 1), text.substring(first)),
    )

    private fun unsupported(): Nothing = refuse("kotlin.reorderParametersTargetUnsupported",
        "Select an eligible saved Kotlin declaration with explicitly supported parameter types")
    private fun evidenceUnavailable(): Nothing = refuse("kotlin.reorderParametersEvidenceUnavailable", "Complete K2 and JVM evidence is unavailable")
    private fun referenceUnavailable(): Nothing = refuse("kotlin.reorderParametersReferencesIncomplete",
        "A Kotlin call or reference could not be bound to the original parameter identities")
    private const val EVALUATION_UNPROVEN = "kotlin.reorderParametersEvaluationOrderUnproven"
    private fun evaluationUnproven(): Nothing = refuse(EVALUATION_UNPROVEN,
        "K2 could not preserve the call's source evaluation order and argument bindings")
    private fun refuse(code: String, message: String): Nothing = throw JavaContextAuthorityException(code, message)

    private fun nameToken(name: String): Regex =
        Regex("(?<![\\p{L}\\p{M}\\p{N}_])" + Regex.escape(name) + "(?![\\p{L}\\p{M}\\p{N}_])")

    private val CONSTRUCTOR_VISIBILITY_PREFIX = Regex("""\s*(?:(?:private|public|internal|protected)\s+)?""")
    private const val NAME = "[A-Za-z_][A-Za-z0-9_]*"
    private const val INT = "(?:0|[1-9][0-9]{0,9})"
    private const val MAX_TRACKED_CHARACTERS = 16L * 1024 * 1024
    private const val SIGNED_INT = "-?$INT"
    private val SIGNED_DECIMAL = Regex(SIGNED_INT)
    private val LOCAL_VAL = Regex("[ \\t]*val[ \\t]+")
    private val PLAIN_LOCAL_INITIALIZER = Regex("[ \t]*(?::[ \t]*(?:kotlin\\.)?Int[ \t]*)?=")
    private val TYPE_BY_JVM = mapOf(
        "Z" to "Boolean", "B" to "Byte", "C" to "Char", "S" to "Short", "I" to "Int",
        "J" to "Long", "F" to "Float", "D" to "Double", "Ljava/lang/String;" to "String",
    )
    private val JVM_BY_TYPE = TYPE_BY_JVM.entries.associate { (descriptor, type) -> type to descriptor }
    private const val REORDER_JVM_TYPE = "(?:[ZBCSIJFD]|Ljava/lang/String;)"
    private val REORDER_TYPE_TOKEN = Regex(REORDER_JVM_TYPE)
    private val REORDER_PARAMETER_TYPES = Regex("$REORDER_JVM_TYPE{1,16}")
    private val REORDER_RETURN_TYPE = Regex("(?:$REORDER_JVM_TYPE|V)")
    private const val CONTINUATION_PARAMETER = "Lkotlin/coroutines/Continuation;"
    private val SUSPEND_RETURN_TYPE =
        Regex("""\s*:\s*(Boolean|Byte|Char|Short|Int|Long|Float|Double|String|Unit)\s*=?\s*""")
    private val SUSPEND_NUMERIC_RETURN_TYPE = Regex("""\s*:\s*((?:Int|Long)[?]?)\s*=?\s*""")
    private val TRAILING_COMMA = Regex("[ \t\r\n]*,")
    private val TRAILING_COMMA_WITH_PADDING = Regex("[ \t\r\n]*,[ \t\r\n]*")
    private val CALL_OPENING = Regex("[ \t\r\n]*\\(")
    private val COMPOUND_INT_OPERATORS = mapOf("+" to "plus", "-" to "minus", "*" to "times", "/" to "div", "%" to "rem")
    private val CONSTRUCTOR_PROPERTY_PREFIX = Regex("(?:private[ \t]+)?(val|var)[ \t]+")
    private val DEFAULT_SEPARATOR = Regex("[ \t]*=[ \t\r\n]*")
    private val PARAMETER_PADDING = Regex("[ \t\r\n]*")
    private val PARAMETER_LIST_END = Regex("[ \t\r\n]*,?[ \t\r\n]*\\)")
    private val EMPTY_PARAMETER_LIST_END = Regex("""[ \t\r\n]*\)""")
    private const val SIGNED_ARGUMENT = "(?:($NAME)[ \\t]*=[ \\t]*)?($NAME|$SIGNED_INT)"
    private val REORDER_ARGUMENTS = Regex("[ \t]*\\([ \t]*(?:$SIGNED_ARGUMENT(?:[ \t]*,[ \t]*$SIGNED_ARGUMENT)?)?[ \t]*\\)")
}

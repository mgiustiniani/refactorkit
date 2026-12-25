package org.refactorkit.java

import org.eclipse.jdt.core.dom.ASTNode
import org.eclipse.jdt.core.dom.Annotation
import org.eclipse.jdt.core.dom.CompilationUnit
import org.eclipse.jdt.core.dom.MethodDeclaration
import org.eclipse.jdt.core.dom.Modifier
import org.eclipse.jdt.core.dom.TypeDeclaration
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.owningBuildSourceRoots

/**
 * A deliberately bounded visibility repair. Only an explicit promotion to public
 * is supported, and instance methods must be final so the visibility change cannot
 * open a new override dispatch path.
 */
class JavaChangeVisibilityPlanner(private val adapter: JavaLanguageAdapter) {
    fun preview(snapshot: ProjectSnapshot, symbol: String, requestedVisibility: String): PatchPlan {
        if (requestedVisibility != "public") {
            return refused(snapshot, "java.changeVisibility.targetUnsupported", "The first changeVisibility cell supports promotion to public only.")
        }
        return try {
            adapter.withDiagnosticsOverlay(snapshot) { compilerSnapshot ->
                previewCaptured(snapshot, compilerSnapshot, symbol, requestedVisibility)
            }
        } catch (_: Exception) {
            refused(snapshot, "java.changeVisibility.analysisUnavailable", "JDT binding analysis is unavailable for the selected snapshot.")
        }
    }

    private fun previewCaptured(
        snapshot: ProjectSnapshot,
        compilerSnapshot: ProjectSnapshot,
        symbol: String,
        requestedVisibility: String,
    ): PatchPlan {
        val analyzer = JdtJavaSemanticAnalyzer()
        val analysis = analyzer.analyze(compilerSnapshot)
        if (analysis.warnings.isNotEmpty()) {
            return refused(snapshot, "java.changeVisibility.bindingIncomplete", "JDT reported unresolved or recovered Java bindings.")
        }
        val target = analysis.methods.singleOrNull { it.qualifiedName == symbol }
            ?: return refused(snapshot, "java.changeVisibility.methodUnavailable", "No unique JDT-bound method matches '$symbol'.")
        if (target.evidence != JdtJavaSemanticEvidence.JDT_BINDING || target.bindingKey.isBlank() || target.constructor) {
            return refused(snapshot, "java.changeVisibility.bindingIncomplete", "The selected method has no complete editable JDT method binding.")
        }
        val file = snapshot.files.singleOrNull { it.path.normalize() == target.path.normalize() }
            ?: return refused(snapshot, "java.changeVisibility.sourceUnavailable", "The selected Java method source is absent or ambiguous.")
        JavaGeneratedSourcePolicy.reason(file)?.let { reason ->
            return refused(snapshot, "java.changeVisibility.generatedSource", "Generated Java source cannot be changed: $reason")
        }
        val beforeDiagnostics = runCatching {
            adapter.diagnosticsFromCompilerView(snapshot, compilerSnapshot, analysis)
        }.getOrElse {
            return refused(snapshot, "java.changeVisibility.diagnosticsUnavailable", "Java diagnostics are unavailable for the selected snapshot.")
        }
        val resolution = analyzer.withBoundCompilationUnit(compilerSnapshot, file.path) { unit, _ ->
            previewBound(snapshot, file, target, requestedVisibility, beforeDiagnostics, unit)
        }
        return when (resolution) {
            is JdtBoundCompilationUnitResolution.Available -> resolution.value
            is JdtBoundCompilationUnitResolution.Refused -> refused(
                snapshot,
                "java.changeVisibility.analysisUnavailable",
                "A complete SDK-bound Java source-set environment is unavailable for the selected method.",
            )
        }
    }

    private fun previewBound(
        snapshot: ProjectSnapshot,
        file: SourceFile,
        target: JdtJavaSemanticMethod,
        requestedVisibility: String,
        beforeDiagnostics: List<Diagnostic>,
        unit: CompilationUnit,
    ): PatchPlan {
        val content = file.content
        val method = methodWithBinding(unit, target.bindingKey)
            ?: return refused(snapshot, "java.changeVisibility.methodAmbiguous", "The selected JDT method must identify one source declaration in the saved compilation unit.")
        val owner = method.parent as? TypeDeclaration
            ?: return refused(snapshot, "java.changeVisibility.ownerUnsupported", "Only a method declared directly by an ordinary top-level class is supported.")
        val ownerBinding = owner.resolveBinding()
        val binding = method.resolveBinding()
        if (owner.parent !== unit || unit.types().size != 1 || owner.isInterface || ownerBinding == null ||
            ownerBinding.isRecovered || ownerBinding.key.isNullOrBlank() ||
            owner.superclassType != null || owner.superInterfaceTypes().isNotEmpty() || owner.typeParameters().isNotEmpty() ||
            owner.modifiers().any { it.toString() == "sealed" || it.toString() == "non-sealed" } ||
            method.flags and (ASTNode.MALFORMED or ASTNode.RECOVERED) != 0 ||
            binding == null || binding.isRecovered || binding.key != target.bindingKey || binding.declaringClass?.key != ownerBinding.key) {
            return refused(snapshot, "java.changeVisibility.bindingIncomplete", "The selected method owner or JDT method binding is not complete and unique.")
        }
        if (method.isConstructor || method.body == null || method.typeParameters().isNotEmpty() ||
            method.modifiers().any { it is Annotation }) {
            return refused(snapshot, "java.changeVisibility.declarationUnsupported", "Only an annotated-free concrete method on a top-level ordinary class is supported.")
        }
        val flags = binding.modifiers
        if (Modifier.isPublic(flags)) {
            return refused(snapshot, "java.changeVisibility.alreadyPublic", "The selected method is already public.")
        }
        if (!Modifier.isPrivate(flags) && !Modifier.isProtected(flags) &&
            method.modifiers().filterIsInstance<Modifier>().any {
                it.keyword == Modifier.ModifierKeyword.PUBLIC_KEYWORD ||
                    it.keyword == Modifier.ModifierKeyword.PROTECTED_KEYWORD ||
                    it.keyword == Modifier.ModifierKeyword.PRIVATE_KEYWORD
            }) {
            return refused(snapshot, "java.changeVisibility.visibilityUnsupported", "The selected method has an unsupported explicit visibility modifier.")
        }
        if (!Modifier.isStatic(flags) && !Modifier.isFinal(flags) &&
            !Modifier.isFinal(ownerBinding.modifiers)) {
            return refused(snapshot, "java.changeVisibility.overrideClosureUnsupported", "The method is not final; widening access could introduce an unproven external override path.")
        }
        val returnTypeBinding = binding.returnType
        if (binding.parameterTypes.any { it.isRecovered } || returnTypeBinding == null || returnTypeBinding.isRecovered) {
            return refused(snapshot, "java.changeVisibility.bindingIncomplete", "The method signature contains an unresolved or recovered type binding.")
        }
        val sourceRoot = snapshot.owningBuildSourceRoots(file.path).singleOrNull()
            ?: return refused(snapshot, "java.changeVisibility.sourceRootUnavailable", "The selected method has no unique effective Java source-set root.")
        if (sourceRoot.generated || sourceRoot.modelStatus != BuildModelStatus.AVAILABLE) {
            return refused(snapshot, "java.changeVisibility.sourceRootUnavailable", "Visibility repair requires an available non-generated Java source set.")
        }

        val explicitVisibility = method.modifiers().filterIsInstance<Modifier>()
            .filter { modifier ->
                modifier.keyword == Modifier.ModifierKeyword.PRIVATE_KEYWORD ||
                    modifier.keyword == Modifier.ModifierKeyword.PROTECTED_KEYWORD ||
                    modifier.keyword == Modifier.ModifierKeyword.PUBLIC_KEYWORD
            }
        if (explicitVisibility.size > 1) {
            return refused(snapshot, "java.changeVisibility.declarationUnsupported", "The selected declaration has conflicting visibility modifiers.")
        }
        val edit = if (explicitVisibility.isNotEmpty()) {
            val modifier = explicitVisibility.single()
            if (modifier.keyword == Modifier.ModifierKeyword.PUBLIC_KEYWORD) {
                return refused(snapshot, "java.changeVisibility.alreadyPublic", "The selected method is already public.")
            }
            val start = modifier.startPosition
            val end = start + modifier.length
            if (start < 0 || end < start || end > content.length) {
                return refused(snapshot, "java.changeVisibility.sourceUnavailable", "JDT's visibility source range is outside the saved file.")
            }
            val oldText = content.substring(start, end)
            if (oldText !in setOf("private", "protected")) {
                return refused(snapshot, "java.changeVisibility.declarationUnsupported", "JDT could not identify a stable visibility token in the saved source.")
            }
            TextEdit(TextEdits.rangeForOffset(content, start, modifier.length), requestedVisibility)
        } else {
            val offset = (method.modifiers().filterIsInstance<Modifier>().minOfOrNull { it.startPosition }
                ?: method.returnType2?.startPosition)
                ?: return refused(snapshot, "java.changeVisibility.sourceUnavailable", "JDT did not provide a stable method modifier insertion point.")
            if (offset !in 0..content.length) {
                return refused(snapshot, "java.changeVisibility.sourceUnavailable", "JDT's visibility insertion point is outside the saved source.")
            }
            TextEdit(TextEdits.rangeForOffset(content, offset, 0), "$requestedVisibility ")
        }
        val stagedContent = runCatching { TextEdits.apply(content, listOf(edit)) }.getOrElse {
            return refused(snapshot, "java.changeVisibility.editInvalid", "The visibility edit does not fit the exact saved source.")
        }
        val staged = snapshot.copy(files = snapshot.files.map { candidate ->
            if (candidate.path.normalize() == file.path.normalize()) candidate.copy(content = stagedContent) else candidate
        })
        val stagedDiagnostics = runCatching {
            adapter.withDiagnosticsOverlay(staged) { compilerSnapshot ->
                val analyzer = JdtJavaSemanticAnalyzer()
                val proof = analyzer.withBoundCompilationUnit(compilerSnapshot, file.path) { stagedUnit, _ ->
                    val binding = methodWithBinding(stagedUnit, target.bindingKey)?.resolveBinding()
                    binding != null && Modifier.isPublic(binding.modifiers)
                }
                if (proof !is JdtBoundCompilationUnitResolution.Available || !proof.value) {
                    return@withDiagnosticsOverlay null
                }
                runCatching {
                    adapter.diagnosticsFromCompilerView(staged, compilerSnapshot, analyzer.analyze(compilerSnapshot))
                }
            }
        }.getOrNull() ?: return refused(
            snapshot,
            "java.changeVisibility.stagedValidationFailed",
            "Staged JDT analysis did not preserve the exact method binding with public visibility.",
        )
        val afterDiagnostics = stagedDiagnostics.getOrElse {
            return refused(snapshot, "java.changeVisibility.stagedDiagnosticsUnavailable", "Java diagnostics are unavailable for the staged source.")
        }
        val baselineErrors = beforeDiagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
            .map(::diagnosticIdentity).toSet()
        val introducedErrors = afterDiagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
            .map(::diagnosticIdentity).filterNot { it in baselineErrors }
        if (introducedErrors.isNotEmpty()) {
            return refused(snapshot, "java.changeVisibility.diagnosticsFailed", "Visibility widening introduces ${introducedErrors.size} diagnostic error(s).")
        }
        return PatchPlan(
            operation = OPERATION,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.98,
            requiresUserApproval = true,
            summary = "Promote ${target.qualifiedName} to public visibility without changing its binding or dispatch eligibility.",
            affectedFiles = setOf(file.path),
            workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(file.path, listOf(edit)))),
            diagnosticsBefore = beforeDiagnostics,
            diagnosticsAfterPreview = afterDiagnostics,
            warnings = listOf("Public visibility expands the source and reflective API; review external consumers before applying."),
            riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    private fun methodWithBinding(unit: CompilationUnit, bindingKey: String): MethodDeclaration? =
        unit.types().filterIsInstance<TypeDeclaration>()
            .flatMap { type -> type.bodyDeclarations().filterIsInstance<MethodDeclaration>() }
            .singleOrNull { declaration -> declaration.resolveBinding()?.key == bindingKey }

    private fun diagnosticIdentity(diagnostic: Diagnostic): String =
        "${diagnostic.severity}|${diagnostic.code}|${diagnostic.message}"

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
        evidence = RefactoringEvidence.JDT_BINDING,
        refusalCode = code,
    )

    companion object {
        const val OPERATION = "changeVisibility"
    }
}

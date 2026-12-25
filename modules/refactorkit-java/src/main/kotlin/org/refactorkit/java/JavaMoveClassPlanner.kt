package org.refactorkit.java

import org.refactorkit.core.FileEdit
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import java.nio.file.Path

/** Typed Java move-class structural-refusal classifications. */
enum class JavaMoveClassStructuralRefusalAuthorityLayer {
    STRUCTURAL_CLOSURE,
}

enum class JavaMoveClassStructuralRefusalInputKind {
    ACTIVE_REACTOR_POM,
}

enum class JavaMoveClassStructuralRefusalCondition {
    MISSING,
}

/** Java-adapter-owned structural refusal evidence returned with a move-class result. */
data class JavaMoveClassStructuralRefusal(
    val authorityLayer: JavaMoveClassStructuralRefusalAuthorityLayer,
    val inputKind: JavaMoveClassStructuralRefusalInputKind,
    val module: String,
    val declaringPom: Path,
    val declaringPomContentSha256: String,
    val moduleDeclarationRange: SourceRange,
    val expectedPath: Path,
    val condition: JavaMoveClassStructuralRefusalCondition,
    val noFollowAbsenceFactSha256: String,
) {
    val code: String = REACTOR_DESCRIPTOR_MISSING

    init {
        require(authorityLayer == JavaMoveClassStructuralRefusalAuthorityLayer.STRUCTURAL_CLOSURE)
        require(inputKind == JavaMoveClassStructuralRefusalInputKind.ACTIVE_REACTOR_POM)
        require(module.isNotBlank()) { "structural-refusal Maven module must not be blank" }
        require(isSafeRelative(declaringPom)) {
            "structural-refusal declaring POM must be normalized and workspace-relative"
        }
        require(SHA256.matches(declaringPomContentSha256)) {
            "structural-refusal declaring POM content identity must be SHA-256"
        }
        require(moduleDeclarationRange.start < moduleDeclarationRange.end) {
            "structural-refusal module-declaration range must not be empty"
        }
        require(isSafeRelative(expectedPath)) {
            "structural-refusal expected path must be normalized and workspace-relative"
        }
        require(condition == JavaMoveClassStructuralRefusalCondition.MISSING)
        require(SHA256.matches(noFollowAbsenceFactSha256)) {
            "structural-refusal no-follow absence identity must be SHA-256"
        }
    }

    companion object {
        const val REACTOR_DESCRIPTOR_MISSING = "java.maven.reactorDescriptor.missing"
        private val SHA256 = Regex("[a-f0-9]{64}")

        private fun isSafeRelative(path: Path): Boolean =
            !path.isAbsolute && path == path.normalize() && !path.startsWith("..")
    }
}

data class JavaMoveClassPreview @JvmOverloads constructor(
    val plan: PatchPlan,
    val targetAuthorityLease: JavaMoveClassTargetAuthorityLease?,
    val structuralRefusal: JavaMoveClassStructuralRefusal? = null,
) {
    init {
        structuralRefusal?.let { refusal ->
            require(plan.status == PatchStatus.REFUSED) {
                "structural refusal data requires a refused plan"
            }
            require(plan.evidence == RefactoringEvidence.STRUCTURAL) {
                "structural refusal data requires structural evidence"
            }
            require(plan.refusalCode == refusal.code) {
                "structural refusal data and plan refusal code must agree"
            }
            require(!plan.requiresUserApproval && plan.affectedFiles.isEmpty() &&
                plan.workspaceEdit.edits.isEmpty() && plan.authorityLease == null && targetAuthorityLease == null
            ) { "structural refusal data cannot carry approval, edits, or an authority lease" }
        }
    }
}

/**
 * Generates a [PatchPlan] that moves a Java class to a new package.
 *
 * Updates:
 * - `package` declaration in the moved file.
 * - File path (rename edit).
 * - All `import` statements referencing the old FQN.
 * - All FQN references in source files.
 * - Adds a new import in same-package files that previously used the simple name.
 */
class JavaMoveClassPlanner(private val adapter: JavaLanguageAdapter) {

    fun preview(snapshot: ProjectSnapshot, symbolFqn: String, targetPackage: String): PatchPlan =
        previewWithAuthority(snapshot, symbolFqn, targetPackage).plan

    fun previewWithAuthority(
        snapshot: ProjectSnapshot,
        symbolFqn: String,
        targetPackage: String,
    ): JavaMoveClassPreview = previewValidated(
        snapshot,
        JavaMoveClassRequestValidator.validate(snapshot, adapter, symbolFqn, targetPackage),
    )

    internal fun previewWithAuthority(
        snapshot: ProjectSnapshot,
        validation: JavaMoveClassRequestValidation,
    ): JavaMoveClassPreview = previewValidated(snapshot, validation)

    private fun previewValidated(
        snapshot: ProjectSnapshot,
        validation: JavaMoveClassRequestValidation,
    ): JavaMoveClassPreview = when (validation) {
        is JavaMoveClassRequestValidation.Refused -> JavaMoveClassPreview(
            refused(snapshot, "moveClass", validation.summary, validation.code),
            null,
        )
        is JavaMoveClassRequestValidation.Supported -> previewSupported(snapshot, validation)
    }

    private fun previewSupported(
        snapshot: ProjectSnapshot,
        request: JavaMoveClassRequestValidation.Supported,
    ): JavaMoveClassPreview {
        fun withoutAuthority(plan: PatchPlan) = JavaMoveClassPreview(plan, null)
        val symbolFqn = request.symbolFqn
        val targetPackage = request.targetPackage
        val oldPkg = request.oldPackage
        val simpleName = request.simpleName
        val newFqn = request.newFqn
        val declarationFile = request.declarationFile
        val newRelativePath = request.newRelativePath

        // Structural Maven descriptor closure is a prerequisite, not a semantic-edit diagnostic.
        // Refuse before symbol analysis so selected descriptor loss cannot produce a plan or lease.
        val dependencyGraphFailures = snapshot.modules.asSequence()
            .filter { module ->
                module.languageSettings["java.buildSystem"] == "maven" &&
                    module.languageSettings["java.dependencyGraph.status"] != "complete"
            }
            .mapNotNull { it.languageSettings["java.dependencyGraph.message"] }
            .flatMap { it.split("; ").asSequence() }
            .filter(String::isNotBlank)
            .distinct()
            .toList()
        activeReactorPomStructuralRefusal(snapshot)?.let { structuralRefusal ->
            val blocker = dependencyGraphFailures.firstOrNull {
                it.startsWith("MAVEN_REACTOR_DESCRIPTOR_MISSING ")
            } ?: "active reactor descriptor ${structuralRefusal.expectedPath} is missing"
            return JavaMoveClassPreview(
                refused(
                    snapshot,
                    "moveClass",
                    "Maven dependency traversal is structurally incomplete: $blocker",
                    structuralRefusal.code,
                ),
                targetAuthorityLease = null,
                structuralRefusal = structuralRefusal,
            )
        }
        if (dependencyGraphFailures.isNotEmpty()) {
            val reactorDescriptorFailure = dependencyGraphFailures.firstOrNull {
                it.startsWith("MAVEN_REACTOR_DESCRIPTOR_MISSING ")
            }
            val selectedDescriptorFailures = dependencyGraphFailures.filter {
                it.startsWith("MAVEN_SELECTED_DESCRIPTOR_")
            }.sorted()
            val missingDescriptor = dependencyGraphFailures.firstOrNull {
                it.startsWith("MAVEN_DEPENDENCY_DESCRIPTOR_MISSING ")
            }
            val blockers = when {
                reactorDescriptorFailure != null -> listOf(reactorDescriptorFailure)
                selectedDescriptorFailures.isNotEmpty() -> selectedDescriptorFailures
                missingDescriptor != null -> listOf(missingDescriptor)
                else -> listOf(dependencyGraphFailures.first())
            }
            val code = when {
                reactorDescriptorFailure != null -> "java.maven.reactorDescriptor.missing"
                selectedDescriptorFailures.any { it.startsWith("MAVEN_SELECTED_DESCRIPTOR_MISSING ") } ->
                    "java.maven.selectedDescriptor.missing"
                selectedDescriptorFailures.any { it.startsWith("MAVEN_SELECTED_DESCRIPTOR_MALFORMED ") } ->
                    "java.maven.selectedDescriptor.malformed"
                selectedDescriptorFailures.any { it.startsWith("MAVEN_SELECTED_DESCRIPTOR_DRIFTED ") } ->
                    "java.maven.selectedDescriptor.drifted"
                missingDescriptor != null -> "java.maven.dependencyDescriptor.missing"
                else -> "java.maven.dependencyGraph.incomplete"
            }
            return withoutAuthority(refused(
                snapshot,
                "moveClass",
                "Maven dependency traversal is structurally incomplete: ${blockers.joinToString(" | ")}",
                code,
            ))
        }

        val sourceHeader = JavaPackageUtil.readHeader(declarationFile.content)
        if (sourceHeader is JavaPackageHeader.Declared && sourceHeader.hasEmbeddedComments) {
            return withoutAuthority(refused(snapshot, "moveClass",
                "A comment interrupts the selected Java package name in ${declarationFile.path}.",
                "java.moveClass.commentedPackageName"))
        }
        val updatedDecl = rewritePackageDeclaration(declarationFile, sourceHeader, oldPkg, targetPackage)
            ?: return withoutAuthority(refused(snapshot, "moveClass",
                "The exact package declaration range is unavailable in ${declarationFile.path}.",
                "java.moveClass.packageDeclarationUnavailable"))

        val bindingCheck = JavaMoveClassTargetAuthorityEvaluator.availableSelection(
            snapshot,
            symbolFqn,
            declarationFile.path,
        )
        val availableSelection = bindingCheck.selection
        if (request.isCrossModuleMove && availableSelection == null) {
            val missing = bindingCheck.missingGradleOutputs.map(MoveAuthoritySourceSet::displayName).sorted()
            if (missing.isNotEmpty()) {
                val owners = missing.take(8).joinToString(", ") + if (missing.size > 8) " and ${missing.size - 8} more" else ""
                return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Cross-module move requires complete JDT bindings, and the evaluated Gradle compile classpath " +
                        "has missing project outputs for $owners. Compile the affected source sets and synchronize Gradle before retrying.",
                    "java.moveClass.gradleCompilerOutputsMissing",
                ))
            }
            return withoutAuthority(refused(
                snapshot,
                "moveClass",
                "Cross-module move requires complete available JDT binding evidence for its source module",
                "java.moveClass.crossModuleContextUnavailable",
            ))
        }
        val offlinePreparation = if (availableSelection == null) {
            JavaMoveClassTargetAuthorityEvaluator.prepare(snapshot, symbolFqn, declarationFile.path)
        } else null
        val offlinePrepared = (offlinePreparation as? JavaMoveClassOfflineAuthorityPreparation.Eligible)?.prepared
        val authorityBlockers = (offlinePreparation as? JavaMoveClassOfflineAuthorityPreparation.Ineligible)
            ?.blockers.orEmpty()
        val semanticSelection = availableSelection ?: offlinePrepared?.selection
        val jdtSelection = semanticSelection?.let { selection ->
            JdtReferenceSelection(
                referencePaths = selection.references.mapTo(linkedSetOf()) { it.path },
                semanticSelection = selection,
            )
        }
        val jdtReferencePaths = jdtSelection?.referencePaths
        if (jdtReferencePaths == null) {
            val unsafeSamePackage = snapshot.files.firstOrNull { file ->
                file.path != declarationFile.path && file.languageId == "java" &&
                    JavaGeneratedSourcePolicy.reason(file) == null &&
                    JavaPackageUtil.extractPackage(file.content) == oldPkg &&
                    !file.content.contains("import $symbolFqn;") &&
                    !file.content.contains(symbolFqn) &&
                    JavaLexer.findOccurrences(file.content, simpleName).isNotEmpty()
            }
            if (unsafeSamePackage != null) {
                return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Lexical fallback cannot prove simple-name ownership in ${unsafeSamePackage.path}; JDT binding evidence is required.",
                    "java.moveClass.lexicalScopeUnsafe",
                ))
            }
        }

        val edits = mutableListOf<FileEdit>()
        val affectedPaths = mutableSetOf<Path>()
        val warnings = mutableListOf<String>()

        // 1. Update package declaration in the declaration file
        edits += updatedDecl
        affectedPaths.add(declarationFile.path)

        // 2. Rename (move) the file to the new package directory
        edits += FileEdit.Rename(declarationFile.path, newRelativePath)
        affectedPaths.add(declarationFile.path)
        affectedPaths.add(newRelativePath)

        // 3. Update all other files. Semantic selection uses exact binding ranges;
        // lexical scanning is retained only for review-only fallback plans.
        for (file in snapshot.files) {
            if (file.path == declarationFile.path || file.languageId != "java" ||
                JavaGeneratedSourcePolicy.reason(file) != null
            ) continue
            val fileEdits = if (jdtSelection != null) {
                bindingDerivedReferenceEdits(
                    file,
                    jdtSelection.semanticSelection.references,
                    symbolFqn,
                    newFqn,
                    oldPkg,
                    targetPackage,
                )
            } else {
                lexicalReferenceEdits(file, symbolFqn, newFqn, oldPkg, targetPackage)
            }
            if (fileEdits.isNotEmpty()) {
                edits += FileEdit.Modify(file.path, fileEdits)
                affectedPaths.add(file.path)
            }
        }

        val workspaceEdit = WorkspaceEdit(edits)
        var crossModuleDiagnosticGate: Pair<List<Diagnostic>, List<Diagnostic>>? = null
        if (request.isCrossModuleMove) {
            val targetOwner = requireNotNull(request.targetOwner)
            val staged = runCatching { WorkspaceEditSimulator.apply(snapshot, workspaceEdit) }.getOrNull()
                ?: return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Cross-module move edit cannot be staged against the captured workspace",
                    "java.moveClass.crossModuleStagingFailed",
                ))
            val stagedOwner = staged.owningBuildSourceRoots(newRelativePath).singleOrNull()
            if (stagedOwner == null || stagedOwner.providerId != targetOwner.providerId ||
                stagedOwner.module.id != targetOwner.module.id ||
                stagedOwner.sourceSet.id != targetOwner.sourceSet.id || stagedOwner.root != targetOwner.root
            ) {
                return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Staged destination no longer has the exact selected build source-root owner",
                    "java.moveClass.crossModuleTargetOwnershipChanged",
                ))
            }
            val stagedSelection = JavaMoveClassTargetAuthorityEvaluator.availableSelection(
                staged,
                newFqn,
                newRelativePath,
            ).selection
            val originalSelection = requireNotNull(availableSelection)
            val stagedBindingsRetained = stagedSelection?.let { stagedSelection ->
                nonImportReferenceCounts(snapshot, originalSelection)?.let { before ->
                    nonImportReferenceCounts(staged, stagedSelection) == before
                }
            } == true
            if (stagedSelection == null || !stagedBindingsRetained) {
                return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Staged cross-module declaration or observer closure does not retain exact JDT bindings",
                    "java.moveClass.crossModuleStagedBindingsUnavailable",
                ))
            }
            val beforeDiagnostics = runCatching { adapter.diagnostics(snapshot) }.getOrNull()
                ?: return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Baseline Java diagnostics are unavailable for cross-module validation",
                    "java.moveClass.crossModuleDiagnosticsUnavailable",
                ))
            val afterDiagnostics = runCatching { adapter.diagnostics(staged) }.getOrNull()
                ?: return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Staged Java diagnostics are unavailable for cross-module validation",
                    "java.moveClass.crossModuleDiagnosticsUnavailable",
                ))
            if (hasIntroducedErrors(beforeDiagnostics, afterDiagnostics, declarationFile.path, newRelativePath)) {
                return withoutAuthority(refused(
                    snapshot,
                    "moveClass",
                    "Cross-module move introduces Java error diagnostics in the staged workspace",
                    "java.moveClass.crossModuleDiagnosticsIntroduced",
                ))
            }
            crossModuleDiagnosticGate = beforeDiagnostics to afterDiagnostics
        }
        val targetAuthorityLease = offlinePrepared?.let { prepared ->
            JavaMoveClassTargetAuthorityEvaluator.complete(
                prepared,
                targetPackage,
                newRelativePath,
                workspaceEdit,
            )
        }
        val semanticEligible = jdtSelection != null && (offlinePrepared == null || targetAuthorityLease != null)
        val frameworkAssessment = JavaFrameworkDetector.assess(declarationFile)
        warnings += if (semanticEligible) {
            "JDT type binding selected ${jdtSelection?.referencePaths?.size} referencing file(s); " +
                "every package/import/FQN edit is binding-derived or structurally consequent."
        } else {
            "JDT type-binding evidence was unavailable or not clean; move uses lexical file scoping. Review carefully."
        }
        if (semanticEligible) {
            val selection = checkNotNull(jdtSelection).semanticSelection
            val closure = selection.closure
            val observers = (closure.sourceSets - closure.owner).map(MoveAuthoritySourceSet::displayName).sorted()
            warnings += "Authoritative dependency-bounded reverse-observer closure: target owner " +
                "${closure.owner.displayName()}; observers " +
                observers.ifEmpty { listOf("none") }.joinToString(", ") + "."
            if (selection.excludedWarningSourceSets.isNotEmpty()) {
                warnings += selection.excludedWarningSourceSets
                    .map(MoveAuthoritySourceSet::displayName)
                    .sorted()
                    .joinToString(", ") +
                    " excluded from the dependency-bounded reverse-observer closure; " +
                    "those JDT warnings did not demote semantic authority."
            }
            warnings += JavaMoveClassCandidateReporter.warnings(snapshot, selection, symbolFqn)
        }
        if (targetAuthorityLease != null) {
            warnings += "Target-scoped Maven moveClass authority lease: reactorStructureStatus=COMPLETE, " +
                "observerClosureStatus=COMPLETE, externalClasspathStatus=OFFLINE_MISSING; " +
                "${targetAuthorityLease.offlineMissingEntries.size + targetAuthorityLease.selectedMissingBinaryRecords.size} " +
                "enumerated leaf absence(s), " +
                "${targetAuthorityLease.candidatesBefore.size} candidate record(s), " +
                "${targetAuthorityLease.retainedDiagnosticsBefore.size} exactly retained diagnostic(s)."
        } else if (authorityBlockers.isNotEmpty()) {
            warnings += "Target-scoped Maven moveClass authority was not leased: ${authorityBlockers.joinToString("; ")}"
        } else if (offlinePrepared != null) {
            warnings += "Target-scoped Maven moveClass authority was not leased because staged binding or diagnostic evidence changed."
        }
        warnings += "String literals, comments, and non-Java text are never edited; reported matches and other " +
            "reflection or annotation-processor output require manual review."
        warnings += frameworkAssessment.warnings("moveClass")

        val plan = PatchPlan(
            operation = "moveClass",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = if (semanticEligible) 0.94 else 0.90,
            requiresUserApproval = true,
            summary = "Move $simpleName from $oldPkg → $targetPackage. ${affectedPaths.size} file(s) affected.",
            affectedFiles = affectedPaths,
            workspaceEdit = workspaceEdit,
            diagnosticsBefore = crossModuleDiagnosticGate?.first
                ?: targetAuthorityLease?.retainedDiagnosticsBefore
                    ?.map(JavaMoveClassRetainedDiagnosticIdentity::toDiagnostic).orEmpty(),
            diagnosticsAfterPreview = crossModuleDiagnosticGate?.second
                ?: targetAuthorityLease?.retainedDiagnosticsStaged
                    ?.map(JavaMoveClassRetainedDiagnosticIdentity::toDiagnostic).orEmpty(),
            warnings = warnings,
            riskLevel = if (frameworkAssessment.hasFindings) RiskLevel.HIGH else RiskLevel.MEDIUM,
            evidence = if (semanticEligible) RefactoringEvidence.JDT_BINDING else RefactoringEvidence.LEXICAL_FALLBACK,
            authorityLease = targetAuthorityLease?.coreLease,
        )
        return JavaMoveClassPreview(plan, targetAuthorityLease)
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun activeReactorPomStructuralRefusal(snapshot: ProjectSnapshot): JavaMoveClassStructuralRefusal? =
        snapshot.modules.mapNotNull { module ->
            val fields = module.languageSettings
            if (fields["java.maven.reactorDescriptor.code"] !=
                JavaMoveClassStructuralRefusal.REACTOR_DESCRIPTOR_MISSING
            ) return@mapNotNull null
            val rangeValue = requireNotNull(fields["java.maven.reactorDescriptor.moduleDeclarationRange"])
            val range = requireNotNull(MODULE_DECLARATION_RANGE.matchEntire(rangeValue)) {
                "Scanner-owned active-reactor module declaration range is malformed: $rangeValue"
            }
            JavaMoveClassStructuralRefusal(
                authorityLayer = JavaMoveClassStructuralRefusalAuthorityLayer.STRUCTURAL_CLOSURE,
                inputKind = JavaMoveClassStructuralRefusalInputKind.valueOf(
                    requireNotNull(fields["java.maven.reactorDescriptor.inputKind"]),
                ),
                module = requireNotNull(fields["java.maven.reactorDescriptor.module"]),
                declaringPom = Path.of(requireNotNull(fields["java.maven.reactorDescriptor.declaringPom"])).normalize(),
                declaringPomContentSha256 =
                    requireNotNull(fields["java.maven.reactorDescriptor.declaringPomSha256"]),
                moduleDeclarationRange = SourceRange(
                    SourcePosition(range.groupValues[1].toInt(), range.groupValues[2].toInt()),
                    SourcePosition(range.groupValues[3].toInt(), range.groupValues[4].toInt()),
                ),
                expectedPath = Path.of(requireNotNull(fields["java.maven.reactorDescriptor.expectedPath"])).normalize(),
                condition = JavaMoveClassStructuralRefusalCondition.valueOf(
                    requireNotNull(fields["java.maven.reactorDescriptor.condition"]),
                ),
                noFollowAbsenceFactSha256 =
                    requireNotNull(fields["java.maven.reactorDescriptor.noFollowAbsenceFactHash"]),
            )
        }.distinct().sortedWith(
            compareBy<JavaMoveClassStructuralRefusal> { it.module }
                .thenBy { it.expectedPath.toString() },
        ).firstOrNull()

    private fun bindingDerivedReferenceEdits(
        file: SourceFile,
        references: List<JdtJavaSemanticReference>,
        oldFqn: String,
        newFqn: String,
        oldPackage: String,
        targetPackage: String,
    ): List<TextEdit> {
        val exactReferences = references.filter { it.path == file.path && !it.recovered }
        if (exactReferences.isEmpty()) return emptyList()
        val content = file.content
        val packageHeader = JavaPackageUtil.readHeader(content) as? JavaPackageHeader.Declared
        val filePackage = packageHeader?.name.orEmpty()
        val oldImports = JavaLexer.extractImports(content).filter { !it.isStatic && it.name == oldFqn }
        val fqnRanges = JavaLexer.findOccurrences(content, oldFqn)
        val edits = linkedMapOf<Pair<SourceRange, String>, TextEdit>()
        exactReferences.forEach { reference ->
            val referenceStart = TextEdits.offsetOf(content, reference.sourceRange.start)
            val referenceEnd = TextEdits.offsetOf(content, reference.sourceRange.end)
            val boundImport = oldImports.singleOrNull { import ->
                referenceStart >= import.startOffset && referenceEnd <= import.endOffset
            }
            if (boundImport != null) {
                val range = if (filePackage == targetPackage) {
                    TextEdits.rangeForOffset(content, boundImport.startOffset, boundImport.endOffset - boundImport.startOffset)
                } else {
                    val nameStart = content.indexOf(boundImport.name, boundImport.startOffset)
                    TextEdits.rangeForOffset(content, nameStart, boundImport.name.length)
                }
                val replacement = if (filePackage == targetPackage) "" else newFqn
                edits.putIfAbsent(range to replacement, TextEdit(range, replacement))
                return@forEach
            }
            val boundFqn = fqnRanges.singleOrNull { range ->
                referenceStart >= range.first && referenceEnd <= range.last + 1
            }
            if (boundFqn != null) {
                val range = TextEdits.rangeForOffset(content, boundFqn.first, boundFqn.last - boundFqn.first + 1)
                edits.putIfAbsent(range to newFqn, TextEdit(range, newFqn))
            }
        }
        if (packageHeader != null && filePackage == oldPackage && oldImports.isEmpty()) {
            val edit = insertImport(content, packageHeader, newFqn)
            edits.putIfAbsent(edit.range to edit.newText, edit)
        }
        return edits.values.sortedWith(compareBy({ it.range.start.line }, { it.range.start.character }))
    }

    /** Imports are binding references too, but this operation creates or rewrites them while preserving uses. */
    private fun nonImportReferenceCounts(
        snapshot: ProjectSnapshot,
        selection: JavaMoveClassSemanticSelection,
    ): Map<Path, Int>? {
        val files = snapshot.files.associateBy { it.path }
        val counts = linkedMapOf<Path, Int>()
        for (reference in selection.references) {
            val content = files[reference.path]?.content ?: return null
            val start = TextEdits.offsetOf(content, reference.sourceRange.start)
            val end = TextEdits.offsetOf(content, reference.sourceRange.end)
            val isImport = JavaLexer.extractImports(content).any { import ->
                start >= import.startOffset && end <= import.endOffset
            }
            if (!isImport) counts[reference.path] = counts.getOrDefault(reference.path, 0) + 1
        }
        return counts
    }

    private fun lexicalReferenceEdits(
        file: SourceFile,
        oldFqn: String,
        newFqn: String,
        oldPackage: String,
        targetPackage: String,
    ): List<TextEdit> {
        val content = file.content
        val packageHeader = JavaPackageUtil.readHeader(content) as? JavaPackageHeader.Declared
        val filePackage = packageHeader?.name.orEmpty()
        val hasOldImport = content.contains("import $oldFqn;")
        val hasFqn = content.contains(oldFqn)
        if (!hasOldImport && !hasFqn) return emptyList()
        val nowInSamePackage = filePackage == targetPackage
        val edits = mutableListOf<TextEdit>()
        val coveredOffsets = mutableSetOf<Int>()
        if (hasOldImport) {
            val importText = "import $oldFqn;"
            val replacement = if (nowInSamePackage) "" else "import $newFqn;"
            JavaLexer.findOccurrences(content, importText).forEach { range ->
                edits += makeEdit(content, range, replacement)
                range.forEach(coveredOffsets::add)
            }
        }
        if (hasFqn) {
            JavaLexer.findOccurrences(content, oldFqn).forEach { range ->
                if (range.first !in coveredOffsets) edits += makeEdit(content, range, newFqn)
            }
        }
        if (packageHeader != null && filePackage == oldPackage && !nowInSamePackage && !hasOldImport) {
            edits += insertImport(content, packageHeader, newFqn)
        }
        return edits.distinct().sortedWith(compareBy({ it.range.start.line }, { it.range.start.character }))
    }

    private data class JdtReferenceSelection(
        val referencePaths: Set<Path>,
        val semanticSelection: JavaMoveClassSemanticSelection,
    )

    private fun rewritePackageDeclaration(
        file: SourceFile,
        header: JavaPackageHeader,
        oldPkg: String,
        newPkg: String,
    ): FileEdit.Modify? {
        val content = file.content
        val edit = when (header) {
            is JavaPackageHeader.Declared -> {
                if (header.name != oldPkg || header.hasUnicodeEscapes) return null
                val range = TextEdits.rangeForOffset(content, header.startOfName, header.endOfName - header.startOfName)
                TextEdit(range, newPkg)
            }
            JavaPackageHeader.Absent -> {
                if (oldPkg.isNotEmpty()) return null
                val newline = lineEnding(content)
                val start = SourcePosition(0, 0)
                TextEdit(SourceRange(start, start), "package $newPkg;$newline$newline")
            }
            JavaPackageHeader.Malformed -> return null
        }
        return FileEdit.Modify(file.path, listOf(edit))
    }

    private fun makeEdit(content: String, range: IntRange, replacement: String): TextEdit {
        val start = TextEdits.positionForOffset(content, range.first)
        val end = TextEdits.positionForOffset(content, range.last + 1)
        return TextEdit(SourceRange(start, end), replacement)
    }

    private fun insertImport(content: String, header: JavaPackageHeader.Declared, fqn: String): TextEdit {
        val end = header.endOfStatement
        val newline = lineEnding(content)
        val existingNewline = when {
            content.startsWith("\r\n", end) -> 2
            content.startsWith("\n", end) -> 1
            else -> 0
        }
        val position = TextEdits.positionForOffset(content, end + existingNewline)
        val prefix = if (existingNewline == 0) newline else ""
        return TextEdit(SourceRange(position, position), "${prefix}import $fqn;$newline")
    }

    private fun lineEnding(content: String): String =
        if (content.indexOf('\n').let { it > 0 && content[it - 1] == '\r' }) "\r\n" else "\n"

    private fun hasIntroducedErrors(
        before: List<Diagnostic>,
        after: List<Diagnostic>,
        oldPath: Path,
        newPath: Path,
    ): Boolean {
        fun identities(diagnostics: List<Diagnostic>, mapNewPathToOld: Boolean): Map<String, Int> =
            diagnostics.asSequence()
                .filter { it.severity == Diagnostic.Severity.ERROR }
                .map { diagnostic ->
                    val path = diagnostic.location?.path?.normalize()?.let { diagnosticPath ->
                        if (mapNewPathToOld && diagnosticPath == newPath.normalize()) oldPath.normalize()
                        else diagnosticPath
                    }?.toString().orEmpty()
                    listOf(
                        diagnostic.code.orEmpty(),
                        diagnostic.category?.name.orEmpty(),
                        diagnostic.message,
                        path,
                    ).joinToString("\u0000")
                }
                .groupingBy { it }
                .eachCount()

        val previous = identities(before, mapNewPathToOld = false)
        val staged = identities(after, mapNewPathToOld = true)
        return staged.any { (identity, count) -> count > (previous[identity] ?: 0) }
    }

    private fun refused(
        snapshot: ProjectSnapshot,
        operation: String,
        reason: String,
        code: String? = null,
    ) = PatchPlan(
        operation = operation,
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = reason,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        warnings = listOf(reason),
        riskLevel = RiskLevel.HIGH,
        refusalCode = code,
    )

    private companion object {
        val MODULE_DECLARATION_RANGE = Regex("(\\d+):(\\d+)-(\\d+):(\\d+)")
    }
}

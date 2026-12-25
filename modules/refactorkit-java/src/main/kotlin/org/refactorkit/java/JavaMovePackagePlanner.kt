package org.refactorkit.java

import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.eclipse.jdt.core.JavaCore
import org.eclipse.jdt.core.dom.AST
import org.eclipse.jdt.core.dom.ASTNode
import org.eclipse.jdt.core.dom.ASTParser
import org.eclipse.jdt.core.dom.ASTVisitor
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration
import org.eclipse.jdt.core.dom.Comment
import org.eclipse.jdt.core.dom.CompilationUnit
import org.eclipse.jdt.core.dom.ExportsDirective
import org.eclipse.jdt.core.dom.ImportDeclaration
import org.eclipse.jdt.core.dom.Javadoc
import org.eclipse.jdt.core.dom.ModuleDeclaration
import org.eclipse.jdt.core.dom.Name
import org.eclipse.jdt.core.dom.OpensDirective
import org.eclipse.jdt.core.dom.PackageDeclaration
import org.eclipse.jdt.core.dom.QualifiedName
import org.eclipse.jdt.core.dom.RequiresDirective
import org.eclipse.jdt.core.dom.StringLiteral
import java.nio.file.Path

/** Typed request for the bounded exact-package Java migration. */
data class JavaMovePackageRequest(
    val fromPackage: String,
    val toPackage: String,
)

/** Preview planner shared by the Java provider and the legacy recipe step. */
class JavaMovePackagePlanner(
    private val adapter: JavaLanguageAdapter = JavaLanguageAdapter(),
) {
    private val referenceAuthority = JavaPackageReferenceAuthority(adapter)

    fun preview(snapshot: ProjectSnapshot, request: JavaMovePackageRequest): PatchPlan {
        val fromPackage = request.fromPackage
        val toPackage = request.toPackage
        if (!JavaPackageUtil.isRelocationPackageName(fromPackage) || !JavaPackageUtil.isRelocationPackageName(toPackage)) {
            return refused(snapshot, "Invalid Java package name: '$fromPackage' -> '$toPackage'.", "java.movePackage.invalidPackageName")
        }
        if (fromPackage == toPackage) {
            return refused(snapshot, "Source and target packages are identical.")
        }

        val javaFiles = snapshot.files.filter {
            it.languageId == "java" && JavaGeneratedSourcePolicy.reason(it) == null
        }.sortedBy { it.path.toString() }
        val units = linkedMapOf<SourceFile, CompilationUnit>()
        for (file in javaFiles) {
            val attributes = snapshot.owningBuildSourceRoots(file.path).singleOrNull()?.sourceSet?.attributes
            val sourceLevel = when (val decision = JavaProjectSourceLevelPolicy.resolve(
                attributes?.get("java.release"), attributes?.get("java.sourceLevel"),
            )) {
                is JavaProjectSourceLevelDecision.Supported -> decision.sourceLevel
                is JavaProjectSourceLevelDecision.Refused -> return refused(snapshot, decision.message, decision.code)
            }
            val unit = parse(file, sourceLevel)
            if (unit.`package`?.name?.fullyQualifiedName == fromPackage &&
                !JavaPackageUtil.isRelocationPackageName(toPackage, sourceLevel)
            ) {
                return refused(
                    snapshot, "Invalid target package for Java $sourceLevel in ${file.path}: $toPackage.",
                    "java.movePackage.invalidPackageName",
                )
            }
            units[file] = unit
        }
        val movedFiles = javaFiles.filter { units.getValue(it).`package`?.name?.fullyQualifiedName == fromPackage }
        if (movedFiles.isEmpty()) {
            return PatchPlan(
                operation = OPERATION,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                summary = "No exact-package Java compilation units to process.",
                affectedFiles = emptySet(),
                workspaceEdit = WorkspaceEdit(),
                evidence = RefactoringEvidence.STRUCTURAL,
            )
        }

        val targetBySource = linkedMapOf<Path, Path>()
        for (file in movedFiles) {
            val target = packageTargetPath(file.path, fromPackage, toPackage)
                ?: return refused(snapshot, "Cannot safely derive a package path for ${file.path}; its path does not match $fromPackage.")
            targetBySource[file.path.normalize()] = target
        }
        val existing = snapshot.files.map { it.path.normalize() }.toSet()
        val movingSources = targetBySource.keys
        val conflict = targetBySource.values.firstOrNull { target -> target in existing && target !in movingSources }
        if (conflict != null || targetBySource.values.toSet().size != targetBySource.size) {
            return refused(snapshot, "Target package conflict: ${conflict ?: "multiple units map to one target path"} already exists.")
        }

        val typeKinds = setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM, Symbol.Kind.RECORD, Symbol.Kind.ANNOTATION)
        val typeSymbols = adapter.buildSymbols(snapshot).symbols.filter { it.kind in typeKinds }
        val declaredTypes = movedFiles.flatMap { file ->
            units.getValue(file).types().filterIsInstance<AbstractTypeDeclaration>().map { it.name.identifier }
        }.toSet()
        val targetTypes = declaredTypes.mapTo(hashSetOf()) { JavaPackageUtil.fqn(toPackage, it) }
        val conflictingType = typeSymbols.firstOrNull { it.id.value in targetTypes }
        if (conflictingType != null) {
            return refused(
                snapshot, "Target Java type ${conflictingType.id.value} is already declared in ${conflictingType.location.path}.",
                "java.movePackage.targetTypeConflict",
            )
        }
        val symbolKinds = typeSymbols
            .filter {
                it.location.path.normalize() in movingSources &&
                    it.id.value.substringBeforeLast('.') == fromPackage
            }
            .groupingBy { it.kind.name.lowercase() }
            .eachCount()
        val sourcePathLiterals = targetBySource.mapNotNull { (source, target) ->
            val oldPath = source.toString().replace('\\', '/')
            val newPath = target.toString().replace('\\', '/')
            val marker = SOURCE_ROOT.find(oldPath) ?: return@mapNotNull null
            val offset = marker.range.first + if (oldPath[marker.range.first] == '/') 1 else 0
            quoted(oldPath.substring(offset)) to quoted(newPath.substring(offset))
        }.toMap()
        val literalReplacements = sourcePathLiterals + (quoted(fromPackage) to quoted(toPackage))
        val workspaceEdit = try {
            planWorkspaceEdit(snapshot, units, request, declaredTypes, literalReplacements, targetBySource)
                .also { JavaMovePackageModuleDirectives.requireNoCompilerRegressions(snapshot, it) }
        } catch (failure: JavaPackageMoveRefusal) {
            return refused(snapshot, failure.message.orEmpty(), failure.code)
        } catch (failure: JavaContextAuthorityException) {
            return refused(snapshot, failure.message.orEmpty(), failure.code)
        }
        val packageInfoCount = movedFiles.count { it.path.fileName.toString() == "package-info.java" }
        val kindSummary = symbolKinds.toSortedMap().entries.joinToString(", ") { "${it.key}=${it.value}" }
            .ifBlank { "types=${declaredTypes.size}" }
        return PatchPlan(
            operation = OPERATION,
            snapshotHash = snapshot.hash,
            confidence = 0.92,
            summary = "Move package $fromPackage -> $toPackage: units=${movedFiles.size}, $kindSummary, package-info=$packageInfoCount.",
            affectedFiles = workspaceEdit.affectedFiles(),
            workspaceEdit = workspaceEdit,
            warnings = listOf(
                "The migration updates Java declarations, imports, qualified references, and exact package-name or moved-source-path string literals. It preserves comments, other literals, and build metadata.",
                "Generated sources and build outputs are excluded from mutation planning.",
            ),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.STRUCTURAL,
        )
    }

    private fun refused(snapshot: ProjectSnapshot, reason: String, code: String? = null) = PatchPlan(
        operation = OPERATION,
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = reason,
        refusalCode = code,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        evidence = RefactoringEvidence.STRUCTURAL,
    )

    private fun packageTargetPath(path: Path, fromPackage: String, toPackage: String): Path? {
        val parent = path.parent ?: return null
        val parentSegments = (0 until parent.nameCount).map { parent.getName(it).toString() }
        val oldSegments = fromPackage.split('.')
        if (parentSegments.size < oldSegments.size || parentSegments.takeLast(oldSegments.size) != oldSegments) return null
        var target = path.root ?: Path.of("")
        parentSegments.dropLast(oldSegments.size).forEach { target = target.resolve(it) }
        toPackage.split('.').forEach { target = target.resolve(it) }
        return target.resolve(path.fileName).normalize()
    }

    private fun parse(file: SourceFile, sourceLevel: Int): CompilationUnit {
        val compliance = if (sourceLevel == 8) JavaCore.VERSION_1_8 else sourceLevel.toString()
        return ASTParser.newParser(AST.getJLSLatest()).apply {
            setKind(ASTParser.K_COMPILATION_UNIT)
            if (file.path.fileName.toString() == "module-info.java") setUnitName("module-info.java")
            setSource(file.content.toCharArray())
            setCompilerOptions(JavaCore.getOptions().also { JavaCore.setComplianceOptions(compliance, it) })
        }.createAST(null) as CompilationUnit
    }

    private fun planWorkspaceEdit(
        snapshot: ProjectSnapshot,
        units: Map<SourceFile, CompilationUnit>,
        request: JavaMovePackageRequest,
        declaredTypes: Set<String>,
        literalReplacements: Map<String, String>,
        targetBySource: Map<Path, Path>,
    ): WorkspaceEdit {
        val moduleNames = JavaMovePackageModuleDirectives.namesToMove(snapshot, units, targetBySource.keys, request)
        val changes = units.map { (file, unit) ->
            collectEdits(file, unit, request, declaredTypes, literalReplacements, moduleNames[file.path].orEmpty())
        }
        val candidates = changes.filter { it.references.isNotEmpty() }.associate { change ->
            change.file.path to change.references.mapTo(mutableSetOf()) { it.site }
        }
        val bindings = referenceAuthority.classify(snapshot, request.fromPackage, candidates)
        val modifications = mutableListOf<FileEdit>()
        val stagedSites = mutableMapOf<Path, Set<JavaPackageTypeSite>>()
        for (change in changes) {
            val file = change.file
            val selected = change.references.filter { reference ->
                when (bindings.getValue(file.path).getValue(reference.site)) {
                    JavaPackageReferenceBinding.PACKAGE_TYPE -> true
                    JavaPackageReferenceBinding.OTHER -> false
                    JavaPackageReferenceBinding.UNRESOLVED -> throw JavaPackageMoveRefusal(
                        "java.movePackage.referenceBindingUnavailable",
                        "Cannot prove which Java declaration a qualified reference selects in ${file.path}.",
                    )
                }
            }
            val replacements = (change.replacements + selected.map { it.qualifier }).sortedBy { it.start }
            if (replacements.isEmpty()) continue
            if (replacements.any { it.intersectsComment }) throw JavaPackageMoveRefusal(
                "java.movePackage.commentedPackageName",
                "A comment interrupts an affected Java package name in ${file.path}.",
            )
            val path = file.path.normalize()
            modifications += FileEdit.Modify(path, replacements.map { it.toTextEdit(file.content) })
            if (selected.isNotEmpty()) {
                stagedSites[targetBySource[path] ?: path] = relocatedTypeSites(selected, replacements)
            }
        }
        val renames = targetBySource.entries.sortedBy { it.key.toString() }
            .map { (source, target) -> FileEdit.Rename(source, target) }
        val edit = WorkspaceEdit(modifications + renames)
        if (stagedSites.isNotEmpty()) {
            val staged = WorkspaceEditSimulator.apply(snapshot, edit)
            val rechecked = referenceAuthority.classify(staged, request.toPackage, stagedSites)
            val changed = rechecked.entries.firstOrNull { (_, sites) ->
                sites.values.any { it != JavaPackageReferenceBinding.PACKAGE_TYPE }
            }
            if (changed != null) throw JavaPackageMoveRefusal(
                "java.movePackage.referenceBindingChanged",
                "A relocated Java reference would no longer select the moved type in ${changed.key}.",
            )
        }
        return edit
    }

    private fun relocatedTypeSites(
        references: List<QualifiedReference>,
        replacements: List<Replacement>,
    ): Set<JavaPackageTypeSite> {
        var index = 0
        var delta = 0
        return references.sortedBy { it.site.offset }.mapTo(linkedSetOf()) { (site) ->
            while (index < replacements.size && replacements[index].end <= site.offset) {
                delta += replacements[index].delta
                index++
            }
            site.copy(offset = site.offset + delta)
        }
    }

    private fun collectEdits(
        file: SourceFile,
        unit: CompilationUnit,
        request: JavaMovePackageRequest,
        declaredTypes: Set<String>,
        literalReplacements: Map<String, String>,
        modulePackageNames: List<Name>,
    ): FileChanges {
        val replacements = mutableListOf<Replacement>()
        val references = mutableListOf<QualifiedReference>()
        val comments = unit.commentList.orEmpty().filterIsInstance<Comment>()
        fun replacement(node: ASTNode, value: String): Replacement {
            val start = node.startPosition
            val end = start + node.length
            val intersects = comments.any { comment ->
                comment.startPosition < end && start < comment.startPosition + comment.length
            }
            return Replacement(start, end, value, intersects)
        }
        replacements += modulePackageNames.map { replacement(it, request.toPackage) }
        unit.accept(object : ASTVisitor() {
            override fun visit(node: PackageDeclaration): Boolean {
                if (node.name.fullyQualifiedName == request.fromPackage) {
                    replacements += replacement(node.name, request.toPackage)
                }
                return true
            }

            override fun visit(node: ImportDeclaration): Boolean {
                if (!node.isStatic && node.isOnDemand && node.name.fullyQualifiedName == request.fromPackage) {
                    replacements += replacement(node.name, request.toPackage)
                    return false
                }
                return true
            }

            override fun visit(node: RequiresDirective): Boolean = false

            override fun visit(node: ExportsDirective): Boolean = false

            override fun visit(node: OpensDirective): Boolean = false

            override fun visit(node: QualifiedName): Boolean {
                val outer = generateSequence(node as ASTNode) { it.parent as? QualifiedName }.last()
                if (outer.parent is PackageDeclaration || outer.locationInParent == ModuleDeclaration.NAME_PROPERTY) return false
                if (node.qualifier.fullyQualifiedName == request.fromPackage && node.name.identifier in declaredTypes) {
                    references += QualifiedReference(
                        JavaPackageTypeSite(node.name.startPosition, node.name.identifier),
                        replacement(node.qualifier, request.toPackage),
                    )
                    return false
                }
                return true
            }

            override fun visit(node: StringLiteral): Boolean {
                val spelling = file.content.substring(node.startPosition, node.startPosition + node.length)
                literalReplacements[spelling]?.let { replacements += replacement(node, it) }
                return false
            }

            override fun visit(node: Javadoc): Boolean = false
        })
        return FileChanges(file, replacements, references)
    }

    private data class FileChanges(
        val file: SourceFile,
        val replacements: List<Replacement>,
        val references: List<QualifiedReference>,
    )

    private data class QualifiedReference(val site: JavaPackageTypeSite, val qualifier: Replacement)

    private data class Replacement(val start: Int, val end: Int, val text: String, val intersectsComment: Boolean) {
        val delta: Int get() = text.length - (end - start)

        fun toTextEdit(content: String): TextEdit = TextEdit(TextEdits.rangeForOffset(content, start, end - start), text)
    }

    private fun quoted(value: String): String = "\"$value\""

    companion object {
        const val OPERATION = "movePackage"
        private val SOURCE_ROOT = Regex("(?:^|/)src/(?:main|test)/java/")
    }
}

package org.refactorkit.java

import org.eclipse.jdt.core.compiler.IProblem
import org.eclipse.jdt.core.dom.CompilationUnit
import org.eclipse.jdt.core.dom.ModulePackageAccess
import org.eclipse.jdt.core.dom.Name
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildSourceRootOwnership
import org.refactorkit.core.DiagnosticEvidence
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.diagnosticsRegression
import java.nio.file.Path

internal class JavaPackageMoveRefusal(val code: String, message: String) : RuntimeException(message)

/** Selects descriptor package names only within the source sets that own the migration. */
internal object JavaMovePackageModuleDirectives {
    fun namesToMove(
        snapshot: ProjectSnapshot,
        units: Map<SourceFile, CompilationUnit>,
        movingPaths: Set<Path>,
        request: JavaMovePackageRequest,
    ): Map<Path, List<Name>> {
        val descriptors = snapshot.files.filter(::isModuleDescriptor)
        if (descriptors.isEmpty()) return emptyMap()

        val movingScopes = movingPaths.flatMap { path -> snapshot.owningJavaBuildSourceRoots(path).map(::scope) }.toSet()
        val remainingPackages by lazy {
            snapshot.files.asSequence()
                .filter { it.languageId == "java" && it.path.normalize() !in movingPaths }
                .map { source -> source to (units[source]?.`package`?.name?.fullyQualifiedName
                    ?: JavaPackageUtil.extractPackage(source.content)) }
                .filter { (_, packageName) -> packageName == request.fromPackage || packageName == request.toPackage }
                .flatMap { (source, packageName) ->
                    snapshot.owningJavaBuildSourceRoots(source.path).map { scope(it) to (source to packageName) }
                }
                .groupBy({ it.first }, { it.second })
        }
        val selectedScopes = mutableSetOf<JavaTypeCompilationScope>()
        val edits = linkedMapOf<Path, List<Name>>()
        for (file in descriptors) {
            val descriptorPath = file.path.normalize()
            val owners = snapshot.owningJavaBuildSourceRoots(descriptorPath)
            if (owners.none { scope(it) in movingScopes }) {
                if (ownsMovedPathWithoutCompleteScope(descriptorPath, movingPaths, owners)) throw unavailable(file)
                continue
            }
            val owner = owners.singleOrNull()?.takeIf { !it.generated && it.modelStatus == BuildModelStatus.AVAILABLE }
                ?: throw unavailable(file)
            val ownerScope = scope(owner)
            if (!selectedScopes.add(ownerScope)) throw unavailable(file)

            val unit = units[file] ?: throw unavailable(file)
            if (unit.problems.any { it.isError && it.id and IProblem.Syntax != 0 }) throw unavailable(file)
            val access = unit.module?.moduleStatements()?.filterIsInstance<ModulePackageAccess>() ?: throw unavailable(file)
            if (access.any { it.name.fullyQualifiedName == request.toPackage }) throw JavaPackageMoveRefusal(
                "java.movePackage.jpmsDestinationVisibilityConflict",
                "The target Java package already has an exports or opens directive in ${file.path}.",
            )
            val names = access.map { it.name }.filter { it.fullyQualifiedName == request.fromPackage }
            if (names.isEmpty()) continue

            val remainingPackage = remainingPackages[ownerScope]?.firstOrNull()
            if (remainingPackage != null) {
                val (source, packageName) = remainingPackage
                val code = if (packageName == request.fromPackage) "java.movePackage.jpmsPackageSplit"
                    else "java.movePackage.jpmsDestinationVisibilityConflict"
                throw JavaPackageMoveRefusal(
                    code,
                    "Moving a Java module directive in ${file.path} would change access to the package of ${source.path}.",
                )
            }
            edits[file.path] = names
        }
        return edits
    }

    fun requireNoCompilerRegressions(
        snapshot: ProjectSnapshot,
        edit: WorkspaceEdit,
    ) {
        if (snapshot.files.none(::isModuleDescriptor)) return
        val staged = WorkspaceEditSimulator.apply(snapshot, edit)
        val diagnostics = JavaLanguageAdapter()
        val savedDiagnostics = diagnostics.diagnostics(snapshot).filter { it.evidence == DiagnosticEvidence.COMPILER }
        val stagedDiagnostics = diagnostics.diagnostics(staged).filter { it.evidence == DiagnosticEvidence.COMPILER }
        val introduced = diagnosticsRegression(savedDiagnostics, stagedDiagnostics)
        val first = introduced.firstOrNull() ?: return
        throw JavaPackageMoveRefusal(
            "java.movePackage.jpmsCompilerRegression",
            "Moving this package introduces ${introduced.size} compiler error(s) in the named-module workspace. " +
                "${first.location?.path}: ${first.message}",
        )
    }

    private fun isModuleDescriptor(file: SourceFile): Boolean =
        file.languageId == "java" && file.path.fileName.toString() == "module-info.java"

    private fun ownsMovedPathWithoutCompleteScope(
        descriptorPath: Path,
        movingPaths: Set<Path>,
        owners: List<BuildSourceRootOwnership>,
    ): Boolean = owners.isEmpty() && descriptorPath.parent?.let { root -> movingPaths.any { it.startsWith(root) } } == true

    private fun unavailable(file: SourceFile) = JavaPackageMoveRefusal(
        "java.movePackage.jpmsDescriptorUnavailable",
        "Cannot prove complete named-module source ownership and syntax for ${file.path}.",
    )

    private fun scope(owner: BuildSourceRootOwnership) = JavaTypeCompilationScope(owner.providerId, owner.module.id, owner.sourceSet.id)
}

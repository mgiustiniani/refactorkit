package org.refactorkit.java

import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModule
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdits

/** Joins an explicit Kotlin DSL declaration to the evaluated Gradle project and source set. */
object GradleKotlinBuildScriptNavigation {
    data class ProjectDependency(
        val configuration: String,
        val targetModuleId: String,
        val range: SourceRange,
    )

    fun settingsReferences(model: BuildModel, sources: Map<String, SourceFile>): Map<String, SourceRange> =
        model.modules.groupBy { it.attributes["gradle.kotlinSettingsScript"] }.flatMap { (path, modules) ->
            val file = sources[path] ?: return@flatMap emptyList()
            val includes = GradleProjectRenameScript.kotlinSettingsIncludes(file.content)
            modules.mapNotNull { module ->
                val location = includes[module.attributes["gradle.projectPath"]] ?: return@mapNotNull null
                module.id to TextEdits.rangeForOffset(file.content, location.first, location.last - location.first + 1)
            }
        }.toMap()

    fun dependencies(model: BuildModel, owner: BuildModule, source: SourceFile): List<ProjectDependency> {
        if (source.content.length > 256 * 1024) return emptyList()
        val path = source.path.fileName.toString()
        val declarations = GradleProjectRenameScript.dependencies(path, source.content, includeProjectAccessors = true)
            ?.takeIf { it.size <= 256 } ?: return emptyList()
        val sameBuild = model.modules.filter { it.attributes["gradle.buildRoot"] == owner.attributes["gradle.buildRoot"] }
            .associateBy { it.attributes["gradle.projectPath"] }
        val accessors = owner.attributes["gradle.projectAccessors"]?.lineSequence()?.associate {
            it.substringBefore('\t') to it.substringAfter('\t')
        }.orEmpty()
        return declarations.mapNotNull { declaration ->
            val projectPath = if (declaration.accessor) accessors[declaration.path] ?: return@mapNotNull null
                else declaration.path
            val direct = owner.attributes["gradle.declaredProjectDependency.${declaration.configuration}"]
                ?.lineSequence()?.any { it == projectPath } == true
            if (!direct) return@mapNotNull null
            val target = sameBuild[projectPath] ?: return@mapNotNull null
            if (target.attributes["gradle.kotlinBuildScript"] == null) return@mapNotNull null
            val sourceSet = if (declaration.configuration.startsWith("test")) "test" else "main"
            val resolved = owner.sourceSets.singleOrNull { it.id == sourceSet }?.moduleDependencies.orEmpty()
            if (resolved.none { it.targetModuleId == target.id }) return@mapNotNull null
            ProjectDependency(declaration.configuration, target.id, TextEdits.rangeForOffset(
                source.content, declaration.range.first, declaration.range.last - declaration.range.first + 1,
            ))
        }
    }
}

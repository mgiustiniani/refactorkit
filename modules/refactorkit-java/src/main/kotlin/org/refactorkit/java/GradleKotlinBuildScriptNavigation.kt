package org.refactorkit.java

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModule
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdits
import java.nio.file.Path

/** Joins explicit Kotlin DSL declarations to the evaluated Gradle model. */
object GradleKotlinBuildScriptNavigation {
    data class ProjectDependency(
        val configuration: String,
        val targetModuleId: String,
        val range: SourceRange,
    )

    fun settingsReferences(model: BuildModel, sources: Map<String, SourceFile>): Map<String, SourceRange> =
        model.modules.groupBy { it.attributes["gradle.kotlinSettingsScript"] }.flatMap { (path, modules) ->
            val file = sources[path] ?: return@flatMap emptyList()
            val includes = GradleProjectRenameScript.kotlinSettingsReferences(file.content)?.modules ?: return@flatMap emptyList()
            modules.mapNotNull { module ->
                val location = includes[module.attributes["gradle.projectPath"]] ?: return@mapNotNull null
                module.id to TextEdits.rangeForOffset(file.content, location.first, location.last - location.first + 1)
            }
        }.toMap()

    data class IncludedBuildReference(val sourcePath: String, val targetPath: String, val range: SourceRange)

    fun includedBuildReferences(
        model: BuildModel, sources: Map<String, SourceFile>, workspaceRoot: Path,
    ): List<IncludedBuildReference> {
        val declarations = model.attributes["gradle.kotlinSettingsBuilds"] ?: return emptyList()
        val builds = Json.parseToJsonElement(declarations).jsonArray.map { it.jsonObject }
        val byRoot = builds.associate { it.getValue("buildRoot").jsonPrimitive.content to it.getValue("settingsPath").jsonPrimitive.content }
        return builds.flatMap { build ->
            val sourcePath = build.getValue("settingsPath").jsonPrimitive.content
            val file = sources[sourcePath] ?: return@flatMap emptyList()
            val includes = GradleProjectRenameScript.kotlinSettingsReferences(file.content)?.includedBuilds ?: return@flatMap emptyList()
            val directory = Path.of(build.getValue("settingsDirectory").jsonPrimitive.content)
            val directRoots = build.getValue("includedBuildRoots").jsonArray.map { it.jsonPrimitive.content }.toSet()
            includes.mapNotNull { include ->
                val path = Path.of(include.path)
                if (path.isAbsolute) return@mapNotNull null
                val resolved = workspaceRoot.resolve(directory).resolve(path)
                val normalized = resolved.normalize()
                if (!normalized.startsWith(workspaceRoot)) return@mapNotNull null
                val root = ProtocolPath.serialize(workspaceRoot.relativize(normalized)).ifEmpty { "." }
                if (root !in directRoots || runCatching { resolved.toRealPath() }.getOrNull() != normalized)
                    return@mapNotNull null
                val target = byRoot[root]?.takeUnless { it == sourcePath } ?: return@mapNotNull null
                if (target !in sources) return@mapNotNull null
                IncludedBuildReference(sourcePath, target,
                    TextEdits.rangeForOffset(file.content, include.range.first, include.range.last - include.range.first + 1))
            }.groupBy(IncludedBuildReference::targetPath).values.mapNotNull { it.singleOrNull() }
        }.takeIf { it.size <= 256 }.orEmpty()
    }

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

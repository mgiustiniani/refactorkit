package org.refactorkit.core

import java.nio.file.Path

/** Compares in-flight unit facts without changing the public snapshot or journal identity. */
internal fun compilationUnitsMatch(first: ProjectSnapshot, second: ProjectSnapshot): Boolean =
    compilationUnits(first) == compilationUnits(second)

private data class UnitOwner(val provider: String, val module: String, val sourceSet: String, val unit: String)

private data class UnitFacts(
    val source: Path,
    val directory: Path,
    val arguments: List<String>,
    val output: String?,
    val fingerprint: String,
    val facets: List<BuildLanguageFacet>,
)

private fun compilationUnits(snapshot: ProjectSnapshot): Map<UnitOwner, UnitFacts> = buildMap {
    snapshot.buildModels.forEach { model ->
        model.modules.forEach { module ->
            module.sourceSets.forEach { sourceSet ->
                sourceSet.compilationUnits.forEach { unit ->
                    put(UnitOwner(model.providerId, module.id, sourceSet.id, unit.id), UnitFacts(
                        unit.sourceFile, unit.workingDirectory, unit.arguments, unit.output,
                        unit.configurationFingerprint, unit.languageFacets.sortedBy { it.languageId },
                    ))
                }
            }
        }
    }
}

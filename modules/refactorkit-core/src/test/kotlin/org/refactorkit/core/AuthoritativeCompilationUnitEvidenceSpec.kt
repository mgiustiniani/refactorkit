package org.refactorkit.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Path

/** REQ-AUTHORITATIVE-DIAGNOSTICS-EVALUATION-003: in-flight unit identity. */
class AuthoritativeCompilationUnitEvidenceSpec : StringSpec({
    "unit ordering does not change the in-flight evidence" {
        val first = unit("first", listOf("clang", "-c", "src/first.c"))
        val second = unit("second", listOf("clang", "-c", "src/second.c"))
        compilationUnitsMatch(snapshot(listOf(first, second)), snapshot(listOf(second, first))) shouldBe true
    }

    "argument ordering changes the in-flight evidence" {
        val first = unit("first", listOf("clang", "-DA", "-DB"))
        val changed = unit("first", listOf("clang", "-DB", "-DA"))
        compilationUnitsMatch(snapshot(listOf(first)), snapshot(listOf(changed))) shouldBe false
    }

    "facet evidence is compared even when the invocation fingerprint agrees" {
        val first = unit("first", listOf("clang", "-c"), "c11")
        val changed = unit("first", listOf("clang", "-c"), "c17")
        first.configurationFingerprint shouldBe changed.configurationFingerprint
        compilationUnitsMatch(snapshot(listOf(first)), snapshot(listOf(changed))) shouldBe false
    }

    "moving a unit to another source set changes the in-flight evidence" {
        val unit = unit("first", listOf("clang", "-c"))
        compilationUnitsMatch(snapshot(listOf(unit), "main"), snapshot(listOf(unit), "test")) shouldBe false
    }
})

private fun unit(id: String, arguments: List<String>, standard: String = "c17"): BuildCompilationUnit {
    val source = Path.of("src/$id.c")
    val directory = Path.of(".")
    val facet = BuildLanguageFacet("c", "native", sourceVersion = standard, evidence = BuildLanguageEvidence.DECLARED)
    return BuildCompilationUnit(id, source, directory, arguments, null, listOf(facet),
        BuildCompilationUnit.fingerprint(source, directory, arguments, null))
}

private fun snapshot(units: List<BuildCompilationUnit>, sourceSetId: String = "main"): ProjectSnapshot {
    val root = Path.of("/workspace")
    val sourceSet = BuildSourceSet(sourceSetId, SourceSetKind.MAIN, compilationUnits = units)
    val model = BuildModel("fixture", BuildModelStatus.AVAILABLE,
        listOf(BuildModule("app", "app", root, listOf(sourceSet))))
    return ProjectSnapshot(Workspace(root), emptyList(), emptyList(), buildModels = listOf(model))
}

package org.refactorkit.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Path

/** REQ-AUTHORITATIVE-DIAGNOSTICS-EVALUATION-001: captured native build facts remain exact. */
class AuthoritativeCompilationUnitsSpec : StringSpec({
    "an evaluation retains the complete captured compilation unit" {
        println("AuthoritativeDiagnosticsEvaluation code source=${AuthoritativeDiagnosticsEvaluation::class.java.protectionDomain.codeSource.location}")
        val fixture = CompilationUnitFixture()
        val captured = fixture.evaluate().snapshot.buildModels.single().modules.single().sourceSets.single()
            .compilationUnits.single()
        captured.id shouldBe "tu-main"
        captured.sourceFile shouldBe fixture.source
        captured.workingDirectory shouldBe fixture.directory
        captured.arguments shouldBe listOf("clang", "-c", "src/main.c", "-DVALUE=7")
        captured.output shouldBe "build/main.o"
        captured.languageFacets.single().sourceVersion shouldBe "c17"
        captured.languageFacets.single().compilerPluginIds shouldBe listOf("plugin-a")
        captured.configurationFingerprint shouldBe fixture.fingerprint
    }

    "an evaluation detaches unit, argument and facet collections" {
        val fixture = CompilationUnitFixture()
        val evaluation = fixture.evaluate()
        val units = evaluation.snapshot.buildModels.single().modules.single().sourceSets.single().compilationUnits
        val captured = units.single()
        fixture.arguments[3] = "-DVALUE=9"
        fixture.facets.clear()
        fixture.units.clear()
        captured.arguments.last() shouldBe "-DVALUE=7"
        captured.languageFacets.single().sourceVersion shouldBe "c17"
        units.size shouldBe 1
        shouldThrow<UnsupportedOperationException> { (units as MutableList).clear() }
        shouldThrow<UnsupportedOperationException> { (captured.arguments as MutableList).clear() }
        shouldThrow<UnsupportedOperationException> { (captured.languageFacets as MutableList).clear() }
        captured.configurationFingerprint shouldBe BuildCompilationUnit.fingerprint(
            captured.sourceFile, captured.workingDirectory, captured.arguments, captured.output,
        )
    }
})

private class CompilationUnitFixture {
    val source: Path = Path.of("src/main.c")
    val directory: Path = Path.of(".")
    val arguments = mutableListOf("clang", "-c", "src/main.c", "-DVALUE=7")
    val facets = mutableListOf(BuildLanguageFacet("c", "native", sourceVersion = "c17",
        compilerPluginIds = listOf("plugin-a"), evidence = BuildLanguageEvidence.DECLARED))
    val fingerprint = BuildCompilationUnit.fingerprint(source, directory, arguments, "build/main.o")
    val units = mutableListOf(BuildCompilationUnit("tu-main", source, directory, arguments,
        "build/main.o", facets, fingerprint))

    fun evaluate(): AuthoritativeDiagnosticsEvaluation {
        val root = Path.of("/workspace")
        val sourceSet = BuildSourceSet("main", SourceSetKind.MAIN, compilationUnits = units)
        val model = BuildModel("fixture", BuildModelStatus.AVAILABLE,
            listOf(BuildModule("app", "app", root, listOf(sourceSet))))
        val snapshot = ProjectSnapshot(Workspace(root), emptyList(), emptyList(), buildModels = listOf(model))
        return AuthoritativeDiagnosticsEvaluation(snapshot, emptyList())
    }
}

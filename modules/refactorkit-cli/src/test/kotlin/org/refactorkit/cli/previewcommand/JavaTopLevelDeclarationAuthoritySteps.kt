package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.jvm.ManagedApplyDiagnosticsGateSelector
import org.refactorkit.kotlin.KotlinLanguageAdapter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JavaTopLevelDeclarationAuthoritySteps {
    private val adapter = JavaLanguageAdapter()
    private val registry = JvmLanguageAdapters.javaRegistry(adapter)
    private val scanner = JavaProjectScanner()
    private val sourceRoot = Path.of("src/main/java/demo")
    private val shared = sourceRoot.resolve("Primary.java")
    private val texts = linkedMapOf(
        sourceRoot.resolve("Inline.java") to "package demo; /* 😀 */ public class Inline { static class Nested {} }\n",
        shared to "package demo;\n\npublic class Primary {} class Companion {}\n",
        sourceRoot.resolve("Single.java") to "package demo;\nclass Single {}\n",
        sourceRoot.resolve("Kinds.java") to
            "package demo; interface Contract {} enum Mode { ON } record Cell(int value) {} @interface Flag {}\n",
        sourceRoot.resolve("Decoys.java") to (
            "package demo; /*\nclass Ghost {}\n*/ @Deprecated class Decoys {\n" +
                "  String text = \"\"\"\nclass TextGhost {}\n\"\"\";\n}\n"
            ),
        Path.of("pom.xml") to """
            <project><modelVersion>4.0.0</modelVersion><groupId>demo</groupId><artifactId>app</artifactId><version>1</version>
              <properties><maven.compiler.release>17</maven.compiler.release></properties>
              <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId>
              <version>3.13.0</version></plugin></plugins></build>
            </project>
        """.trimIndent() + "\n",
    )
    private lateinit var workspace: Path
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var symbols: List<Symbol>
    private lateinit var sharedMoves: List<PatchPlan>
    private lateinit var sharedDeletes: List<PatchPlan>
    private lateinit var soleMove: PatchPlan
    private lateinit var soleDelete: PatchPlan
    private lateinit var rename: PatchPlan

    @Given("a saved Java workspace has compact declarations and types sharing a source file")
    fun capture() {
        workspace = Files.createTempDirectory("rk-java-top-level-declarations-")
        for ((path, text) in texts) {
            val file = workspace.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        snapshot = scanner.scan(workspace)
    }

    @When("the Java registry supplies declaration symbols and previews the selected types")
    fun preview() {
        symbols = assertNotNull(registry.snapshotIndex("java", snapshot)).symbols.filter { '#' !in it.id.value }
        sharedMoves = listOf("Primary", "Companion").map { preview("moveClass", it, mapOf("targetPackage" to "relocated")) }
        sharedDeletes = listOf("Primary", "Companion").flatMap { name ->
            listOf("false", "true").map { force -> preview("safeDelete", name, mapOf("force" to force)) }
        }
        soleMove = preview("moveClass", "Single", mapOf("targetPackage" to "relocated"))
        soleDelete = preview("safeDelete", "Single")
        rename = preview("renameClass", "Companion", mapOf("newName" to "RenamedCompanion"))
    }

    @Then("the index keeps exact top level locations and file operations refuse the shared source")
    fun verifyReadAndFileBoundaries() {
        val expected = mapOf(
            "Inline" to Symbol.Kind.CLASS, "Primary" to Symbol.Kind.CLASS, "Companion" to Symbol.Kind.CLASS,
            "Single" to Symbol.Kind.CLASS, "Contract" to Symbol.Kind.INTERFACE, "Mode" to Symbol.Kind.ENUM,
            "Cell" to Symbol.Kind.RECORD, "Flag" to Symbol.Kind.ANNOTATION, "Decoys" to Symbol.Kind.CLASS,
        )
        assertEquals(expected.mapKeys { "demo.${it.key}" }, symbols.associate { it.id.value to it.kind })
        assertEquals(expected.size, symbols.size)
        for (symbol in symbols) {
            val text = texts.getValue(symbol.location.path)
            val offset = text.indexOf(symbol.name)
            val preceding = text.take(offset)
            val start = SourcePosition(preceding.count { it == '\n' }, offset - preceding.lastIndexOf('\n') - 1)
            assertEquals(start, symbol.location.range.start)
            assertEquals(start.copy(character = start.character + symbol.name.length), symbol.location.range.end)
        }
        val declarationCapability = registry.descriptors().single().capabilities.single { it.operation == "snapshotSymbols" }
        assertEquals(SemanticEvidenceKind.LEXICAL, declarationCapability.evidence)
        for (plan in sharedMoves + sharedDeletes) {
            assertEquals(PatchStatus.REFUSED, plan.status, plan.summary)
            assertEquals("java.${plan.operation}.sourceFileOwnershipUnavailable", plan.refusalCode)
            assertTrue(plan.workspaceEdit.edits.isEmpty())
            assertTrue(plan.affectedFiles.isEmpty())
        }
        assertEquals(PatchStatus.PREVIEW, soleMove.status, soleMove.summary)
        assertEquals(PatchStatus.PREVIEW, soleDelete.status, soleDelete.summary)
        assertEquals(listOf(FileEdit.Delete(sourceRoot.resolve("Single.java"))), soleDelete.workspaceEdit.edits)
        assertEquals(texts, savedInputs())
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
    }

    @Then("the compiler bound rename of the secondary type keeps its file and rolls back exactly")
    fun applyAndRollback() {
        assertEquals(PatchStatus.PREVIEW, rename.status, rename.summary)
        assertEquals(RefactoringEvidence.JDT_BINDING, rename.evidence)
        assertEquals(shared, assertIs<FileEdit.Modify>(rename.workspaceEdit.edits.single()).path)
        val gate = ManagedApplyDiagnosticsGateSelector.select(rename, "java", adapter, KotlinLanguageAdapter()) {
            error("Expected Java diagnostics for this plan")
        }
        val engine = PatchEngine(workspace)
        val applied = assertIs<ApplyResult.Applied>(engine.apply(rename, snapshot, ApplyAuthorization.explicit("story"), gate))
        assertEquals(texts + (shared to texts.getValue(shared).replace("class Companion", "class RenamedCompanion")), savedInputs())
        assertIs<ApplyResult.Applied>(engine.rollback(applied.transaction))
        assertEquals(texts, savedInputs())
        assertEquals(snapshot.hash, scanner.scan(workspace).hash)
    }

    private fun preview(operation: String, name: String, arguments: Map<String, String> = emptyMap()) =
        registry.applyRefactoring("java", RefactoringRequest(operation, SymbolId("demo.$name"), arguments = arguments, snapshot = snapshot))

    private fun savedInputs(): Map<Path, String> = Files.walk(workspace).use { paths ->
        paths.filter(Files::isRegularFile).map(workspace::relativize).toList().filterNot { it.startsWith(".refactorkit") }
            .associateWith { Files.readString(workspace.resolve(it)) }
    }

    @After
    fun cleanup() {
        if (::workspace.isInitialized) workspace.toFile().deleteRecursively()
    }
}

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
import org.refactorkit.core.SymbolId
import org.refactorkit.core.SymbolIndex
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaPackageUtil
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.jvm.ManagedApplyDiagnosticsGateSelector
import org.refactorkit.kotlin.KotlinLanguageAdapter
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JavaPackageSourceAuthoritySteps {
    private val adapter = JavaLanguageAdapter()
    private val registry = JvmLanguageAdapters.javaRegistry(adapter)
    private val scanner = JavaProjectScanner()
    private val subject = Path.of("src/main/java/demo/Subject.java")
    private val caller = Path.of("src/main/java/demo/Caller.java")
    private val protectedSource = Path.of("src/main/java/demo/details/Protected.java")
    private val moved = Path.of("src/main/java/relocated/Subject.java")
    private val subjectText = "/*\npackage bait;\n*/\npackage demo; public class Subject {}\n"
    private val callerText = "/*\r\npackage bait;\r\n*/\r\npackage demo;\r\nclass Caller { Subject value; }\r\n"
    private val files = linkedMapOf(
        subject to subjectText,
        caller to callerText,
        protectedSource to "package demo /* protected comment */ . details;\npublic class Protected {}\n",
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
    private lateinit var index: SymbolIndex
    private lateinit var approved: PatchPlan
    private lateinit var refused: PatchPlan

    @Given("saved Java package headers include comment decoys and a comment within a qualified name")
    fun capture() {
        workspace = Files.createTempDirectory("rk-java-package-source-authority-")
        files.forEach { (relative, text) ->
            val file = workspace.resolve(relative)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        snapshot = scanner.scan(workspace)
    }

    @When("the Java registry indexes those declarations and previews a class move")
    fun preview() {
        index = assertNotNull(registry.snapshotIndex("java", snapshot))
        approved = move("demo.Subject")
        refused = move("demo.details.Protected")
    }

    @Then("package symbols and replacement ranges follow the declared tokens and preserve comments")
    fun verifyAuthority() {
        assertEquals(setOf("demo.Subject", "demo.Caller", "demo.details.Protected"),
            index.symbols.map { it.id.value }.filterNot { '#' in it }.toSet())
        assertEquals("demo.parts", JavaPackageUtil.extractPackage("@Scope({\"\"})\npackage demo . parts;"))
        assertEquals("", JavaPackageUtil.extractPackage("/*\npackage bait;\n*/\nclass Unnamed {}"))
        assertEquals(PatchStatus.REFUSED, refused.status, refused.summary)
        assertEquals("java.moveClass.commentedPackageName", refused.refusalCode)
        assertTrue(refused.workspaceEdit.edits.isEmpty())
        assertEquals(PatchStatus.PREVIEW, approved.status, approved.summary)
        assertEquals(RefactoringEvidence.JDT_BINDING, approved.evidence)
        val changes = approved.workspaceEdit.edits.filterIsInstance<FileEdit.Modify>().associateBy { it.path }
        assertEquals(setOf(subject, caller), changes.keys)
        val packageEdit = changes.getValue(subject).textEdits.single()
        val start = TextEdits.offsetOf(subjectText, packageEdit.range.start)
        val end = TextEdits.offsetOf(subjectText, packageEdit.range.end)
        assertEquals(subjectText.indexOf("package demo") + "package ".length, start)
        assertEquals("demo", subjectText.substring(start, end))
        assertEquals("relocated", packageEdit.newText)
        val importEdit = changes.getValue(caller).textEdits.single()
        val offset = TextEdits.offsetOf(callerText, importEdit.range.start)
        assertEquals(callerText.indexOf("class Caller"), offset)
        assertEquals(importEdit.range.start, importEdit.range.end)
        assertEquals("import relocated.Subject;\r\n", importEdit.newText)
        assertEquals(listOf(FileEdit.Rename(subject, moved)), approved.workspaceEdit.edits.filterIsInstance<FileEdit.Rename>())
        assertEquals(files, savedInputs())
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
    }

    @Then("the managed class move compiles with preserved line endings and rolls back exactly")
    fun applyAndRollback() {
        val gate = ManagedApplyDiagnosticsGateSelector.select(approved, "java", adapter, KotlinLanguageAdapter()) {
            error("Expected Java diagnostics for this plan")
        }
        val engine = PatchEngine(workspace)
        val applied = assertIs<ApplyResult.Applied>(engine.apply(approved, snapshot, ApplyAuthorization.explicit("story"), gate))
        val movedInputs = files.toMutableMap()
        movedInputs.remove(subject)
        movedInputs[moved] = subjectText.replace("package demo;", "package relocated;")
        movedInputs[caller] = callerText.replace("class Caller", "import relocated.Subject;\r\nclass Caller")
        assertEquals(movedInputs, savedInputs())
        val output = Files.createTempDirectory("rk-java-package-compile-")
        try {
            val errors = ByteArrayOutputStream()
            val javaFiles = savedInputs().keys.filter { it.toString().endsWith(".java") }
            val args = listOf("--release", "17", "-d", output.toString()) + javaFiles.map { workspace.resolve(it).toString() }
            assertEquals(0, assertNotNull(ToolProvider.getSystemJavaCompiler()).run(null, null, errors, *args.toTypedArray()),
                errors.toString(Charsets.UTF_8))
            assertTrue(Files.isRegularFile(output.resolve("relocated/Subject.class")))
        } finally {
            output.toFile().deleteRecursively()
        }
        assertIs<ApplyResult.Applied>(engine.rollback(applied.transaction))
        assertEquals(files, savedInputs())
        assertEquals(snapshot.hash, scanner.scan(workspace).hash)
    }

    private fun move(symbol: String) = registry.applyRefactoring("java", RefactoringRequest(
        operation = "moveClass", symbolId = SymbolId(symbol), arguments = mapOf("targetPackage" to "relocated"),
        snapshot = snapshot,
    ))

    private fun savedInputs(): Map<Path, String> = Files.walk(workspace).use { paths ->
        paths.filter(Files::isRegularFile).map(workspace::relativize).toList().filterNot { it.startsWith(".refactorkit") }
            .associateWith { Files.readString(workspace.resolve(it)) }
    }

    @After
    fun cleanup() {
        if (::workspace.isInitialized) workspace.toFile().deleteRecursively()
    }
}

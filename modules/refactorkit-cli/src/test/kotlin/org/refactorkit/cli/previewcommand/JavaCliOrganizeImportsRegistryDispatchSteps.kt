package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.FileEdit
import org.refactorkit.core.JournalState
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.TextEdits
import org.refactorkit.core.TransactionLog
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.JvmLanguageAdapters
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JavaCliOrganizeImportsRegistryDispatchSteps {
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalFiles: Map<Path, String>
    private lateinit var expectedFiles: Map<Path, String>
    private lateinit var secondary: Path
    private var output = ""
    private var exitCode = -1

    @Given("the Java registry declares stable structural organize-imports authority")
    fun requireRegisteredOrganizeImportsAuthority() {
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single {
            it.operation == "organizeImports"
        }
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(SemanticEvidenceKind.STRUCTURAL_PARSE, capability.evidence)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
    }

    @Given("a temporary Maven project contains a Java source with an unused import")
    fun createProject() {
        root = Files.createTempDirectory("rk-cli-organize imports,")
        write("pom.xml", """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version>
              <properties><maven.compiler.release>17</maven.compiler.release></properties>
            </project>
        """.trimIndent() + "\n")
        source = root.resolve("src/main/java/com/acme/UsesList.java")
        Files.createDirectories(source.parent)
        Files.writeString(
            source,
            "package com.acme;\nimport java.util.List;\nimport java.util.Map;\npublic class UsesList { List<String> names; }\n",
        )
        originalFiles = sourceFiles()
    }

    @When("the public CLI previews organize-imports for that single source")
    fun previewOrganizeImports() =
        runCli("organize-imports", root.relativize(source).toString())

    @Given("a Maven project contains two Java sources with unused imports")
    fun createProjectWithTwoSources() {
        createProject()
        val relative = "src/main/java/com/acme/UsesMap.java"
        secondary = root.resolve(relative)
        write(relative,
            "package com.acme;\nimport java.util.Map;\nimport java.util.Set;\n" +
                "public class UsesMap { Map<String, String> names; }\n")
        originalFiles = sourceFiles()
        expectedFiles = originalFiles + mapOf(
            root.relativize(source) to Files.readString(source).replace("import java.util.Map;\n", ""),
            root.relativize(secondary) to Files.readString(secondary).replace("import java.util.Set;\n", ""),
        )
    }

    @When("the caller organizes both sources through the Java registry and public CLI")
    fun previewAndApplyBothSources() {
        val primary = root.relativize(source)
        val selected = listOf(primary, secondary, Path.of("./$primary"))
        val snapshot = JavaProjectScanner().scan(root)
        val request = RefactoringRequest(
            operation = "organizeImports",
            arguments = mapOf("files" to JsonArray(selected.map { JsonPrimitive(it.toString()) }).toString()),
            snapshot = snapshot,
        )
        val plan = JvmLanguageAdapters.javaRegistry(JavaLanguageAdapter()).applyRefactoring("java", request)
        assertEquals(PatchStatus.PREVIEW, plan.status, plan.summary)
        assertEquals(snapshot.hash, plan.snapshotHash)
        assertEquals(setOf(primary, root.relativize(secondary)), plan.affectedFiles)
        assertEquals(2, plan.workspaceEdit.edits.size)
        plan.workspaceEdit.edits.forEach { edit ->
            val modification = assertIs<FileEdit.Modify>(edit)
            assertEquals(expectedFiles.getValue(modification.path),
                TextEdits.apply(originalFiles.getValue(modification.path), modification.textEdits))
        }

        val command = listOf("organize-imports") + selected.map(Path::toString)
        runCli(*command.toTypedArray())
        assertEquals(0, exitCode, output)
        assertTrue(output.contains("Organize imports in 2 file(s)."), output)
        assertTrue(output.contains("-import java.util.Map;"), output)
        assertTrue(output.contains("-import java.util.Set;"), output)
        assertEquals(originalFiles, sourceFiles())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))

        runCli(*(command + "--apply").toTypedArray())
        assertEquals(0, exitCode, output)
        assertEquals(expectedFiles, sourceFiles())
    }

    @Then("one approved transaction changes both sources and rollback restores their original bytes")
    fun verifyMultiFileRollback() {
        val journal = TransactionLog(root.resolve(".refactorkit/transactions"))
        val applied = journal.listRecordsReadOnly().single()
        assertEquals(JournalState.APPLIED, applied.state)
        assertEquals("organizeImports", applied.operation)
        runCli("patch", "rollback", applied.transaction.id.value)
        assertEquals(0, exitCode, output)
        assertEquals(originalFiles, sourceFiles())
        assertEquals(JournalState.ROLLED_BACK, journal.listRecordsReadOnly().single().state)
        assertProductionCliRoutesImportsThroughRegistry()
    }

    @Then("the organize-imports result previews the removal without writing source files")
    fun verifyPreview() {
        assertEquals(0, exitCode, output)
        assertTrue(output.contains("Operation: organizeImports"), output)
        assertTrue(output.contains("Status: PREVIEW"), output)
        assertTrue(output.contains("Evidence: JDT_BINDING"), output)
        assertTrue(output.contains("-import java.util.Map;"), output)
        assertTrue(output.contains("import java.util.List;"), output)
        assertEquals(originalFiles, sourceFiles(), "organize-imports preview must not modify source files")
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")), "preview must not create a transaction journal")
        assertProductionCliRoutesImportsThroughRegistry()
    }

    @After
    fun cleanup() {
        if (::root.isInitialized) {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private fun write(path: String, text: String) {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun runCli(vararg args: String) {
        val bytes = ByteArrayOutputStream()
        val previousOut = System.out
        val previousErr = System.err
        try {
            System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
            System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
            exitCode = RefactorKitCli().run(args.toList() + listOf("--root", root.toString()))
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    private fun sourceFiles(): Map<Path, String> = Files.walk(root).use { stream ->
        stream.iterator().asSequence()
            .filter { Files.isRegularFile(it) }
            .filterNot { it.startsWith(root.resolve(".refactorkit")) }
            .associate { root.relativize(it) to Files.readString(it) }
    }

    private fun assertProductionCliRoutesImportsThroughRegistry() {
        val repository = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val source = Files.readString(repository.resolve("modules/refactorkit-cli/src/main/kotlin/org/refactorkit/cli/RefactorKitCli.kt"))
        val helper = source.substringAfter("private fun previewOrganizeImports").substringBefore("// ── rename-member")
        val command = source.substringAfter("private fun cmdOrganizeImports").substringBefore("// ── format-file")
        assertTrue(helper.contains("languageAdapters.applyRefactoring"), "organize-imports must use the language registry")
        assertTrue(helper.contains("operation = \"organizeImports\""), "the registered operation must be selected")
        assertTrue(command.contains("previewOrganizeImports(snap, filePaths)"), "the public command must pass the selected paths")
        assertFalse((helper + command).contains("JavaOrganizeImportsPlanner"), "CLI must dispatch before selecting a planner")
    }
}

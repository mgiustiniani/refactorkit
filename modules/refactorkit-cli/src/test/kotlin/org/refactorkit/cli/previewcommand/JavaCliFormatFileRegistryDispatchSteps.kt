package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.java.JavaAdapterRegistration
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaCliFormatFileRegistryDispatchSteps {
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalFiles: Map<Path, String>
    private var output = ""
    private var exitCode = -1

    @Given("the Java registry declares stable structural format-file authority")
    fun requireRegisteredFormatFileAuthority() {
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single {
            it.operation == "formatFile"
        }
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(SemanticEvidenceKind.STRUCTURAL_PARSE, capability.evidence)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
    }

    @Given("a temporary Maven project contains a Java source selected for formatting")
    fun createProject() {
        root = Files.createTempDirectory("rk-cli-registry-format-file-")
        write("pom.xml", """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version>
              <properties><maven.compiler.release>17</maven.compiler.release></properties>
            </project>
        """.trimIndent() + "\n")
        source = root.resolve("src/main/java/com/acme/Unformatted.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, "package com.acme;\npublic class Unformatted{int value(){return 1;}}\n")
        originalFiles = sourceFiles()
    }

    @When("the public CLI previews format-file for that source")
    fun previewFormatFile() {
        val bytes = ByteArrayOutputStream()
        val previousOut = System.out
        val previousErr = System.err
        try {
            System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
            System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
            exitCode = RefactorKitCli().run(
                listOf("format-file", root.relativize(source).toString(), "--root", root.toString()),
            )
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    @Then("the format-file result is a preview and leaves source bytes unchanged")
    fun verifyPreview() {
        assertEquals(0, exitCode, output)
        assertTrue(output.contains("Operation: formatFile"), output)
        assertTrue(output.contains("Status: PREVIEW"), output)
        assertTrue(output.contains("Evidence: STRUCTURAL"), output)
        assertTrue(output.contains("src/main/java/com/acme/Unformatted.java"), output)
        assertTrue(output.contains("+public class Unformatted {"), output)
        assertTrue(output.contains("+\tint value() {"), output)
        assertEquals(originalFiles, sourceFiles(), "format-file preview must not modify source files")
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")), "preview must not create a transaction journal")
        assertProductionCliRoutesThroughRegistry()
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

    private fun sourceFiles(): Map<Path, String> = Files.walk(root).use { stream ->
        stream.iterator().asSequence()
            .filter { Files.isRegularFile(it) }
            .associate { root.relativize(it) to Files.readString(it) }
    }

    private fun assertProductionCliRoutesThroughRegistry() {
        val repository = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val source = Files.readString(repository.resolve("modules/refactorkit-cli/src/main/kotlin/org/refactorkit/cli/RefactorKitCli.kt"))
        val helper = source.substringAfter("private fun previewFormatFile").substringBefore("// ── rename-member")
        val command = source.substringAfter("private fun cmdFormatFile").substringBefore("// ── safe-delete")
        assertTrue(helper.contains("languageAdapters.applyRefactoring"), "format-file must dispatch through the language registry")
        assertTrue(helper.contains("operation = \"formatFile\""), "format-file must select its registered operation")
        assertTrue(helper.contains("\"file\" to file.toString()"), "the selected file must reach the registered operation")
        assertTrue(command.contains("previewFormatFile(snap, relative)"), "the public command must preserve the resolved relative path")
        assertFalse(command.contains("JavaFormatFilePlanner"), "the CLI must not bypass the registered operation")
    }
}

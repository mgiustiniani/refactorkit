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

class JavaCliSafeDeleteRegistryDispatchSteps {
    private lateinit var root: Path
    private lateinit var originalFiles: Map<Path, String>
    private var output = ""
    private var exitCode = -1
    private var force = false

    @Given("the Java registry declares stable compiler-backed managed safe delete authority")
    fun requireRegisteredSafeDeleteAuthority() {
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single {
            it.operation == "safeDelete"
        }
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(SemanticEvidenceKind.COMPILER, capability.evidence)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
    }

    @Given("a temporary Maven project contains a {string} target type")
    fun createProject(referenceState: String) {
        root = Files.createTempDirectory("rk-cli-registry-safe-delete-")
        write("pom.xml", """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version>
              <properties><maven.compiler.release>17</maven.compiler.release></properties>
            </project>
        """.trimIndent() + "\n")
        write(
            "src/main/java/com/acme/Obsolete.java",
            "package com.acme;\npublic class Obsolete { public int value() { return 1; } }\n",
        )
        if (referenceState == "referenced") {
            write(
                "src/main/java/com/acme/Caller.java",
                "package com.acme;\npublic class Caller { int read() { return new Obsolete().value(); } }\n",
            )
        } else {
            assertEquals("unused", referenceState)
        }
        originalFiles = sourceFiles()
    }

    @When("the public CLI previews safe delete with force {word}")
    fun previewSafeDelete(forceText: String) {
        force = forceText.toBooleanStrict()
        val bytes = ByteArrayOutputStream()
        val previousOut = System.out
        val previousErr = System.err
        try {
            System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
            System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
            val arguments = mutableListOf("safe-delete", "--symbol", "com.acme.Obsolete")
            if (force) arguments += "--force"
            arguments += root.toString()
            exitCode = RefactorKitCli().run(arguments)
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    @Then("the safe delete result is {word} with {string} evidence and no source writes")
    fun verifyResult(expectedStatus: String, expectedEvidence: String) {
        val expectedExitCode = if (expectedStatus == "REFUSED") 1 else 0
        assertEquals(expectedExitCode, exitCode, output)
        assertTrue(output.contains("Operation: safeDelete"), output)
        assertTrue(output.contains("Status: $expectedStatus"), output)
        assertTrue(output.contains("Evidence: ${evidenceName(expectedEvidence)}"), output)
        if (expectedStatus == "REFUSED") {
            assertTrue(output.contains("reference(s) found"), output)
            assertTrue(output.contains("Use --force"), output)
            assertTrue(output.contains("JDT binding evidence"), output)
        } else if (force) {
            assertTrue(output.contains("Forced delete:"), output)
        } else {
            assertTrue(output.contains("delete src/main/java/com/acme/Obsolete.java"), output)
        }
        assertEquals(originalFiles, sourceFiles(), "safe-delete preview must not modify source files")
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

    private fun evidenceName(value: String) = when (value) {
        "JDT binding" -> "JDT_BINDING"
        "structural" -> "STRUCTURAL"
        else -> error("Unknown safe-delete evidence: $value")
    }

    private fun assertProductionCliRoutesThroughRegistry() {
        val repository = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val source = Files.readString(repository.resolve("modules/refactorkit-cli/src/main/kotlin/org/refactorkit/cli/RefactorKitCli.kt"))
        val helper = source.substringAfter("private fun previewSafeDelete").substringBefore("// ── safe-delete")
        val command = source.substringAfter("private fun cmdSafeDelete").substringBefore("// ── patch")
        assertTrue(helper.contains("languageAdapters.applyRefactoring"), "safe delete must dispatch through the language registry")
        assertTrue(helper.contains("operation = \"safeDelete\""), "safe delete must select its registered operation")
        assertTrue(helper.contains("\"force\" to force.toString()"), "the CLI force choice must reach the registered operation")
        assertTrue(command.contains("previewSafeDelete(snap, symbol, force)"), "the public command must preserve the CLI force choice")
        assertFalse(command.contains("JavaSafeDeletePlanner"), "the CLI must not bypass the registered operation")
    }
}

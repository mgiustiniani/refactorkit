package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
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

class JavaCliChangeSignatureRegistryDispatchSteps {
    private lateinit var root: Path
    private lateinit var originalFiles: Map<Path, String>
    private var output = ""
    private var exitCode = -1
    private var expectedPlanOperation = ""

    @Given("the Java registry declares {string} as stable compiler-backed managed authority")
    fun requireRegisteredAuthority(registryOperation: String) {
        expectedPlanOperation = registryOperation
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single {
            it.operation == registryOperation
        }
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(SemanticEvidenceKind.COMPILER, capability.evidence)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)

        val repository = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val source = Files.readString(repository.resolve("modules/refactorkit-cli/src/main/kotlin/org/refactorkit/cli/RefactorKitCli.kt"))
        val route = source.substringAfter("private fun cmdChangeSignature").substringBefore("private fun cmdMoveClass")
        assertTrue(route.contains("languageAdapters.applyRefactoring"), "CLI must dispatch through the registry")
        assertFalse(route.contains("JavaChangeSignaturePlanner("), "CLI must not instantiate the planner directly")
        assertTrue(route.contains("\"$registryOperation\""), "CLI must map the selected operation to its registry capability")
    }

    @And("a temporary Maven project contains binding-clean methods for change signature")
    fun createProject() {
        root = Files.createTempDirectory("rk-cli-registry-change-signature-")
        write("pom.xml", "<project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version></project>\n")
        write(
            "src/main/java/com/acme/Calculator.java",
            """package com.acme;
public class Calculator {
    private long sum(int first, int second) { return first + second; }
    private int discard(int first, int unused) { return first; }
    private long call() { return sum(1, 2) + discard(3, 4); }
}
""",
        )
        originalFiles = sourceFiles()
    }

    @When("the public CLI previews change-signature operation {string} with options {string} for {string}")
    fun previewChangeSignature(cliOperation: String, options: String, symbol: String) {
        val args = mutableListOf("change-signature", "--operation", cliOperation, "--symbol", symbol)
        args += options.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        args += listOf("--root", root.toString())
        val bytes = ByteArrayOutputStream()
        val previousOut = System.out
        val previousErr = System.err
        try {
            System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
            System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
            exitCode = RefactorKitCli().run(args)
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    @Then("the preview for {string} contains {string} without writing files")
    fun verifyPreview(cliOperation: String, expectedText: String) {
        assertEquals(0, exitCode, output)
        assertTrue(output.contains("Operation: $expectedPlanOperation"), output)
        assertTrue(output.contains("Status: PREVIEW"), output)
        assertTrue(output.contains(expectedText), output)
        assertEquals(originalFiles, sourceFiles(), "preview must not write workspace files")
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")), "preview must not create a transaction journal")
        assertTrue(cliOperation.isNotBlank())
    }

    @After
    fun cleanup() {
        if (::root.isInitialized) Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    private fun write(path: String, text: String) {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun sourceFiles(): Map<Path, String> = Files.walk(root).use { stream ->
        stream.iterator().asSequence()
            .filter(Files::isRegularFile)
            .associate { root.relativize(it) to Files.readString(it) }
    }
}

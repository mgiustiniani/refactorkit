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
import kotlin.test.assertTrue

class JavaCliRegistryDispatchSteps {
    private lateinit var root: Path
    private lateinit var originalFiles: Map<Path, String>
    private var output = ""
    private var exitCode = -1

    @Given("the Java registry declares stable compiler-backed managed class rename authority")
    fun requireRegisteredAuthority() {
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single { it.operation == "renameClass" }
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(SemanticEvidenceKind.COMPILER, capability.evidence)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
        assertProductionCliRoutesThroughRegistry()
    }

    @Given("a temporary Maven project contains a class and same-package caller with {string} binding quality")
    fun createProject(binding: String) {
        root = Files.createTempDirectory("rk-cli-registry-rename-")
        write("pom.xml", "<project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version></project>\n")
        val issue = if (binding == "missing") "private MissingDependency dependency;\n" else ""
        write("src/main/java/com/acme/Invoice.java", "package com.acme;\npublic class Invoice {\n public Invoice() {}\n $issue}\n")
        write("src/main/java/com/acme/UseInvoice.java", "package com.acme;\npublic class UseInvoice { Invoice value = new Invoice(); }\n")
        originalFiles = sourceFiles()
    }

    @When("the public CLI previews that class rename")
    fun previewRename() {
        val bytes = ByteArrayOutputStream()
        val previousOut = System.out
        val previousErr = System.err
        try {
            System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
            System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
            exitCode = RefactorKitCli().run(listOf("rename", "--symbol", "com.acme.Invoice", "--to", "Statement", root.toString()))
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    @Then("the preview contains declaration caller and file path changes with {string} evidence without writing files")
    fun verifyPreview(expectedEvidence: String) {
        assertEquals(0, exitCode, output)
        assertTrue(output.contains("Statement.java"), output)
        assertTrue(output.contains("class Statement"), output)
        assertTrue(output.contains("new Statement()"), output)
        assertTrue(output.contains(evidenceText(expectedEvidence)), output)
        assertEquals(originalFiles, sourceFiles(), "preview must not write workspace files")
    }

    @After
    fun cleanup() {
        if (::root.isInitialized) Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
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

    private fun evidenceText(value: String) = when (value) {
        "JDT binding" -> "using JDT binding evidence"
        else -> "rename uses lexical fallback"
    }

    private fun assertProductionCliRoutesThroughRegistry() {
        val repository = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val source = Files.readString(repository.resolve("modules/refactorkit-cli/src/main/kotlin/org/refactorkit/cli/RefactorKitCli.kt"))
        val route = source.substringAfter("private fun previewClassRename").substringBefore("private fun cmdRename")
        val registryDispatch = route.indexOf("languageAdapters.applyRefactoring")
        val evidenceGate = route.indexOf("registeredPlan.refusalCode != \"language.evidenceInsufficient\"")
        val legacyFallback = route.indexOf("JavaRenameClassPlanner(javaAdapter).preview(snapshot, symbol, newName)")
        assertTrue(registryDispatch >= 0, "CLI must dispatch class rename through the registry")
        assertTrue(evidenceGate > registryDispatch, "legacy fallback must only follow the registry's evidence refusal")
        assertTrue(legacyFallback > evidenceGate, "the existing planner must remain behind the evidence gate")
        assertTrue(route.contains("RefactoringEvidence.LEXICAL_FALLBACK"), "only the qualified lexical fallback may be returned")
    }
}

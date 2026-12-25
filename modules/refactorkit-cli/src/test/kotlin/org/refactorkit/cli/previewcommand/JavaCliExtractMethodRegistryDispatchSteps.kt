package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.LanguageAdapter
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaExtractMethodPreview
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JavaCliExtractMethodRegistryDispatchSteps {
    private val sourcePath = Path.of("src/main/java/com/acme/Invoice.java")
    private lateinit var root: Path
    private lateinit var originalFiles: Map<Path, String>
    private var output = ""
    private var exitCode = -1

    @Given("the Java registry declares stable compiler-backed managed extract-method authority")
    fun requireRegisteredAuthority() {
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single {
            it.operation == "extractMethod"
        }
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(SemanticEvidenceKind.COMPILER, capability.evidence)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
    }

    @And("a temporary Maven project contains a complete-line Java selection for extraction")
    fun createProject() {
        root = Files.createTempDirectory("rk-cli-registry-extract-method-")
        write("pom.xml", "<project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version></project>\n")
        write(
            sourcePath.toString(),
            """package com.acme;
public class Invoice {
    public void calculate() {
        System.out.println("alpha");
        System.out.println("beta");
    }
}
""",
        )
        originalFiles = sourceFiles()
    }

    @When("the public CLI previews that extract method selection")
    fun previewExtractMethod() {
        runExtraction()
    }

    private fun runExtraction(vararg flags: String) {
        val bytes = ByteArrayOutputStream()
        val previousOut = System.out
        val previousErr = System.err
        try {
            System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
            System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
            exitCode = RefactorKitCli().run(
                listOf(
                    "extract-method",
                    "--file", sourcePath.toString(),
                    "--start-line", "4",
                    "--end-line", "5",
                    "--method-name", "writeLog",
                    "--root", root.toString(),
                ) + flags,
            )
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    @Then("the preview contains the extracted helper and call without writing files")
    fun verifyPreview() {
        assertEquals(0, exitCode, output)
        assertTrue(output.contains("writeLog();"), output)
        assertTrue(output.contains("private void writeLog()"), output)
        assertTrue(output.contains("PREVIEW"), output)
        assertEquals(originalFiles, sourceFiles(), "preview must not write workspace files")
    }

    @And("the registered lexical preview is computed once and cannot authorize managed Apply")
    fun requireReviewOnly() {
        val java = JavaLanguageAdapter()
        val requests = mutableListOf<RefactoringRequest>()
        val observed = object : LanguageAdapter by java {
            override fun applyRefactoring(request: RefactoringRequest) =
                java.applyRefactoring(request.also { requests.add(it) })
        }
        val registry = LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(java).copy(adapter = observed)))
        val snapshot = JavaProjectScanner().scan(root)
        val review = JavaExtractMethodPreview.preview(registry, snapshot, sourcePath, 4, 5, "writeLog")
        val request = requests.single()
        assertEquals(PatchStatus.PREVIEW, review.status)
        assertEquals(RefactoringEvidence.LEXICAL_FALLBACK, review.evidence)
        assertEquals(snapshot.hash, review.snapshotHash)
        assertEquals("language.evidenceInsufficient", registry.applyRefactoring("java", request).refusalCode)

        runExtraction("--apply")
        assertEquals(1, exitCode, output)
        assertTrue(output.contains("Lexical fallback previews are review-only"), output)
        assertEquals(originalFiles, sourceFiles(), "refused Apply must preserve all workspace files")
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

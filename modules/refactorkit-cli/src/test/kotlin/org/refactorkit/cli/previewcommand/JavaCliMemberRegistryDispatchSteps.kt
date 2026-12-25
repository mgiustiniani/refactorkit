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

class JavaCliMemberRegistryDispatchSteps {
    private lateinit var root: Path
    private lateinit var originalFiles: Map<Path, String>
    private var output = ""
    private var exitCode = -1
    private var requestedNewName = ""

    @Given("the Java registry declares stable compiler-backed managed member rename authority")
    fun requireRegisteredMemberAuthority() {
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single {
            it.operation == "renameMember"
        }
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(SemanticEvidenceKind.COMPILER, capability.evidence)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
    }

    @Given("a temporary Maven project contains a {string} and caller with {string} evidence")
    fun createProject(targetKind: String, bindingCondition: String) {
        root = Files.createTempDirectory("rk-cli-registry-member-")
        write("pom.xml", """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version>
              <properties><maven.compiler.source>17</maven.compiler.source><maven.compiler.target>17</maven.compiler.target></properties>
            </project>
        """.trimIndent() + "\n")
        val missingBinding = bindingCondition == "incomplete"
        when (targetKind) {
            "signed method" -> {
                write(
                    "src/main/java/com/acme/Invoice.java",
                    "package com.acme;\npublic class Invoice { public int calculate(int value) { return value + 1; } }\n",
                )
                write(
                    "src/main/java/com/acme/UseInvoice.java",
                    "package com.acme;\npublic class UseInvoice { int run() { return new Invoice().calculate(41); } }\n",
                )
            }
            "field" -> {
                val unresolved = if (missingBinding) " private MissingDependency dependency;\n" else ""
                write(
                    "src/main/java/com/acme/Invoice.java",
                    "package com.acme;\npublic class Invoice { public int amount = 41;${unresolved}}\n",
                )
                write(
                    "src/main/java/com/acme/UseInvoice.java",
                    "package com.acme;\npublic class UseInvoice { int read() { return new Invoice().amount; } }\n",
                )
            }
            else -> error("Unknown member target kind: $targetKind")
        }
        originalFiles = sourceFiles()
    }

    @When("the public CLI previews member {string} renamed to {string}")
    fun previewMemberRename(selector: String, newName: String) {
        requestedNewName = newName
        val bytes = ByteArrayOutputStream()
        val previousOut = System.out
        val previousErr = System.err
        try {
            System.setOut(PrintStream(bytes, true, Charsets.UTF_8))
            System.setErr(PrintStream(bytes, true, Charsets.UTF_8))
            exitCode = RefactorKitCli().run(
                listOf("rename-member", "--symbol", "com.acme.Invoice#$selector", "--to", newName, root.toString()),
            )
        } finally {
            System.setOut(previousOut)
            System.setErr(previousErr)
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    @Then("the preview includes member declaration and caller edits with {string} without writing source files")
    fun verifyPreview(expectedEvidence: String) {
        assertEquals(0, exitCode, output)
        assertTrue(output.contains(requestedNewName), output)
        assertTrue(output.contains("UseInvoice.java"), output)
        assertTrue(output.contains("Evidence: ${evidenceName(expectedEvidence)}"), output)
        assertEquals(originalFiles, sourceFiles(), "preview must not write workspace files")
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
        else -> "LEXICAL_FALLBACK"
    }

    private fun assertProductionCliRoutesThroughRegistry() {
        val repository = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val source = Files.readString(repository.resolve("modules/refactorkit-cli/src/main/kotlin/org/refactorkit/cli/RefactorKitCli.kt"))
        val route = source.substringAfter("private fun previewMemberRename").substringBefore("private fun previewSafeDelete")
        assertTrue(route.contains("JvmLanguageAdapters.applyJavaRenamePreservingLexicalFallback("))
        assertTrue(route.contains("languageAdapters,"))
        assertTrue(route.contains("operation = \"renameMember\""))
        assertTrue(!route.contains("JavaRenameMemberPlanner"), "CLI must delegate the entire preview")
    }
}

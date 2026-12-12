package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.*
import org.refactorkit.java.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StrictCompilerCursorSteps {
    private var root: Path? = null
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var location: SourceLocation
    private lateinit var registry: LanguageAdapterRegistry
    private lateinit var adapter: JavaLanguageAdapter
    private lateinit var condition: String
    private var selected: CompilerBoundPosition? = null

    @Given("real JDT cursor evidence with the controlled {string} condition")
    fun prepare(case: String) {
        condition = case
        val workspace = Files.createTempDirectory("rk-strict-cursor-").also { root = it }
        write(workspace, "src/main/java/demo/Account.java", "package demo;\npublic class Account { public Account() {} }\n")
        write(workspace, "src/main/java/demo/Client.java", "package demo;\nclass Client { Account value = new Account(); }\n")
        snapshot = JavaProjectScanner().scan(workspace)
        val real = JdtJavaSemanticAnalyzer().analyze(snapshot)
        assertTrue(real.warnings.isEmpty(), real.warnings.toString())
        val target = real.symbols.single { it.qualifiedName == "demo.Account" }
        val reference = real.references.single {
            it.path.toString().endsWith("Client.java") && it.bindingKey == target.bindingKey && it.sourceRange.start.character == 15
        }
        location = if (case == "recovered declaration") SourceLocation(target.path, target.sourceRange)
            else SourceLocation(reference.path, reference.sourceRange)
        val symbols = when (case) {
            "recovered declaration", "recovered target" -> real.symbols.map { if (it == target) it.copy(recovered = true) else it }
            "duplicate target" -> real.symbols + listOf(target.copy(qualifiedName = "demo.OtherAccount"))
            else -> real.symbols
        }
        val references = when (case) {
            "clean reference" -> real.references + listOf(reference)
            "recovered reference" -> real.references.map { if (it == reference) it.copy(recovered = true) else it }
            "duplicate cursor" -> {
                val other = real.symbols.single { it.qualifiedName == "demo.Client" }
                real.references + listOf(reference.copy(bindingKey = other.bindingKey,
                    symbolQualifiedName = other.qualifiedName, symbolKind = other.kind))
            }
            else -> real.references
        }
        val injected = JdtJavaSemanticAnalysisResult(symbols, references, real.warnings, snapshotHash = snapshot.hash)
        adapter = JavaLanguageAdapter(JdtJavaAnalysisCache(analyze = { _, _ -> injected }))
        registry = LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(adapter)))
    }

    @When("the registry selects the strict compiler cursor provider")
    fun select() {
        selected = assertNotNull(registry.compilerPositionQueries("java", "definition")).resolveCompilerPosition(snapshot, location)
    }

    @Then("strict selection admits only clean unique evidence and preserves the legacy query")
    fun verify() {
        if (condition == "clean reference") {
            assertEquals("demo.Account", assertNotNull(selected).symbol.id.value)
            assertEquals(location, selected!!.selected)
            val constructor = SourceLocation(Path.of("src/main/java/demo/Client.java"), SourceRange(
                SourcePosition(1, 35), SourcePosition(1, 42),
            ))
            assertEquals("demo.Account#<init>()", assertNotNull(registry.compilerPositionQueries("java", "definition"))
                .resolveCompilerPosition(snapshot, constructor)?.symbol?.id?.value)
        } else assertNull(selected, condition)
        val legacy = assertNotNull(assertNotNull(registry.positionQueries("java", "definition"))
            .resolveSymbol(snapshot, location).symbol)
        assertEquals("demo.Account", legacy.id.value)
        if (condition in setOf("recovered declaration", "recovered target", "recovered reference", "duplicate target")) {
            assertNull(assertNotNull(registry.compilerReferencesQueries("java"))
                .findCompilerReferences(snapshot, legacy, false), condition)
        }
        val projection = adapter.semanticReferences(snapshot, location, false, 1000) as JavaJdtReferencesProjection.Available
        assertEquals(condition == "clean reference", projection.complete, condition)
    }

    private fun write(root: Path, path: String, text: String) {
        val file = root.resolve(path); Files.createDirectories(file.parent); Files.writeString(file, text)
    }

    @After fun close() { root?.toFile()?.deleteRecursively() }
}

package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SnapshotSymbolQueries
import org.refactorkit.core.SymbolId
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaProjectScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ScopedSymbolQueriesSteps {
    private val registry = LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create()))
    private var workspace: Path? = null
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var definition: SnapshotSymbolQueries
    private lateinit var references: SnapshotSymbolQueries
    private lateinit var search: SnapshotSymbolQueries
    private val symbol = SymbolId("demo.Example")

    @Given("a Java snapshot and a registry with separately admitted symbol reads")
    fun prepare() {
        val root = Files.createTempDirectory("rk-scoped-symbol-").also { workspace = it }
        val source = root.resolve("src/main/java/demo/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, "package demo;\nclass Example {}\n")
        snapshot = JavaProjectScanner().scan(root)
        definition = assertNotNull(registry.scopedSymbolQueries("java", "definition"))
        references = assertNotNull(registry.scopedSymbolQueries("java", "references"))
        search = assertNotNull(registry.scopedSymbolQueries("java", "snapshotSymbolSearch"))
    }

    @When("each admitted provider receives a different symbol operation")
    fun reject() {
        assertFailsWith<UnsupportedOperationException> { definition.findReferences(snapshot, symbol) }
        assertFailsWith<UnsupportedOperationException> { definition.searchSymbols(snapshot, "Example") }
        assertFailsWith<UnsupportedOperationException> { references.findSymbol(snapshot, symbol) }
        assertFailsWith<UnsupportedOperationException> { references.searchSymbols(snapshot, "Example") }
        assertFailsWith<UnsupportedOperationException> { search.findSymbol(snapshot, symbol) }
        assertFailsWith<UnsupportedOperationException> { search.findReferences(snapshot, symbol) }
    }

    @Then("it refuses the mismatched call and its declared operation remains available")
    fun verify() {
        assertEquals(symbol, assertNotNull(definition.findSymbol(snapshot, symbol)).id)
        val legacy = assertNotNull(registry.symbolQueries("java", "references"))
        assertEquals(symbol, assertNotNull(legacy.findSymbol(snapshot, symbol)).id)
        assertTrue(references.findReferences(snapshot, symbol).isEmpty())
        assertTrue(search.searchSymbols(snapshot, "Example").any { it.id == symbol })
    }

    @After
    fun close() {
        workspace?.toFile()?.deleteRecursively()
    }
}

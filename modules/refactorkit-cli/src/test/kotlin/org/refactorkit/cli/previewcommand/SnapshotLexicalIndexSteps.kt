package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaProjectScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotLexicalIndexSteps {
    private val registration = JavaAdapterRegistration.create()
    private val registry = LanguageAdapterRegistry(listOf(registration))
    private var workspace: Path? = null
    private lateinit var snapshot: org.refactorkit.core.ProjectSnapshot
    private lateinit var source: Path
    private lateinit var result: org.refactorkit.core.SymbolIndex
    private val content = "package demo;\nclass Example { int value; }\n"

    @Given("a registered Java adapter with a saved lexical symbol index")
    fun prepare() {
        val root = Files.createTempDirectory("rk-lexical-index-").also { workspace = it }
        source = root.resolve("src/main/java/demo/Example.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, content)
        snapshot = JavaProjectScanner().scan(root)
    }

    @When("a consumer requests the lexical index through the language registry")
    fun query() {
        result = assertNotNull(registry.snapshotIndex("java", snapshot))
    }

    @Then("the returned index preserves Java declarations and refuses unqualified capabilities")
    fun verify() {
        assertEquals(registration.adapter.buildSymbols(snapshot), result)
        assertTrue(result.symbols.any { it.name == "Example" })
        val capability = registration.descriptor.capabilities.single { it.operation == "snapshotSymbols" }
        assertEquals(CapabilityStability.STRUCTURAL, capability.stability)
        assertEquals(SemanticEvidenceKind.LEXICAL, capability.evidence)
        assertEquals("java-lexical-index", capability.backend)
        listOf(null, CapabilityStability.REFUSED, CapabilityStability.NOT_APPLICABLE).forEach { stability ->
            val altered = registration.descriptor.capabilities.mapNotNull {
                if (it.operation != "snapshotSymbols") it else stability?.let { state -> it.copy(stability = state) }
            }
            val candidate = LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(
                registration.descriptor.copy(capabilities = altered), registration.adapter,
            )))
            assertNull(candidate.snapshotIndex("java", snapshot))
        }
        assertNull(registry.snapshotIndex("unknown", snapshot))
        assertNull(registry.symbolQueries("java", "snapshotSymbols"))
        assertNull(registry.positionQueries("java", "snapshotSymbols"))
        assertEquals(content, Files.readString(source))
    }

    @After
    fun close() {
        workspace?.toFile()?.deleteRecursively()
    }
}

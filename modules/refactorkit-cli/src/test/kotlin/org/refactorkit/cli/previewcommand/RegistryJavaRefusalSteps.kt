package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Workspace
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaLanguageAdapter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RegistryJavaRefusalSteps {
    private lateinit var root: Path
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var direct: PatchPlan
    private lateinit var routed: PatchPlan
    private val source = "class Example { int value() { return 7; } }\n"
    private var adapter: JavaLanguageAdapter? = null

    @Given("a saved Java source and its registered JDT adapter")
    fun prepare() {
        root = Files.createTempDirectory("rk-registry-java-refusal-")
        Files.writeString(root.resolve("Example.java"), source)
        snapshot = ProjectSnapshot(Workspace(root), emptyList(), listOf(SourceFile(Path.of("Example.java"), source, "java")))
        adapter = JavaLanguageAdapter()
    }

    @When("inline variable is requested without a selected Java file")
    fun request() {
        val request = RefactoringRequest("inlineVariable", arguments = mapOf("languageId" to "java"), snapshot = snapshot)
        val provider = requireNotNull(adapter)
        direct = provider.applyRefactoring(request)
        routed = LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(provider))).applyRefactoring(request)
    }

    @Then("the registry preserves the planner refusal and saved bytes")
    fun verify() {
        assertEquals(PatchStatus.REFUSED, direct.status)
        assertEquals("java.inlineVariable.unsupported", direct.refusalCode)
        assertEquals(direct.copy(id = routed.id), routed)
        assertEquals(source, Files.readString(root.resolve("Example.java")))
        assertTrue(!Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @After
    fun cleanup() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
        adapter?.clearSemanticCache()
    }
}

package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.JournalState
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.TransactionLog
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaCreateMavenModulePlanner
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.java.JavaRenameMavenModulePlanner
import org.refactorkit.java.recipe.RecipeDefinition
import org.refactorkit.java.recipe.RecipeEngine
import org.refactorkit.java.recipe.RecipeResult
import org.refactorkit.java.recipe.StepDef
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JavaRecipeAuthoritySteps {
    private val fixture = JavaRecipeAuthorityFixture()

    @Given("a disposable Maven recipe reactor with an existing Java child")
    fun createReactor() = fixture.createReactor()

    @When("the Java recipe requests {string} with {string}")
    fun runRecipe(operation: String, otherStep: String) = fixture.runRecipe(operation, otherStep)

    @Then("the recipe has {string} consistent with the Maven child authority")
    fun verifyAuthority(outcome: String) = fixture.verifyAuthority(outcome)

    @Then("the recipe leaves the expected disk and journal state for {string}")
    fun verifyFiles(outcome: String) = fixture.verifyFiles(outcome)

    @After
    fun close() = fixture.close()
}

private class JavaRecipeAuthorityFixture : AutoCloseable {
    private data class DiskImage(val files: Map<Path, List<Byte>>, val directories: Set<Path>)

    private val scanner = JavaProjectScanner()
    private lateinit var root: Path
    private lateinit var original: DiskImage
    private lateinit var direct: PatchPlan
    private lateinit var expectedFiles: Map<Path, List<Byte>>
    private lateinit var preview: RecipeResult
    private lateinit var apply: RecipeResult
    private val source = Path.of("app/src/main/java/example/App.java")

    fun createReactor() {
        root = Files.createTempDirectory("rk-recipe-maven-authority-")
        Files.writeString(root.resolve("pom.xml"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId>
              <artifactId>parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
              <properties><maven.compiler.release>8</maven.compiler.release></properties>
              <modules>
                <module>app</module>
              </modules>
            </project>
        """.trimIndent() + "\n")
        Files.createDirectory(root.resolve("app"))
        Files.writeString(root.resolve("app/pom.xml"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <parent><groupId>example</groupId><artifactId>parent</artifactId><version>1</version></parent>
              <artifactId>app</artifactId>
            </project>
        """.trimIndent() + "\n")
        Files.createDirectories(root.resolve(source).parent)
        Files.writeString(root.resolve(source), "package example;\npublic class App{public int count(){return 1;}}\n")
        original = diskImage()
    }

    fun runRecipe(operation: String, otherStep: String) {
        val snapshot = scanner.scan(root)
        val module = when (operation) {
            "createMavenModule" -> {
                direct = JavaCreateMavenModulePlanner().preview(snapshot, "reports", Path.of("pom.xml"))
                StepDef(operation, mapOf("moduleName" to "reports", "parentPom" to "pom.xml"))
            }
            "renameMavenModule" -> {
                direct = JavaRenameMavenModulePlanner().preview(snapshot, "app", "reports", "reports")
                StepDef(operation, mapOf("oldModuleDir" to "app", "newModuleDir" to "reports", "newArtifactId" to "reports"))
            }
            else -> error("Unknown Maven fixture operation: $operation")
        }
        assertEquals(PatchStatus.PREVIEW, direct.status, direct.summary)
        assertNotNull(direct.authorityLease)
        val formatting = StepDef("formatFile", mapOf("file" to source.toString()))
        val steps = when (otherStep) {
            "summary" -> listOf(StepDef("summarizePatch"), module, StepDef("summarizePatch"))
            "format before" -> listOf(formatting, module)
            "format after" -> listOf(module, formatting)
            else -> error("Unknown supplemental recipe step: $otherStep")
        }
        // After rename, the formatter must target the staged path and propose a genuine second edit.
        val recipeSteps = if (operation == "renameMavenModule" && otherStep == "format after") {
            listOf(module, formatting.copy(params = mapOf("file" to "reports/src/main/java/example/App.java")))
        } else steps
        val recipe = RecipeDefinition("java.retained-maven-child", "Retained Maven child", steps = recipeSteps)
        val engine = RecipeEngine()
        expectedFiles = WorkspaceEditSimulator.apply(snapshot, direct.workspaceEdit).trackedFiles.associate {
            it.path to it.content.toByteArray(Charsets.UTF_8).toList()
        }
        preview = engine.run(recipe, emptyMap(), root, dryRun = true)
        assertEquals(original, diskImage())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
        apply = engine.run(recipe, emptyMap(), root, dryRun = false)
    }

    fun verifyAuthority(outcome: String) {
        if (outcome == "refused") {
            listOf(preview, apply).forEach { result ->
                val refused = assertIs<RecipeResult.Failed>(result)
                assertTrue(refused.reason.startsWith("recipe.childAuthorityCompositionUnsupported:"), refused.reason)
                assertNull(refused.recipePlan)
                assertTrue(refused.stepPlans.all { it.plan == null })
            }
            return
        }
        assertEquals("applied", outcome)
        val review = assertIs<RecipeResult.Preview>(preview)
        val applied = assertIs<RecipeResult.Applied>(apply)
        for (result in listOf(review, applied)) {
            val retained = assertNotNull(result.recipePlan)
            assertSame(result.stepPlans.single { it.plan != null }.plan, retained)
            assertEquals(direct.operation, retained.operation)
            assertEquals(direct.snapshotHash, retained.snapshotHash)
            assertEquals(direct.evidence, retained.evidence)
            assertEquals(direct.workspaceEdit, retained.workspaceEdit)
            assertEquals(direct.authorityLease?.evidenceHash, retained.authorityLease?.evidenceHash)
            assertEquals(direct.authorityLease?.workspaceEditSha256, retained.authorityLease?.workspaceEditSha256)
        }
    }

    fun verifyFiles(outcome: String) {
        if (outcome == "refused") {
            assertEquals(original, diskImage())
            assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
            return
        }
        val applied = assertIs<RecipeResult.Applied>(apply)
        assertEquals(expectedFiles, diskImage().files)
        assertTrue(Files.isRegularFile(root.resolve("reports/pom.xml")))
        val renamed = direct.operation == JavaRenameMavenModulePlanner.OPERATION
        assertEquals(!renamed, Files.isRegularFile(root.resolve("app/pom.xml")))
        val log = TransactionLog(root.resolve(".refactorkit/transactions"))
        val record = log.listRecords().single()
        assertEquals(applied.transactionIds.single(), record.transaction.id.value)
        assertEquals(JournalState.APPLIED, record.state)
        assertEquals(direct.operation, record.operation)
        assertEquals(applied.recipePlan.id, record.transaction.planId)
        assertEquals(direct.snapshotHash, record.preSnapshotHash)
        assertEquals(scanner.scan(root).hash, record.postSnapshotHash)
        assertEquals(direct.workspaceEdit, record.forwardEdit)
        assertIs<ApplyResult.Applied>(PatchEngine(root).rollback(record.transaction))
        assertEquals(JournalState.ROLLED_BACK, log.loadRecord(record.transaction.id)?.state)
        assertEquals(original, diskImage())
        assertEquals(direct.snapshotHash, scanner.scan(root).hash)
    }

    private fun diskImage(): DiskImage {
        val files = mutableMapOf<Path, List<Byte>>()
        val directories = mutableSetOf<Path>()
        Files.walk(root).use { paths ->
            paths.forEach { path ->
                val relative = root.relativize(path)
                if (!relative.startsWith(".refactorkit")) {
                    if (Files.isDirectory(path)) directories.add(relative)
                    else files[relative] = Files.readAllBytes(path).toList()
                }
            }
        }
        return DiskImage(files, directories)
    }

    override fun close() {
        if (::root.isInitialized) {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}

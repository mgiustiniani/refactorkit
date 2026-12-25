package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonPrimitive
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.JournalState
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.TransactionLog
import org.refactorkit.core.TransactionId
import org.refactorkit.java.recipe.RecipeEngine
import org.refactorkit.java.recipe.RecipeLoader
import org.refactorkit.java.recipe.RecipeResult
import org.refactorkit.java.recipe.StepDef
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JavaRecipeRegistrySteps {
    private val fixture = JavaRecipeRegistryFixture()

    @Given("a saved Java project for recipe registry case {string}")
    fun createProject(case: String) = fixture.createProject(case)

    @When("the Java recipe registry case is previewed and run")
    fun runRecipe() = fixture.runRecipe()

    @Then("the recipe registry case preserves its staged effects and managed boundary")
    fun verifyRecipe() = fixture.verifyRecipe()

    @After
    fun close() = fixture.close()
}

private class JavaRecipeRegistryFixture : AutoCloseable {
    private data class Case(
        val sources: Map<String, String>,
        val steps: List<StepDef>,
        val operations: List<String>,
        val leaseRequired: Boolean = false,
        val reviewOnly: Boolean = false,
        val postimages: Map<String, List<String>> = emptyMap(),
        val absent: Set<String> = emptySet(),
    )

    private val app = "src/main/java/example/App.java"
    private val peer = "src/main/java/example/Peer.java"
    private lateinit var root: Path
    private lateinit var case: Case
    private lateinit var original: Map<Path, List<Byte>>
    private lateinit var preview: RecipeResult.Preview
    private lateinit var apply: RecipeResult

    fun createProject(name: String) {
        case = when (name) {
            "rename and format" -> Case(
                mapOf(app to "package example;\npublic class App{int calculate(int n){return n;} int use(){return calculate(2);}}\n"),
                listOf(
                    step("renameClass", "symbol" to "example.App", "newName" to "Renamed"),
                    step("renameMember", "symbol" to "example.Renamed#calculate(int)", "newName" to "compute"),
                    step("formatFile", "file" to "src/main/java/example/Renamed.java"),
                ),
                listOf("renameClass", "renameMember", "formatFile"),
                postimages = mapOf("src/main/java/example/Renamed.java" to listOf(
                    "public class Renamed {", "int compute(int n) {", "return compute(2);",
                )),
                absent = setOf(app),
            )
            "package and imports" -> Case(
                mapOf(
                    app to "package example;\nimport example.Peer;\npublic class App { Peer peer; }\n",
                    peer to "package example;\nimport example.App;\npublic class Peer { App app; }\n",
                ),
                listOf(step("movePackage", "from" to "example", "to" to "moved"), step("organizeImports")),
                listOf("movePackage", "organizeImports"),
                postimages = mapOf(
                    "src/main/java/moved/App.java" to listOf("package moved;", "Peer peer;"),
                    "src/main/java/moved/Peer.java" to listOf("package moved;", "App app;"),
                ),
                absent = setOf(app, peer),
            )
            "change signature" -> Case(
                mapOf(app to """package example;
                    |public class App {
                    |    private int rename(int n) { return n; }
                    |    private int add(int n) { return n; }
                    |    private int remove(int n, int unused) { return n; }
                    |    private int reorder(int first, String second) { return first + second.length(); }
                    |    private void widen(int n) {}
                    |    private void widenStandalone(int n) {}
                    |    int use() { widen(1); widenStandalone(1); return rename(2) + add(3) + remove(4, 5) + reorder(6, "x"); }
                    |}
                    |""".trimMargin()),
                listOf(
                    signature("rename-parameter", "rename(int)", "name" to "n", "newName" to "value"),
                    signature("add-parameter", "add(int)", "name" to "added", "parameterType" to "int", "default" to "7"),
                    signature("remove-parameter", "remove(int,int)", "name" to "unused"),
                    signature("reorder-parameters", "reorder(int,java.lang.String)", "order" to " second, first "),
                    signature("change-parameter-type", "widen(int)", "name" to "n", "parameterType" to "long"),
                    step("changeParameterType", "symbol" to "example.App#widenStandalone(int)", "name" to "n",
                        "parameterType" to "long"),
                ),
                listOf("renameParameter", "addParameter", "removeParameter", "reorderParameters", "changeParameterType",
                    "changeParameterType")
                    .map { "changeSignature.$it" },
                postimages = mapOf(app to listOf(
                    "rename(int value)", "return value;", "add(int n, int added)", "add(3, 7)",
                    "remove(int n)", "remove(4)", "reorder(String second, int first)", "reorder(\"x\", 6)",
                    "widen(long n)", "widenStandalone(long n)",
                )),
            )
            "safe delete", "safe delete advisory" -> Case(
                mapOf(
                    "app/$app" to "package example;\nclass App {}\n",
                    "library/src/main/java/library/Library.java" to "package library;\npublic class Library {}\n",
                ),
                listOf(step("safeDelete", "symbol" to "example.App")),
                listOf("safeDelete"),
                leaseRequired = name == "safe delete",
                reviewOnly = name == "safe delete advisory",
                absent = setOf("app/$app"),
            )
            "empty import cleanup" -> Case(
                mapOf(app to "package example;\nimport java.util.List;\npublic class App {}\n"),
                listOf(step("organizeImports")),
                listOf("organizeImports"),
            )
            else -> error("Unknown Java recipe registry case: $name")
        }
        root = Files.createTempDirectory("rk-recipe-registry-")
        val pomReference = if (case.reviewOnly) "<class.reference>example.App</class.reference>" else ""
        val reactor = case.leaseRequired || case.reviewOnly
        val modules = if (reactor) {
            """
                <packaging>pom</packaging><modules><module>app</module><module>library</module></modules>
                <build><plugins><plugin>
                  <groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId>
                  <version>3.11.0</version><configuration><release>17</release><proc>none</proc></configuration>
                </plugin></plugins></build>
            """.trimIndent()
        } else ""
        Files.writeString(root.resolve("pom.xml"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>recipe-registry</artifactId><version>1</version>
              $modules
              <properties><maven.compiler.release>8</maven.compiler.release>$pomReference</properties>
            </project>
        """.trimIndent() + "\n")
        if (reactor) {
            for (module in listOf("app", "library")) {
                Files.createDirectory(root.resolve(module))
                Files.writeString(root.resolve("$module/pom.xml"), """
                    <project xmlns="http://maven.apache.org/POM/4.0.0">
                      <modelVersion>4.0.0</modelVersion>
                      <parent><groupId>example</groupId><artifactId>recipe-registry</artifactId><version>1</version>
                        <relativePath>../pom.xml</relativePath>
                      </parent>
                      <artifactId>$module</artifactId>
                    </project>
                """.trimIndent() + "\n")
            }
        }
        case.sources.forEach { (relative, text) ->
            val path = root.resolve(relative)
            Files.createDirectories(path.parent)
            Files.writeString(path, text)
        }
        original = disk()
    }

    fun runRecipe() {
        val engine = RecipeEngine()
        val yaml = buildString {
            appendLine("id: java.registered")
            appendLine("name: Registered Java steps")
            appendLine("steps:")
            case.steps.forEach { step ->
                appendLine("  - type: ${step.type}")
                step.params.forEach { (name, value) -> appendLine("    $name: ${JsonPrimitive(value)}") }
            }
        }
        val recipe = RecipeLoader.load(yaml.byteInputStream())
        val previewResult = engine.run(recipe, emptyMap(), root)
        assertEquals(original, disk())
        assertTrue(journal().listRecords().isEmpty())
        val summary = (previewResult as? RecipeResult.Failed)?.reason.orEmpty()
        preview = assertIs<RecipeResult.Preview>(previewResult, summary)
        apply = engine.run(recipe, emptyMap(), root, dryRun = false)
    }

    fun verifyRecipe() {
        val plans = preview.stepPlans.map { assertNotNull(it.plan) }
        assertEquals(case.operations, plans.map { it.operation })
        assertTrue(plans.all { it.status == PatchStatus.PREVIEW })
        if (case.leaseRequired) {
            assertNotNull(plans.single().authorityLease)
            assertEquals(plans.single(), preview.recipePlan)
        }
        if (case.reviewOnly) {
            assertEquals(RefactoringEvidence.LEXICAL_FALLBACK, plans.single().evidence)
            assertFalse(preview.recipePlan.managedWriteEligible)
            assertNull(plans.single().authorityLease)
            assertIs<RecipeResult.Failed>(apply)
            assertEquals(original, disk())
            assertTrue(journal().listRecords().isEmpty())
            return
        }

        val applied = assertIs<RecipeResult.Applied>(apply, (apply as? RecipeResult.Failed)?.reason.orEmpty())
        if (case.postimages.isEmpty() && case.absent.isEmpty()) {
            assertTrue(preview.recipePlan.workspaceEdit.edits.isEmpty())
            assertTrue(applied.transactionIds.isEmpty())
            assertTrue(journal().listRecords().isEmpty())
            assertEquals(original, disk())
            return
        }

        assertEquals(preview.recipePlan.workspaceEdit, applied.recipePlan.workspaceEdit)
        case.postimages.forEach { (file, snippets) ->
            val text = Files.readString(root.resolve(file))
            snippets.forEach { snippet -> assertTrue(snippet in text, "$file expected $snippet:\n$text") }
            assertFalse(text.lineSequence().any { it.startsWith("import ") }, text)
        }
        case.absent.forEach { assertFalse(Files.exists(root.resolve(it))) }
        assertEquals(original.getValue(Path.of("pom.xml")), Files.readAllBytes(root.resolve("pom.xml")).toList())
        val transactionId = assertNotNull(TransactionId.parseOrNull(applied.transactionIds.single()))
        assertEquals(transactionId, journal().listRecords().single().transaction.id)
        val transaction = assertNotNull(journal().load(transactionId))
        assertIs<ApplyResult.Applied>(PatchEngine(root).rollback(transaction))
        assertEquals(JournalState.ROLLED_BACK, journal().loadRecord(transactionId)?.state)
        assertEquals(original, disk())
    }

    private fun signature(operation: String, method: String, vararg arguments: Pair<String, String>) =
        step("changeSignature", "operation" to operation, "symbol" to "example.App#$method", *arguments)

    private fun step(type: String, vararg arguments: Pair<String, String>) = StepDef(type, mapOf(*arguments))

    private fun journal() = TransactionLog(root.resolve(".refactorkit/transactions"))

    private fun disk(): Map<Path, List<Byte>> = Files.walk(root).use { paths ->
        paths.filter { it.isRegularFile() && !root.relativize(it).startsWith(".refactorkit") }.toList()
            .associate { root.relativize(it) to Files.readAllBytes(it).toList() }
    }

    override fun close() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }
}

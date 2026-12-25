package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.core.JournalState
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.TransactionId
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.lang.module.ModuleDescriptor
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaMovePackageJpmsSteps {
    private lateinit var fixture: NamedPackageFixture
    private var review: Result<JsonObject>? = null
    private var transactionCompleted = false
    private lateinit var recipeArguments: List<String>
    private lateinit var recipeReview: Pair<Int, String>

    @Given("a saved Java module with {string} exports, opens and a service")
    fun create(layout: String) {
        fixture = NamedPackageFixture(layout)
        fixture.compileAndRun("before", false)
    }

    @When("the SDK-bound package move reviews that named module")
    fun reviewModule() {
        review = runCatching { fixture.preview() }
        fixture.assertSourceAndJournalUnchanged()
    }

    @Then("the named module package review is {string}")
    fun verify(result: String) {
        val review = requireNotNull(review)
        if (result == "migrated") {
            val plan = review.getOrThrow()
            assertEquals("PREVIEW", plan.field("status"))
            assertTrue(plan.getValue("diagnosticsAfterPreview").jsonArray.none {
                it.jsonObject.field("severity").equals("ERROR", ignoreCase = true)
            }, plan.toString())
            assertTrue(plan.getValue("affectedFiles").jsonArray.any {
                it.jsonPrimitive.content == "src/main/java/module-info.java"
            })
            fixture.applyCompileAndRollback(plan.field("planId"))
            transactionCompleted = true
        } else {
            val code = when (result) {
                "visibility-conflict" -> "java.movePackage.jpmsDestinationVisibilityConflict"
                "commented-name" -> "java.movePackage.commentedPackageName"
                else -> error("Unknown named module result: $result")
            }
            val failure = review.exceptionOrNull() as? JsonRpcException
                ?: error("Expected $code, received $review")
            assertEquals(JsonRpcErrorCodes.PLAN_REFUSED, failure.code)
            assertEquals(code, failure.data!!.jsonObject.field("refusalCode"))
        }
    }

    @Given("a saved named module package fixture with {string}")
    fun createCompilerFixture(layout: String) {
        fixture = NamedPackageFixture(layout)
        if (layout != "unchanged error") fixture.compile("saved")
    }

    @When("the SDK-bound package move reviews destination {string} in the named module")
    fun reviewDestination(destination: String) {
        review = runCatching { fixture.preview(destination) }
        fixture.assertSourceAndJournalUnchanged()
    }

    @Then("the named module compiler admission is {string}")
    fun verifyCompilerAdmission(outcome: String) {
        val result = requireNotNull(review)
        when (outcome) {
            "new descriptor error refused", "new source error refused" -> {
                val failure = result.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected named-module compiler refusal, received $result")
                assertEquals(JsonRpcErrorCodes.PLAN_REFUSED, failure.code)
                assertEquals("java.movePackage.jpmsCompilerRegression", failure.data!!.jsonObject.field("refusalCode"))
            }
            "clean preview", "existing error preserved" -> {
                val plan = result.getOrThrow()
                assertEquals("PREVIEW", plan.field("status"))
                val errors = plan.getValue("diagnosticsAfterPreview").jsonArray.map { it.jsonObject }
                    .filter { it.field("severity").equals("ERROR", ignoreCase = true) }
                if (outcome == "clean preview") {
                    assertTrue(errors.isEmpty(), errors.toString())
                } else {
                    assertEquals("src/main/java/sample/caller/Broken.java", errors.single().field("file"))
                    assertEquals("COMPILER", errors.single().field("evidence"))
                }
            }
            else -> error("Unknown named module compiler result: $outcome")
        }
    }

    @Given("a saved Java module for a package recipe with {string}")
    fun createRecipeFixture(layout: String) {
        if (layout == "uses logging type") createCompilerFixture(layout) else create(layout)
    }

    @When("the CLI reviews the named module package recipe with {string} for {string}")
    fun reviewRecipe(authority: String, destination: String) {
        recipeArguments = fixture.recipeArguments(authority, destination)
        recipeReview = fixture.runCli(recipeArguments + "--preview")
        fixture.assertSourceAndJournalUnchanged()
    }

    @Then("the CLI named module package recipe has {string}")
    fun verifyRecipe(outcome: String) {
        if (outcome == "compiled and rolled back") {
            assertEquals(0, recipeReview.first, recipeReview.second)
            assertTrue(recipeReview.second.contains("+    exports sample.relocated to java.logging;"), recipeReview.second)
            assertTrue(recipeReview.second.contains("introduced=0"), recipeReview.second)
            fixture.applyAndRollBackRecipe(recipeArguments)
            transactionCompleted = true
        } else {
            val reason = when (outcome) {
                "authority required" -> "JPMS semantic analysis requires configured SDK authority"
                "composition refused" -> "recipe.childAuthorityCompositionUnsupported"
                "visibility refused" -> "java.movePackage.jpmsDestinationVisibilityConflict"
                "compiler error refused" -> "java.movePackage.jpmsCompilerRegression"
                else -> error("Unknown CLI recipe result: $outcome")
            }
            assertEquals(1, recipeReview.first, recipeReview.second)
            assertTrue(recipeReview.second.contains(reason), recipeReview.second)
            val (exit, applied) = fixture.runCli(recipeArguments + "--apply")
            assertEquals(1, exit, applied)
            assertTrue(applied.contains(reason), applied)
        }
    }

    @And("the named module review preserves source and transaction boundaries")
    fun verifyPreservation() {
        if (transactionCompleted) fixture.assertOriginalSources()
        else fixture.assertSourceAndJournalUnchanged()
    }

    @After
    fun close() {
        if (::fixture.isInitialized) fixture.close()
    }
}

private class NamedPackageFixture(layout: String) : AutoCloseable {
    private val scratch = Files.createTempDirectory("rk-package-jpms-")
    private val root = Files.createDirectory(scratch.resolve("project"))
    private val repository = Files.createDirectory(scratch.resolve("maven"))
    private val sdk = Path.of(System.getProperty("java.home"))
    private val daemon = DaemonSession()
    private val descriptor = "src/main/java/module-info.java"
    private val oldPackage = "sample.legacy"
    private val newPackage = "sample.relocated"
    private val compilerFixture = layout in setOf("uses logging type", "exports only", "unchanged error")
    private val exported = if (layout == "commented-export") "sample /* keep marker */ . legacy" else oldPackage
    private val sources = buildMap {
        val descriptorLines = buildList {
            add("module fixture.app {")
            add("    requires java.logging;")
            add("    // sample.legacy remains documentation")
            add("    exports $exported to java.logging;")
            add("    opens $oldPackage to java.base;")
            if (!compilerFixture) {
                add("    uses $oldPackage.Work;")
                add("    provides $oldPackage.Work with $oldPackage.Impl;")
            } else if (layout == "uses logging type") {
                add("    uses java.util.logging.Logger;")
            }
            add("}")
            add("")
        }
        put(descriptor, descriptorLines.joinToString("\r\n"))
        if (compilerFixture) {
            put("src/main/java/sample/legacy/Logger.java", "package sample.legacy; public final class Logger {}\n")
        } else {
            put("src/main/java/sample/legacy/Work.java", "package sample.legacy; public interface Work { int value(); }\n")
            put("src/main/java/sample/legacy/Impl.java",
                "package sample.legacy; public final class Impl implements Work { public int value() { return 73; } }\n")
            put("src/main/java/sample/caller/Main.java", """
            package sample.caller;
            import sample.legacy.Work;
            public class Main {
                public static void main(String[] args) {
                    System.out.println(java.util.ServiceLoader.load(Work.class).findFirst().orElseThrow().value());
                }
            }
            """.trimIndent() + "\n")
        }
        if (layout == "unchanged error") put("src/main/java/sample/caller/Broken.java",
            "package sample.caller; public class Broken { MissingType value; }\n")
        if (layout == "destination-occupied") put(
            "src/main/java/sample/relocated/Other.java",
            "package sample.relocated; public final class Other {}\n",
        )
        put("pom.xml", """
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId><artifactId>app</artifactId>
              <version>1</version><properties><maven.compiler.release>21</maven.compiler.release></properties>
              <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version></plugin></plugins></build>
            </project>
        """.trimIndent() + "\n")
    }
    private val snapshot: String
    private val context: JsonObject

    init {
        sources.forEach { (relative, content) ->
            val path = root.resolve(relative)
            Files.createDirectories(path.parent)
            Files.writeString(path, content)
        }
        snapshot = rpc("project.open") {
            put("root", root.toString())
            put("mavenRepository", repository.toString())
        }.field("snapshotHash")
        val view = rpc("project.context.aggregate") {
            put("expectedSnapshotHash", snapshot)
            put("sdkHome", sdk.toString())
        }
        assertEquals("available", view.field("status"), view.toString())
        context = buildJsonObject {
            put("sdkHome", sdk.toString())
            put("expectedContextHash", view.field("contextHash"))
            put("contextSchemaVersion", view.field("schemaVersion"))
        }
    }

    fun preview(destination: String = newPackage): JsonObject = rpc("refactor.preview") {
        put("operation", "movePackage")
        put("languageId", "java")
        put("expectedSnapshotHash", snapshot)
        put("javaContext", context)
        put("arguments", buildJsonObject {
            put("fromPackage", oldPackage)
            put("toPackage", destination)
        })
    }

    fun applyCompileAndRollback(planId: String) {
        val applied = rpc("refactor.apply") {
            put("planId", planId)
            put("expectedSnapshotHash", snapshot)
            put("javaContext", context)
        }
        assertEquals("applied", applied.field("status"))
        assertMovedSources()
        compileAndRun("applied", true)
        val rollback = rpc("patch.rollback") {
            put("transactionId", applied.field("transactionId"))
            put("expectedSnapshotHash", applied.field("snapshotHash"))
            put("javaContext", context)
        }
        assertEquals("rolledBack", rollback.field("status"))
        assertEquals(snapshot, rollback.field("snapshotHash"))
        compileAndRun("restored", false)
    }

    fun recipeArguments(authority: String, destination: String): List<String> {
        val recipe = scratch.resolve("move-package.yml")
        Files.writeString(recipe, buildString {
            appendLine("id: java.cli-named-package-move")
            appendLine("name: Move a named module package")
            appendLine("language: java")
            appendLine("steps:")
            appendLine("  - type: movePackage")
            appendLine("    from: $oldPackage")
            appendLine("    to: $destination")
            if (authority == "additional change") {
                appendLine("  - type: formatFile")
                appendLine("    file: src/main/java/sample/caller/Main.java")
            }
            appendLine("  - type: runDiagnostics")
            appendLine("    strict: true")
            appendLine("  - type: summarizePatch")
        })
        val command = listOf("recipe", "run", recipe.toString(), "--root", root.toString())
        return if (authority == "missing SDK") command else command + listOf("--jdk-home", sdk.toString())
    }

    fun runCli(arguments: List<String>): Pair<Int, String> = synchronized(RefactorKitCli::class.java) {
        val stdout = System.out
        val stderr = System.err
        val capture = ByteArrayOutputStream()
        PrintStream(capture, true, Charsets.UTF_8).use { stream ->
            try {
                System.setOut(stream)
                System.setErr(stream)
                val code = RefactorKitCli().run(arguments)
                code to capture.toString(Charsets.UTF_8)
            } finally {
                System.setOut(stdout)
                System.setErr(stderr)
            }
        }
    }

    fun applyAndRollBackRecipe(arguments: List<String>) {
        val (exit, output) = runCli(arguments + "--apply")
        assertEquals(0, exit, output)
        val rawId = output.lineSequence().single { it.startsWith("Transaction ID: ") }.substringAfter(": ")
        val id = requireNotNull(TransactionId.parseOrNull(rawId))
        val log = TransactionLog(root.resolve(".refactorkit/transactions"))
        val applied = requireNotNull(log.loadRecord(id))
        assertEquals(JournalState.APPLIED, applied.state)
        assertEquals("java-project-context-v1", applied.authorityAttributes["rollbackAuthorityProvider"])
        assertMovedSources()
        compileAndRun("applied", true)
        val rollback = listOf("patch", "rollback", rawId, "--root", root.toString())
        val sdkOption = listOf("--jdk-home", sdk.toString())
        for ((flags, reason) in listOf(
            emptyList<String>() to "Protected transaction requires its original rollback authority",
            listOf("--jdk-home", scratch.toString()) to "java.context.contextStale",
            (sdkOption + "--force") to "rollback.forceAuthorityUnsupported",
        )) {
            val (rejected, detail) = runCli(rollback + flags)
            assertEquals(1, rejected, detail)
            assertTrue(detail.contains(reason), detail)
            assertEquals(JournalState.APPLIED, log.loadRecord(id)?.state)
            assertMovedSources()
        }
        val caller = root.resolve("src/main/java/sample/caller/Main.java")
        val postImage = Files.readString(caller)
        val externalEdit = postImage + "\n// external saved edit\n"
        Files.writeString(caller, externalEdit)
        val (conflicted, detail) = runCli(rollback + sdkOption)
        assertEquals(1, conflicted, detail)
        assertTrue(detail.contains("rollback.conflict"), detail)
        assertEquals(externalEdit, Files.readString(caller))
        assertEquals(JournalState.APPLIED, log.loadRecord(id)?.state)
        Files.writeString(caller, postImage)
        val (rolled, result) = runCli(rollback + sdkOption)
        assertEquals(0, rolled, result)
        assertEquals(JournalState.ROLLED_BACK, log.loadRecord(id)?.state)
        assertOriginalSources()
        compileAndRun("restored", false)
    }

    private fun assertMovedSources() {
        val expected = sources.map { (path, text) ->
            path.replace("/sample/legacy/", "/sample/relocated/") to when {
                path == descriptor -> text.replace("exports $oldPackage", "exports $newPackage")
                    .replace("opens $oldPackage", "opens $newPackage")
                    .replace("uses $oldPackage.", "uses $newPackage.")
                    .replace("provides $oldPackage.", "provides $newPackage.")
                    .replace("with $oldPackage.", "with $newPackage.")
                path.endsWith(".java") -> text.replace(oldPackage, newPackage)
                else -> text
            }
        }.toMap()
        assertEquals(expected, projectSources())
    }

    fun compile(phase: String): Path {
        val classes = Files.createDirectory(scratch.resolve(phase))
        val javaFiles = projectSources().keys.filter { it.endsWith(".java") }.sorted()
        run(phase, "javac", listOf("--release", "21", "-d", classes.toString()) + javaFiles)
        return classes
    }

    fun compileAndRun(phase: String, relocated: Boolean) {
        val classes = compile(phase)
        val module = Files.newInputStream(classes.resolve("module-info.class")).use(ModuleDescriptor::read)
        val pkg = if (relocated) newPackage else oldPackage
        assertEquals("fixture.app", module.name())
        assertEquals(setOf(pkg to setOf("java.logging")), module.exports().map { it.source() to it.targets() }.toSet())
        assertEquals(setOf(pkg to setOf("java.base")), module.opens().map { it.source() to it.targets() }.toSet())
        assertEquals(setOf("$pkg.Work"), module.uses())
        assertEquals(setOf("$pkg.Work" to listOf("$pkg.Impl")), module.provides().map { it.service() to it.providers() }.toSet())
        val program = run(phase, "java", listOf("--module-path", classes.toString(), "-m", "fixture.app/sample.caller.Main"))
        assertEquals("73", program.trim())
    }

    private fun run(phase: String, tool: String, arguments: List<String>): String {
        val executable = sdk.resolve("bin").resolve(tool).let {
            if (Files.isExecutable(it)) it else it.resolveSibling("$tool.exe")
        }
        val log = scratch.resolve("$phase-$tool.log")
        val process = ProcessBuilder(listOf(executable.toString()) + arguments)
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("$tool did not exit for $phase")
        }
        val output = Files.readString(log)
        assertEquals(0, process.exitValue(), output)
        return output
    }

    fun assertOriginalSources() = assertEquals(sources, projectSources())

    fun assertSourceAndJournalUnchanged() {
        assertOriginalSources()
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    private fun projectSources(): Map<String, String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) && !root.relativize(it).startsWith(".refactorkit") }.toList()
            .associate { root.relativize(it).joinToString("/") to Files.readString(it) }
    }

    private fun rpc(method: String, parameters: JsonObjectBuilder.() -> Unit): JsonObject =
        daemon.dispatch(method, buildJsonObject(parameters)).jsonObject

    override fun close() {
        daemon.close()
        Files.walk(scratch).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content

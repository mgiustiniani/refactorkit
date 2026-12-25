package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaMovePackageBindingSteps {
    private lateinit var workspace: MovePackageBindingWorkspace
    private lateinit var capturedDestination: MovePackageBindingWorkspace
    private lateinit var applied: JsonObject

    @Given("a saved Java reactor has both moved types and equally spelled qualified values")
    fun prepare() {
        workspace = MovePackageBindingWorkspace(hasSourceValue = true)
        capturedDestination = MovePackageBindingWorkspace(hasSourceValue = false)
        assertEquals("7:11", workspace.runProgram("before"))
        assertEquals("7:7", capturedDestination.runProgram("before"))
    }

    @When("the managed package move is reviewed and applied to the unshadowed destination")
    fun apply() {
        val preview = workspace.preview()
        assertEquals("PREVIEW", preview.field("status"))
        workspace.assertUnchanged()
        applied = workspace.apply(preview.field("planId"))
        assertEquals("applied", applied.field("status"))
    }

    @Then("the moved Java references and unchanged value accesses preserve the executable result through rollback")
    fun verifyEffectAndRollback() {
        workspace.assertPostImage()
        assertEquals("7:11", workspace.runProgram("applied"))
        workspace.rollback(applied)
        workspace.assertOriginalSources()
        assertEquals("7:11", workspace.runProgram("rolled-back"))
    }

    @And("a second package move whose destination captures a qualified reference is refused before any write")
    fun verifyRefusal() {
        val failure = assertFailsWith<JsonRpcException> { capturedDestination.preview() }
        assertEquals(JsonRpcErrorCodes.PLAN_REFUSED, failure.code)
        assertEquals("java.movePackage.referenceBindingChanged", failure.data!!.jsonObject.field("refusalCode"))
        capturedDestination.assertUnchanged()
    }

    @After
    fun close() {
        if (::capturedDestination.isInitialized) capturedDestination.close()
        if (::workspace.isInitialized) workspace.close()
    }
}

private class MovePackageBindingWorkspace(hasSourceValue: Boolean) : AutoCloseable {
    private val scratch = Files.createTempDirectory("rk-move-package-binding-")
    private val root = Files.createDirectory(scratch.resolve("project"))
    private val repository = Files.createDirectory(scratch.resolve("maven"))
    private val sdk = Path.of(System.getProperty("java.home"))
    private val daemon = DaemonSession()
    private val consumer = "src/main/java/consumer/Main.java"
    private val direct = "src/main/java/consumer/Direct.java"
    private val oldPath = "src/main/java/pkg/Library.java"
    private val newPath = "src/main/java/relocated/Library.java"
    private val sources = mapOf(
        "pom.xml" to """
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId><artifactId>app</artifactId>
            <version>1</version><properties><maven.compiler.release>17</maven.compiler.release></properties>
            <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId>
            <version>3.13.0</version></plugin></plugins></build></project>
        """.trimIndent(),
        oldPath to "package pkg; public final class Library { public static int value() { return 7; } }\n",
        direct to "package consumer; class Direct { int value() { return pkg.Library.value(); } }\n",
        consumer to """
            package consumer;
            import pkg.Library;
            public class Main {
                static final class Leaf { int value() { return n; } final int n; Leaf(int n) { this.n = n; } }
                static final class Box { final Leaf Library; Box(int n) { this.Library = new Leaf(n); } }
                ${if (hasSourceValue) "static final Box pkg = new Box(11);" else ""}
                static final Box relocated = new Box(22);
                public static void main(String[] args) {
                    System.out.println(Library.value() + ":" + pkg.Library.value());
                }
            }
        """.trimIndent().replace("\n", "\r\n") + "\r\n",
    )
    private val snapshot: String
    private val authority: JsonObject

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
        val context = rpc("project.context") {
            put("expectedSnapshotHash", snapshot)
            put("sdkHome", sdk.toString())
        }
        assertEquals("available", context.field("status"), context.toString())
        authority = buildJsonObject {
            put("sdkHome", sdk.toString())
            put("expectedContextHash", context.field("contextHash"))
            put("contextSchemaVersion", context.field("schemaVersion"))
        }
    }

    fun preview(): JsonObject = rpc("refactor.preview") {
        put("operation", "movePackage")
        put("languageId", "java")
        put("expectedSnapshotHash", snapshot)
        put("javaContext", authority)
        put("arguments", buildJsonObject {
            put("fromPackage", "pkg")
            put("toPackage", "relocated")
        })
    }

    fun apply(planId: String): JsonObject = rpc("refactor.apply") {
        put("planId", planId)
        put("expectedSnapshotHash", snapshot)
        put("javaContext", authority)
    }

    fun rollback(applied: JsonObject) {
        val rollback = rpc("patch.rollback") {
            put("transactionId", applied.field("transactionId"))
            put("expectedSnapshotHash", applied.field("snapshotHash"))
            put("javaContext", authority)
        }
        assertEquals("rolledBack", rollback.field("status"))
        assertEquals(snapshot, rollback.field("snapshotHash"))
    }

    fun assertPostImage() {
        val expected = sources - oldPath + mapOf(
            newPath to sources.getValue(oldPath).replace("package pkg;", "package relocated;"),
            direct to sources.getValue(direct).replace("pkg.Library.value()", "relocated.Library.value()"),
            consumer to sources.getValue(consumer).replace("import pkg.Library;", "import relocated.Library;"),
        )
        assertEquals(expected, projectSources())
    }

    fun assertOriginalSources() = assertEquals(sources, projectSources())

    fun assertUnchanged() {
        assertOriginalSources()
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    fun runProgram(phase: String): String {
        val classes = Files.createDirectory(scratch.resolve(phase))
        val javaFiles = projectSources().keys.filter { it.endsWith(".java") }.sorted()
        run(phase, "javac", listOf("--release", "17", "-d", classes.toString()) + javaFiles)
        return run(phase, "java", listOf("-cp", classes.toString(), "consumer.Main")).trim()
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
        assertTrue(process.exitValue() == 0, output)
        return output
    }

    private fun projectSources(): Map<String, String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) && !root.relativize(it).startsWith(".refactorkit") }.toList()
            .associate { root.relativize(it).joinToString("/") to Files.readString(it) }
    }

    private fun rpc(method: String, params: JsonObjectBuilder.() -> Unit): JsonObject =
        daemon.dispatch(method, buildJsonObject(params)).jsonObject

    override fun close() {
        daemon.close()
        Files.walk(scratch).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content

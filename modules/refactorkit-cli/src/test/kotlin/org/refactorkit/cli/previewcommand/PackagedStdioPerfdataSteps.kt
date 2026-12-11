package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.core.RefactorKitVersion
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PackagedStdioPerfdataSteps {
    private lateinit var root: Path
    private lateinit var scratch: Path
    private lateinit var launcher: Path
    private lateinit var surface: String
    private lateinit var report: JsonObject
    private var process: Process? = null

    @Given("the packaged {string} launcher and a controlled JVM perfdata lock")
    fun prepare(surface: String) {
        val actualHost = System.getProperty("os.name")
        val fixtureHost = System.getProperty("refactorkit.stdio.fixture.os") ?: actualHost
        assumeTrue(actualHost.startsWith("Linux") && fixtureHost.startsWith("Linux"),
            "Perfdata lock fixture is Linux-only; other hosts remain unqualified")
        this.surface = surface
        root = Path.of("").toAbsolutePath()
        while (!Files.isRegularFile(root.resolve("settings.gradle.kts"))) root = requireNotNull(root.parent)
        val name = if (surface == "cli") "refactorkit" else "refactorkit-$surface"
        val runtime = System.getProperty("refactorkit.stdio.test.package")?.let { Path.of(it) }
            ?: root.resolve("modules/refactorkit-cli/build/package/refactorkit")
        launcher = runtime.resolve("bin/$name")
        require(Files.isExecutable(launcher))
        println("Stdio fixture launcher=$launcher")
        scratch = Files.createTempDirectory("rk-stdio-perfdata-story-")
    }

    @When("the launcher answers its standard request")
    fun execute() {
        val output = scratch.resolve("report.json")
        val error = scratch.resolve("fixture.stderr")
        val fixture = root.resolve("scripts/probe-stdio-perfdata-lock.py")
        val version = "${RefactorKitVersion.NAME} ${RefactorKitVersion.VERSION} (API ${RefactorKitVersion.API_VERSION})\n"
        val child = ProcessBuilder("python3", fixture.toString(), launcher.toString(), surface, version)
            .directory(root.toFile()).redirectOutput(output.toFile()).redirectError(error.toFile()).start()
        process = child
        assertTrue(child.waitFor(45, TimeUnit.SECONDS), "fixture timed out")
        assertEquals(0, child.exitValue(), Files.readString(error))
        require(Files.size(output) <= 2_500_000)
        report = Json.parseToJsonElement(Files.readString(output)).jsonObject
    }

    @Then("stdout contains exactly its expected response and stderr retains the JVM warning")
    fun verify() {
        assertTrue(report.getValue("frameValid").jsonPrimitive.boolean, report.getValue("stdout").toString())
        assertTrue(report.getValue("warningOnStderr").jsonPrimitive.boolean, report.getValue("stderr").toString())
    }

    @And("the launcher and its owned fixture are cleaned up")
    fun verifyCleanup() {
        assertEquals(0, report.getValue("exitCode").jsonPrimitive.int)
        listOf("processReaped", "noSurvivors", "perfFileRemoved", "fixtureRemoved").forEach {
            assertTrue(report.getValue(it).jsonPrimitive.boolean, it)
        }
    }

    @After
    fun cleanup() {
        process?.takeIf(Process::isAlive)?.let { child ->
            child.descendants().forEach { it.destroyForcibly() }
            child.destroyForcibly()
            child.waitFor(5, TimeUnit.SECONDS)
        }
        if (::scratch.isInitialized) scratch.toFile().deleteRecursively()
    }
}

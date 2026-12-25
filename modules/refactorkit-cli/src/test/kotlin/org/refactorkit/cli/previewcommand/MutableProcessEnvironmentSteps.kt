package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.ExternalSemanticProcessManager
import org.refactorkit.core.ManagedSemanticProcess
import org.refactorkit.core.SemanticProcessLimits
import org.refactorkit.core.SemanticProcessSpec
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MutableProcessEnvironmentSteps {
    private var root: Path? = null
    private var manager: ExternalSemanticProcessManager? = null
    private var child: ManagedSemanticProcess? = null
    private var failure: Throwable? = null
    private var gate: EnvironmentGateArguments? = null
    private var pool: ExecutorService? = null
    private var launch: Future<ManagedSemanticProcess>? = null
    private lateinit var spec: SemanticProcessSpec
    private lateinit var marker: Path
    private val environment = linkedMapOf("LANG" to "C")

    @Given("a process specification with a mutable environment")
    fun specificationWithMutableEnvironment() {
        val directory = Files.createTempDirectory("refactorkit-environment-").also { root = it }
        marker = directory.resolve("provider.pid")
        val classpath = requireNotNull(System.getProperty("refactorkit.lsp.test.classpath"))
            .replace("\\", "\\\\").replace("\"", "\\\"")
        val argfile = directory.resolve("provider.args")
        Files.writeString(argfile, "-classpath\n\"$classpath\"\n")
        val executable = Path.of(System.getProperty("java.home"), "bin", "java")
        spec = SemanticProcessSpec(
            "environment", executable, listOf("@$argfile", LifecycleProvider::class.java.name, marker.toString()),
            directory, environment, SemanticProcessLimits(gracefulShutdownMillis = 200),
        )
        manager = ExternalSemanticProcessManager()
        println("managerSource=${ExternalSemanticProcessManager::class.java.protectionDomain.codeSource.location}")
    }

    @When("its environment is changed to {string} before launch")
    fun mutateAndLaunch(mutation: String) {
        when (mutation) {
            "secret-shaped key" -> environment["ACCESS_TOKEN"] = "fixture-only"
            "invalid key" -> environment["INVALID=KEY"] = "fixture-only"
            "oversized value" -> environment["OVERSIZED"] = "x".repeat(8_193)
            "too many entries" -> repeat(33) { environment["ENTRY_$it"] = "x" }
            else -> error("unknown fixture mutation")
        }
        val result = runCatching { requireNotNull(manager).launch(spec) }
        child = result.getOrNull()
        failure = result.exceptionOrNull()
        if (child != null) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!Files.exists(marker) && child?.isAlive == true && System.nanoTime() < deadline) Thread.sleep(10)
        }
        println("mutation=$mutation accepted=${child != null} providerStarted=${Files.exists(marker)}")
    }

    @Then("the environment is refused before the provider starts")
    fun environmentRefused() {
        assertIs<IllegalArgumentException>(failure)
        assertFalse(Files.exists(marker), "provider started with an invalid environment")
    }

    @Given("a process launch paused while capturing its environment")
    fun launchPausedDuringCapture() {
        specificationWithMutableEnvironment()
        val arguments = spec.arguments.toMutableList()
        arguments[1] = EnvironmentCaptureProvider::class.java.name
        val guarded = EnvironmentGateArguments(arguments).also { gate = it }
        spec = spec.copy(arguments = guarded)
        guarded.arm()
        val executor = Executors.newSingleThreadExecutor().also { pool = it }
        launch = executor.submit<ManagedSemanticProcess> { requireNotNull(manager).launch(spec) }
        assertTrue(guarded.entered.await(10, TimeUnit.SECONDS), "launch did not reach capture gate")
    }

    @When("its source environment changes during the launch")
    fun mutateDuringLaunch() {
        environment["LANG"] = "changed"
        environment["ACCESS_TOKEN"] = "fixture-only"
        requireNotNull(gate).release.countDown()
        child = requireNotNull(launch).get(10, TimeUnit.SECONDS)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(Files.exists(marker), "provider did not record its environment")
        println("observedEnvironment=${Files.readString(marker)}")
    }

    @Then("the provider sees only the validated captured environment")
    fun providerSeesCapturedEnvironment() {
        assertEquals("C:false", Files.readString(marker))
        requireNotNull(child).cancel()
    }

    @And("the process manager retains no active child")
    fun noActiveChild() {
        assertTrue(requireNotNull(manager).activeProvenance().isEmpty())
    }

    @After
    fun cleanup() {
        gate?.release?.countDown()
        runCatching { launch?.get(10, TimeUnit.SECONDS)?.cancel() }
        runCatching { child?.cancel() }
        runCatching { manager?.close() }
        pool?.shutdownNow()
        root?.toFile()?.deleteRecursively()
    }
}

private class EnvironmentGateArguments(private val values: List<String>) : AbstractList<String>() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    private val armed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    fun arm() { armed.set(true) }
    override val size: Int get() = values.size
    override fun get(index: Int): String {
        if (armed.get() && Thread.currentThread().stackTrace.any { it.methodName == "launch" } && paused.compareAndSet(false, true)) {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        return values[index]
    }
}

object EnvironmentCaptureProvider {
    @JvmStatic fun main(args: Array<String>) {
        val observed = "${System.getenv("LANG")}:${System.getenv().containsKey("ACCESS_TOKEN")}"
        val marker = Path.of(args.single())
        val pending = marker.resolveSibling("${marker.fileName}.pending")
        Files.writeString(pending, observed)
        Files.move(pending, marker, StandardCopyOption.ATOMIC_MOVE)
        while (System.`in`.read() != -1) Unit
    }
}

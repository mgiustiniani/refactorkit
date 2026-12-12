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
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ArgumentProvenanceSteps {
    private var root: Path? = null
    private var manager: ExternalSemanticProcessManager? = null
    private var child: ManagedSemanticProcess? = null
    private var gate: ChangingArguments? = null
    private var captureGate: CaptureGateArguments? = null
    private var captureFailure: Throwable? = null
    private var pool: ExecutorService? = null
    private var launch: Future<ManagedSemanticProcess>? = null
    private lateinit var spec: SemanticProcessSpec
    private lateinit var marker: Path
    private lateinit var actualArguments: List<String>

    @Given("a process specification whose caller-owned arguments may change")
    fun specificationWithChangingArguments() {
        val directory = Files.createTempDirectory("refactorkit-arguments-").also { root = it }
        marker = directory.resolve("provider.txt")
        val classpath = requireNotNull(System.getProperty("refactorkit.lsp.test.classpath"))
            .replace("\\", "\\\\").replace("\"", "\\\"")
        val argfile = directory.resolve("provider.args")
        Files.writeString(argfile, "-classpath\n\"$classpath\"\n")
        actualArguments = listOf("@$argfile", ArgumentCaptureProvider::class.java.name, marker.toString(), "original")
        val arguments = ChangingArguments(actualArguments).also { gate = it }
        val executable = Path.of(System.getProperty("java.home"), "bin", "java")
        spec = SemanticProcessSpec("arguments", executable, arguments, directory, limits = SemanticProcessLimits(gracefulShutdownMillis = 200))
        manager = ExternalSemanticProcessManager()
        println("managerSource=${ExternalSemanticProcessManager::class.java.protectionDomain.codeSource.location}")
    }

    @When("the process is launched while those arguments change")
    fun launchAndChangeArguments() {
        val executor = Executors.newSingleThreadExecutor().also { pool = it }
        launch = executor.submit<ManagedSemanticProcess> { requireNotNull(manager).launch(spec) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(Files.exists(marker), "provider did not receive arguments")
        val arguments = requireNotNull(gate)
        val paused = arguments.entered.await(1, TimeUnit.SECONDS)
        arguments.value.set("changed")
        arguments.release.countDown()
        child = requireNotNull(launch).get(10, TimeUnit.SECONDS)
        println("originalListReread=$paused providerArgument=${Files.readString(marker)}")
    }

    @Then("the recorded argument digest matches the vector received by the provider")
    fun provenanceMatchesProvider() {
        assertEquals("original", Files.readString(marker))
        val digest = MessageDigest.getInstance("SHA-256")
        actualArguments.forEach { digest.update(it.toByteArray(Charsets.UTF_8)); digest.update(0) }
        val expected = digest.digest().joinToString("") { "%02x".format(it) }
        assertEquals(expected, requireNotNull(child).provenance.argumentsSha256)
        requireNotNull(child).cancel()
    }

    @Given("a launch paused while capturing caller-owned arguments")
    fun launchPausedDuringArgumentCapture() {
        specificationWithChangingArguments()
        val guarded = CaptureGateArguments(actualArguments).also { captureGate = it }
        spec = spec.copy(arguments = guarded)
        guarded.arm()
        val executor = Executors.newSingleThreadExecutor().also { pool = it }
        launch = executor.submit<ManagedSemanticProcess> { requireNotNull(manager).launch(spec) }
        assertTrue(guarded.entered.await(10, TimeUnit.SECONDS), "launch did not reach argument capture")
    }

    @When("an argument exceeds the limit during capture")
    fun exceedLimitDuringCapture() {
        val arguments = requireNotNull(captureGate)
        arguments.value.set("x".repeat(4_097))
        arguments.release.countDown()
        val result = runCatching { requireNotNull(launch).get(10, TimeUnit.SECONDS) }
        child = result.getOrNull()
        captureFailure = result.exceptionOrNull().let { if (it is ExecutionException) it.cause else it }
        if (child != null) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(10)
        }
        println("oversizedArgumentAccepted=${child != null} providerStarted=${Files.exists(marker)}")
    }

    @Then("the captured argument vector is refused before the provider starts")
    fun invalidCaptureIsRefused() {
        assertIs<IllegalArgumentException>(captureFailure)
        assertFalse(Files.exists(marker))
    }

    @And("the argument fixture leaves no managed process")
    fun noManagedProcess() {
        assertTrue(requireNotNull(manager).activeProvenance().isEmpty())
    }

    @After
    fun cleanup() {
        gate?.release?.countDown()
        captureGate?.release?.countDown()
        runCatching { launch?.get(10, TimeUnit.SECONDS)?.cancel() }
        runCatching { child?.cancel() }
        runCatching { manager?.close() }
        pool?.shutdownNow()
        root?.toFile()?.deleteRecursively()
    }
}

private class CaptureGateArguments(private val values: List<String>) : AbstractList<String>() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val value = AtomicReference(values.last())
    private val armed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    fun arm() { armed.set(true) }
    override val size: Int get() = values.size
    override fun get(index: Int): String {
        val stack = Thread.currentThread().stackTrace
        if (armed.get() && stack.any { it.methodName == "launch" } &&
            stack.any { it.methodName == "plus" || it.methodName == "toList" } && paused.compareAndSet(false, true)) {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        return if (index == values.lastIndex) value.get() else values[index]
    }
}

private class ChangingArguments(private val values: List<String>) : AbstractList<String>() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val value = AtomicReference(values.last())
    private val paused = AtomicBoolean(false)
    override val size: Int get() = values.size
    override fun get(index: Int): String {
        if (Thread.currentThread().stackTrace.any { it.methodName == "hashArguments" } && paused.compareAndSet(false, true)) {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        return if (index == values.lastIndex) value.get() else values[index]
    }
}

object ArgumentCaptureProvider {
    @JvmStatic fun main(args: Array<String>) {
        Files.writeString(Path.of(args[0]), args[1])
        while (System.`in`.read() != -1) Unit
    }
}

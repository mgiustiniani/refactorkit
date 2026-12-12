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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ExternalSemanticManagerLifecycleSteps {
    private var root: Path? = null
    private var manager: ExternalSemanticProcessManager? = null
    private var gate: ProcessStartGate? = null
    private var pool: ExecutorService? = null
    private var launch: Future<ManagedSemanticProcess>? = null
    private var process: ManagedSemanticProcess? = null
    private var later: ManagedSemanticProcess? = null
    private var failure: Throwable? = null
    private var closedEarly = false
    private lateinit var spec: SemanticProcessSpec
    private lateinit var input: Path
    private lateinit var inputBytes: ByteArray
    private lateinit var marker: Path

    @Given("a semantic process launch paused after its child starts")
    fun launchPausedAfterStart() {
        val directory = Files.createTempDirectory("refactorkit-manager-lifecycle-")
        root = directory
        input = directory.resolve("input.txt")
        inputBytes = "unchanged\n".toByteArray()
        Files.write(input, inputBytes)
        marker = directory.resolve("provider.pid")
        val classpath = requireNotNull(System.getProperty("refactorkit.lsp.test.classpath"))
            .replace("\\", "\\\\").replace("\"", "\\\"")
        val argfile = directory.resolve("provider.args")
        Files.writeString(argfile, "-classpath\n\"$classpath\"\n")
        val startGate = ProcessStartGate().also { gate = it }
        lateinit var owner: ExternalSemanticProcessManager
        val start: (ProcessBuilder) -> Process = { builder ->
            check(Thread.holdsLock(owner))
            startGate.start(builder)
        }
        val constructor = ExternalSemanticProcessManager::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType, kotlin.jvm.functions.Function1::class.java,
        )
        constructor.isAccessible = true
        owner = constructor.newInstance(8, start).also { manager = it }
        println("managerSource=${ExternalSemanticProcessManager::class.java.protectionDomain.codeSource.location}")
        val arguments = listOf("@$argfile", LifecycleProvider::class.java.name, marker.toString())
        val executable = Path.of(System.getProperty("java.home"), "bin", "java")
        spec = SemanticProcessSpec("admitted", executable, arguments, directory, limits = SemanticProcessLimits(gracefulShutdownMillis = 200))
        val executor = Executors.newFixedThreadPool(2).also { pool = it }
        launch = executor.submit<ManagedSemanticProcess> { owner.launch(spec) }
        assertTrue(startGate.entered.await(10, TimeUnit.SECONDS), "launch did not reach post-start gate")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(Files.exists(marker), "real child did not start")
    }

    @When("the process manager is closed during that admitted launch")
    fun closeDuringLaunch() {
        val owner = requireNotNull(manager)
        val close = requireNotNull(pool).submit { owner.close() }
        closedEarly = try { close.get(500, TimeUnit.MILLISECONDS); true } catch (_: TimeoutException) { false }
        requireNotNull(gate).release.countDown()
        process = requireNotNull(launch).get(10, TimeUnit.SECONDS)
        close.get(10, TimeUnit.SECONDS)
        val result = runCatching { owner.launch(spec.copy(id = "after-close", arguments = listOf("-version"))) }
        later = result.getOrNull()
        failure = result.exceptionOrNull()
        println("closeEarly=$closedEarly childAlive=${process?.isAlive} afterCloseAccepted=${later != null}")
    }

    @Then("close reaps the admitted child and rejects subsequent launches")
    fun closeReapsAndRejects() {
        assertFalse(closedEarly, "close returned before its admitted launch completed")
        assertFalse(requireNotNull(process).isAlive, "admitted child survived close")
        assertIs<IllegalStateException>(failure)
        assertEquals("semantic process manager is closed", failure?.message)
    }

    @And("the fixture inputs remain unchanged and no managed process survives")
    fun inputsAndProcesses() {
        assertContentEquals(inputBytes, Files.readAllBytes(input))
        assertTrue(requireNotNull(manager).activeProvenance().isEmpty())
        val pid = Files.readString(marker).toLong()
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
    }

    @After
    fun cleanup() {
        gate?.release?.countDown()
        runCatching { launch?.get(10, TimeUnit.SECONDS)?.cancel() }
        runCatching { process?.cancel() }
        runCatching { later?.cancel() }
        runCatching { manager?.close() }
        pool?.shutdownNow()
        root?.toFile()?.deleteRecursively()
    }
}

private class ProcessStartGate {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    fun start(builder: ProcessBuilder): Process {
        val process = builder.start()
        try {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            return process
        } catch (failure: Throwable) {
            process.destroyForcibly()
            throw failure
        }
    }
}

object LifecycleProvider {
    @JvmStatic fun main(args: Array<String>) {
        Files.writeString(Path.of(args.single()), ProcessHandle.current().pid().toString())
        while (System.`in`.read() != -1) Unit
    }
}

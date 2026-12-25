package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.ExternalSemanticProcessManager
import org.refactorkit.core.SemanticProcessLimits
import org.refactorkit.core.SemanticProcessSpec
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FailedProcessAdmissionSteps {
    private var root: Path? = null
    private var manager: ExternalSemanticProcessManager? = null
    private var actual: Process? = null
    private var failure: Throwable? = null
    private var handleFailure: Throwable? = null
    private val injected = IllegalStateException("injected identity read failure")
    private lateinit var spec: SemanticProcessSpec
    private lateinit var input: Path
    private lateinit var inputBytes: ByteArray
    private lateinit var marker: Path

    @Given("a real semantic provider with a failing post-start identity read")
    fun providerWithFailingIdentity() {
        prepareFixture()
        installManager { builder -> IdentityFailingProcess(startAndAwait(builder), injected, handleFailure) }
    }

    @Given("a real semantic provider with failing identity and process-handle reads")
    fun providerWithFailingHandle() {
        handleFailure = IllegalStateException("injected process handle failure")
        providerWithFailingIdentity()
    }

    private fun prepareFixture(): Path {
        val directory = Files.createTempDirectory("refactorkit-failed-admission-").also { root = it }
        input = directory.resolve("input.txt")
        inputBytes = "unchanged\n".toByteArray()
        Files.write(input, inputBytes)
        marker = directory.resolve("provider.pid")
        val classpath = requireNotNull(System.getProperty("refactorkit.lsp.test.classpath"))
            .replace("\\", "\\\\").replace("\"", "\\\"")
        val argfile = directory.resolve("provider.args")
        Files.writeString(argfile, "-classpath\n\"$classpath\"\n")
        val java = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val executable = Path.of(System.getProperty("java.home"), "bin", java)
        spec = SemanticProcessSpec("failed-admission", executable,
            listOf("@$argfile", LifecycleProvider::class.java.name, marker.toString()), directory,
            limits = SemanticProcessLimits(gracefulShutdownMillis = 200))
        return directory
    }

    private fun installManager(start: (ProcessBuilder) -> Process) {
        val constructor = ExternalSemanticProcessManager::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType, kotlin.jvm.functions.Function1::class.java,
        )
        constructor.isAccessible = true
        manager = constructor.newInstance(8, start)
        println("managerSource=${ExternalSemanticProcessManager::class.java.protectionDomain.codeSource.location}")
    }

    private fun startAndAwait(builder: ProcessBuilder): Process {
        val process = builder.start().also { actual = it }
        val pid = process.pid()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (process.isAlive && System.nanoTime() < deadline) {
            if (Files.exists(marker) && Files.readString(marker).toLongOrNull() == pid) return process
            Thread.sleep(10)
        }
        error("provider did not publish its PID")
    }

    @Given("a provider whose verified executable disappears after launch")
    fun providerWithDisappearingExecutable() {
        val directory = prepareFixture()
        val originalJava = spec.executable
        val executable = directory.resolve("verified-java")
        Files.copy(originalJava, executable, StandardCopyOption.COPY_ATTRIBUTES)
        spec = spec.copy(executable = executable)
        installManager { builder ->
            // The private test seam launches the real JVM without linking any fixture path to its installation.
            builder.command()[0] = originalJava.toString()
            val process = startAndAwait(builder)
            Files.delete(executable)
            if (handleFailure == null) process else IdentityFailingProcess(process, null, handleFailure)
        }
    }

    @Given("a provider whose verified executable and process handle fail after launch")
    fun providerWithDisappearingExecutableAndFailingHandle() {
        handleFailure = IllegalStateException("injected managed process handle failure")
        providerWithDisappearingExecutable()
    }

    @When("process admission encounters that post-start failure")
    fun launchAndFail() {
        failure = runCatching { requireNotNull(manager).launch(spec) }.exceptionOrNull()
        println("failureType=${failure?.javaClass?.simpleName} originalIdentity=${failure === injected} childAlive=${actual?.isAlive} active=${manager?.activeProvenance()?.size}")
    }

    @When("process admission checks the missing executable")
    fun launchWithMissingExecutable() = launchAndFail()

    @Then("the original failure is preserved and the child is terminated")
    fun failureAndTermination() {
        assertSame(injected, failure)
        assertFalse(requireNotNull(actual).isAlive, "child survived failed admission")
        handleFailure?.let { suppressed -> assertTrue(injected.suppressed.any { it === suppressed }) }
    }

    @Then("the missing executable failure is preserved and the child is terminated")
    fun missingExecutableAndTermination() {
        val missing = assertIs<NoSuchFileException>(failure)
        assertEquals(spec.executable.toAbsolutePath().normalize().toString(), missing.file)
        assertFalse(requireNotNull(actual).isAlive, "child survived failed executable verification")
        handleFailure?.let { suppressed -> assertTrue(requireNotNull(failure).suppressed.any { it === suppressed }) }
    }

    @And("the failed admission leaves no active process and preserves its input")
    fun noProcessAndInputPreserved() {
        assertTrue(requireNotNull(manager).activeProvenance().isEmpty())
        assertContentEquals(inputBytes, Files.readAllBytes(input))
        val pid = Files.readString(marker).toLong()
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
    }

    @After
    fun cleanup() {
        runCatching { manager?.close() }
        actual?.let { process ->
            if (process.isAlive) process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
        root?.let(::deleteFixtureWithoutFollowingLinks)
    }
}

private fun deleteFixtureWithoutFollowingLinks(root: Path) {
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
            if (failure != null) throw failure
            Files.delete(directory)
            return FileVisitResult.CONTINUE
        }
    })
}

private class IdentityFailingProcess(
    private val delegate: Process,
    private val failure: Throwable?,
    private val handleFailure: Throwable?,
) : Process() {
    override fun getOutputStream(): OutputStream = delegate.outputStream
    override fun getInputStream(): InputStream = delegate.inputStream
    override fun getErrorStream(): InputStream = delegate.errorStream
    override fun waitFor(): Int = delegate.waitFor()
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = delegate.waitFor(timeout, unit)
    override fun exitValue(): Int = delegate.exitValue()
    override fun destroy() = delegate.destroy()
    override fun destroyForcibly(): Process { delegate.destroyForcibly(); return this }
    override fun isAlive(): Boolean = delegate.isAlive
    override fun pid(): Long = failure?.let { throw it } ?: delegate.pid()
    override fun toHandle(): ProcessHandle = handleFailure?.let { throw it } ?: delegate.toHandle()
}

package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.daemon.DaemonRequestScheduler
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Random
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class DaemonDependencyCycleCancellationSteps {
    private lateinit var fixture: Path
    private lateinit var workspace: Path
    private lateinit var session: DaemonSession
    private lateinit var scheduler: DaemonRequestScheduler
    private lateinit var arguments: JsonObject
    private lateinit var before: Map<Path, List<Byte>>
    private lateinit var index: JsonObject
    private val enteredCapture = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val once = AtomicBoolean(true)
    private lateinit var capturePhase: String
    private val responses = LinkedBlockingQueue<JsonRpcResponse>()
    private val method = "project.dependencyCycles"
    private val inspectionId = "saved-maven-graph"

    @Given("an opened Maven reactor with a controlled dependency inspection")
    fun openReactor() {
        fixture = Files.createTempDirectory("rk-cancel-dependency-inspection-")
        workspace = Files.createDirectory(fixture.resolve("workspace"))
        val repository = fixture.resolve("repository")
        val dependency = Files.createDirectories(repository.resolve("test/leaf/1"))
        JarOutputStream(Files.newOutputStream(dependency.resolve("leaf-1.jar"))).use { archive ->
            archive.putNextEntry(JarEntry("dependency-evidence.bin"))
            archive.write(ByteArray(64 * 1024).also { Random(43).nextBytes(it) })
            archive.closeEntry()
        }
        Files.writeString(dependency.resolve("leaf-1.pom"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>test</groupId>
            <artifactId>leaf</artifactId><version>1</version></project>
        """.trimIndent())
        Files.writeString(workspace.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>test</groupId>
            <artifactId>app</artifactId><version>1</version>
            <properties><maven.compiler.release>17</maven.compiler.release></properties>
            <dependencies><dependency><groupId>test</groupId><artifactId>leaf</artifactId>
            <version>1</version></dependency></dependencies></project>
        """.trimIndent())
        val sources = Files.createDirectories(workspace.resolve("src/main/java"))
        Files.writeString(sources.resolve("Example.java"), "public final class Example {}\n")
        session = DaemonSession()
        val snapshot = session.dispatch("project.open", buildJsonObject {
            put("root", workspace.toString())
            put("mavenRepository", repository.toString())
            put("resolveDependencies", false)
        }).jsonObject.getValue("snapshotHash")
        arguments = buildJsonObject {
            put("expectedSnapshotHash", snapshot)
            put("providerId", "maven-effective-v1")
        }
        index = session.dispatch("index.status", null).jsonObject
        before = images()
        scheduler = DaemonRequestScheduler(
            dispatch = { operation, params, token ->
                val controlled = SemanticCancellationToken {
                    // A production checkpoint controls scheduling without replacing the scanner.
                    if (operation == method && Thread.currentThread().stackTrace.any(::selectedCheckpoint) &&
                        once.compareAndSet(true, false)
                    ) {
                        enteredCapture.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    token.isCancellationRequested()
                }
                session.dispatch(operation, params, controlled)
            },
            respond = responses::add,
        )
    }

    private fun selectedCheckpoint(frame: StackTraceElement): Boolean = when (capturePhase) {
        "before reading classpath input" -> frame.className == "org.refactorkit.java.JavaProjectScanner" &&
            frame.methodName.endsWith("captureCurrent")
        "during classpath fingerprint" -> frame.className.startsWith("org.refactorkit.core.ClasspathEvidence") &&
            frame.methodName == "updateFileContent"
        else -> error("Unknown capture checkpoint: $capturePhase")
    }

    @When("the dependency inspection is cancelled {string}")
    fun cancelDuringCapture(phase: String) {
        capturePhase = phase
        submit("first", JsonPrimitive(inspectionId))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!enteredCapture.await(30, TimeUnit.MILLISECONDS)) {
            responses.poll()?.let { fail("The inspection returned before reaching its classpath capture: $it") }
            check(System.nanoTime() < deadline) { "The inspection did not reach its classpath capture" }
        }
        submit("duplicate", JsonPrimitive(inspectionId))
        assertEquals(JsonRpcErrorCodes.INVALID_REQUEST, response("duplicate").error?.code)
        assertTrue(scheduler.cancel(inspectionId))
        release.countDown()
    }

    @Then("the cancelled inspection publishes no graph or workspace state and the same capture can be inspected again")
    fun verifyCancelledAndRetry() {
        val cancelled = response("first")
        assertEquals(JsonRpcErrorCodes.REQUEST_CANCELLED, cancelled.error?.code)
        assertNull(cancelled.result)
        assertEquals(index, session.dispatch("index.status", null).jsonObject)
        val capabilities = session.dispatch("server.capabilities", null).jsonObject
        val descriptor = capabilities.getValue("methods").jsonArray.map { it.jsonObject }
            .single { it["name"] == JsonPrimitive(method) }
        assertEquals(JsonPrimitive(true), descriptor.getValue("features").jsonObject["cooperativeCancellation"])
        submit("malformed", JsonPrimitive(8))
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, response("malformed").error?.code)
        submit("retry", JsonPrimitive(inspectionId))
        val result = assertNotNull(response("retry").result).jsonObject
        assertEquals(JsonPrimitive("ready"), result["status"])
        assertEquals(arguments["expectedSnapshotHash"], result["snapshotHash"])
        assertTrue(result.getValue("cyclicModuleGroups").jsonArray.isEmpty())
        assertEquals(session.dispatch(method, arguments), result)
        assertEquals(index, session.dispatch("index.status", null).jsonObject)
        assertEquals(before, images())
        assertTrue(Files.notExists(workspace.resolve(".refactorkit/transactions")))
    }

    private fun submit(id: String, requestId: JsonPrimitive) {
        scheduler.submit(JsonRpcRequest(
            id = JsonPrimitive(id),
            method = method,
            params = JsonObject(arguments + ("requestId" to requestId)),
        ))
    }

    private fun response(id: String): JsonRpcResponse {
        val response = assertNotNull(responses.poll(10, TimeUnit.SECONDS), "Expected response to $id")
        assertEquals(JsonPrimitive(id), response.id)
        return response
    }

    private fun images(): Map<Path, List<Byte>> = Files.walk(fixture).use { paths ->
        paths.filter(Files::isRegularFile).iterator().asSequence()
            .associate { fixture.relativize(it) to Files.readAllBytes(it).toList() }
    }

    @After
    fun close() {
        release.countDown()
        if (::scheduler.isInitialized) scheduler.close()
        if (::session.isInitialized) session.close()
        if (::fixture.isInitialized) fixture.toFile().deleteRecursively()
    }
}

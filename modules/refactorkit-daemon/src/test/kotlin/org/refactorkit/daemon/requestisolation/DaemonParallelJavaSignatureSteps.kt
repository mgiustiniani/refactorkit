package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.daemon.DaemonRequestScheduler
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class DaemonParallelJavaSignatureSteps {
    private lateinit var root: Path
    private lateinit var opened: JsonObject
    private lateinit var context: JsonObject
    private lateinit var initial: JsonObject
    private lateinit var results: List<JsonObject>
    private lateinit var openCallProbe: ParallelJavaOpenCallProbe
    private val daemon = DaemonSession()
    private val caller = "src/main/java/example/Caller.java"
    private val target = "src/main/java/example/Target.java"
    private val savedCaller = "package example;\r\nclass Caller { int use() { return Target.saved(); } }\r\n"
    private val savedTarget = "package example;\r\nclass Target { static int saved() { return 0; } }\r\n"
    private val draftTarget = """
        package example;
        class Target {
            static int score(int count, String text) { return count; }
            static int score(String text, int count) { return count; }
            static int consume(int count, String text) { return count; }
        }
    """.trimIndent().replace("\n", "\r\n")

    @Given("a Maven Java 21 daemon session and two captured documents")
    fun open() = openFixture(includeOpenCall = false)

    @Given("a Maven Java 21 daemon session and two captured documents with one open call")
    fun openCallFixture() = openFixture(includeOpenCall = true)

    private fun openFixture(includeOpenCall: Boolean) {
        root = Files.createTempDirectory("rk-parallel-java-signature-")
        Files.createDirectories(root.resolve(caller).parent)
        Files.writeString(root.resolve(caller), savedCaller)
        Files.writeString(root.resolve(target), savedTarget)
        Files.writeString(root.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>example</groupId>
            <artifactId>example</artifactId><version>1</version>
            <properties><maven.compiler.release>21</maven.compiler.release></properties></project>
        """.trimIndent())
        opened = daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        val sdk = System.getProperty("java.home")
        val established = daemon.dispatch("project.context", buildJsonObject {
            put("sdkHome", sdk)
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
        }).jsonObject
        assertEquals(JsonPrimitive("available"), established["status"], established.toString())
        context = buildJsonObject {
            put("sdkHome", sdk)
            put("expectedContextHash", established.getValue("contextHash"))
        }
        if (includeOpenCall) assertParallelSignatureFeatures()
        assertNull(daemon.prepareParallelRead(query("cold", 4, true), true))
        initial = daemon.dispatch(
            "intelligence.query", query("confirm", 4, false, includeOpenCall = includeOpenCall),
        ).jsonObject
        assertEquals(JsonPrimitive("ready"), initial["status"], initial.toString())
    }

    private fun assertParallelSignatureFeatures() {
        val methods = daemon.dispatch("server.capabilities", null).jsonObject
            .getValue("methods").jsonArray.map { it.jsonObject }
        val query = methods.single { it["name"] == JsonPrimitive("intelligence.query") }
            .getValue("features").jsonObject
        listOf("javaImmutableEditorOverlaySignatureHelp", "javaImmutableEditorOverlayOpenCallSignatureHelp",
            "parallelJavaSignatureHelp").forEach { feature ->
            assertEquals(JsonPrimitive(true), query[feature], feature)
        }
    }

    @When("two signature reads pin the confirmed Java capture")
    fun preparePair() {
        val first = assertNotNull(daemon.prepareParallelRead(query("first", 4, true), true))
        val second = assertNotNull(daemon.prepareParallelRead(query("second", 4, true, secondArgument = true), false))
        val worker = Executors.newFixedThreadPool(2)
        try {
            val one = worker.submit(Callable { first.execute(SemanticCancellationToken.NONE).jsonObject })
            val two = worker.submit(Callable { second.execute(SemanticCancellationToken.NONE).jsonObject })
            results = listOf(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS))
        } finally {
            worker.shutdownNow()
        }
    }

    @When("a complete and an open-call signature read pin the confirmed Java capture")
    fun prepareOpenCallPair() {
        openCallProbe = ParallelJavaOpenCallProbe(daemon, initial) { id, parallel, openCall ->
            query(id, 4, parallel, includeOpenCall = true, openCall = openCall)
        }
        openCallProbe.measure()
    }

    @Then("the prepared reads bind each cursor with the same authority")
    fun verifyPair() {
        results.forEachIndexed { index, result ->
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive(index), result["activeParameter"])
            listOf("snapshotHash", "indexGeneration", "contextHash", "sourceAuthority", "signatures").forEach {
                assertEquals(initial[it], result[it], it)
            }
        }
    }

    @Then("the prepared open-call reads bind each cursor with the same authority")
    fun verifyOpenCallPair() = openCallProbe.assertBoundAuthority()

    @And("a malformed open-call selector is rejected before parallel dispatch")
    fun rejectMalformedOpenCallSelector() = openCallProbe.rejectMalformedSelector()

    @And("a changed capture goes through serial admission")
    fun verifyNewCapture() {
        val changed = query("newer", 5, true)
        assertNull(daemon.prepareParallelRead(changed, true))
        val updated = daemon.dispatch("intelligence.query", changed).jsonObject
        assertEquals(JsonPrimitive("ready"), updated["status"], updated.toString())
        assertNotNull(daemon.prepareParallelRead(changed, true))
        val stale = query("stale", 4, true)
        assertNull(daemon.prepareParallelRead(stale, true))
        assertEquals(JsonPrimitive("java.overlay.versionStale"),
            daemon.dispatch("intelligence.query", stale).jsonObject["error"]?.jsonObject?.get("code"))
        assertEquals(savedCaller, Files.readString(root.resolve(caller)))
        assertEquals(savedTarget, Files.readString(root.resolve(target)))
        assertFalse(Files.exists(root.resolve(".refactorkit")))
        assertFalse(Files.exists(root.resolve("target")))
    }

    private fun query(
        id: String,
        version: Long,
        parallel: Boolean,
        secondArgument: Boolean = false,
        includeOpenCall: Boolean = false,
        openCall: Boolean = false,
    ): JsonObject {
        val args = if (version == 4L) """7, "x"""" else """"x", 7"""
        val suffix = if (includeOpenCall) " int consume() { return Target.consume(7, ); }" else ""
        val line = "class Caller { int use() { return /* 😀 */ Target.score($args); }$suffix }"
        val callerDraft = "package example;\r\n$line\r\n"
        val character = when {
            openCall -> line.indexOf("consume(7,") + "consume(7,".length
            secondArgument -> line.indexOf(',') + 1
            else -> line.indexOf("score(") + "score(".length
        }
        return buildJsonObject {
            put("requestId", id)
            put("kind", "signatureHelp")
            put("languageId", "java")
            put("parallelJavaSignatureHelp", parallel)
            if (openCall) put("javaOpenCallSignatureHelp", true)
            put("path", caller)
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
            put("expectedIndexGeneration", opened.getValue("indexGeneration"))
            put("javaContext", context)
            put("position", buildJsonObject { put("line", 1); put("character", character) })
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray {
                    mapOf(caller to callerDraft, target to draftTarget).forEach { (path, content) ->
                        add(buildJsonObject { put("path", path); put("version", version); put("content", content) })
                    }
                })
            })
        }
    }

    @After
    fun close() {
        if (::openCallProbe.isInitialized) openCallProbe.close()
        daemon.close()
        if (::root.isInitialized) Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}

private class ParallelJavaOpenCallProbe(
    private val daemon: DaemonSession,
    private val initial: JsonObject,
    private val query: (String, Boolean, Boolean) -> JsonObject,
) {
    private val responses = LinkedBlockingQueue<JsonRpcResponse>()
    private val scheduler = DaemonRequestScheduler(daemon, responses::add)
    private lateinit var results: List<JsonObject>

    fun measure() {
        parallelPair("warm-up")
        val samples = (0 until 5).map(::measureAlternatingPair)
        writeMeasurement(samples.map { it.first }, samples.map { it.second })
    }

    private fun measureAlternatingPair(sample: Int): Pair<Long, Long> {
        val serial = { serialPair("serial-$sample") }
        val parallel = { parallelPair("parallel-$sample") }
        if (sample % 2 == 0) return serial() to parallel()
        val parallelMillis = parallel()
        return serial() to parallelMillis
    }

    private fun serialPair(prefix: String): Long = timed {
        listOf(query("$prefix-complete", false, false), query("$prefix-open", false, true))
            .map { daemon.dispatch("intelligence.query", it).jsonObject }
            .forEach(::assertReady)
    }

    private fun parallelPair(prefix: String): Long = timed {
        val ids = listOf("$prefix-complete", "$prefix-open")
        ids.forEachIndexed { index, id -> scheduler.submit(request(id, query(id, true, index == 1))) }
        results = collect(ids)
        results.forEach(::assertReady)
    }

    private fun request(id: String, params: JsonObject) = JsonRpcRequest(
        id = JsonPrimitive(id), method = "intelligence.query", params = params,
    )

    private fun collect(ids: List<String>) = ids.mapNotNull { responses.poll(15, TimeUnit.SECONDS) }
        .associateBy { it.id?.jsonPrimitive?.content }
        .let { received -> ids.map { id -> response(received, id) } }

    private fun response(received: Map<String?, JsonRpcResponse>, id: String): JsonObject {
        val reply = assertNotNull(received[id], "missing scheduler response $id")
        assertNull(reply.error, reply.error?.message)
        return assertNotNull(reply.result).jsonObject
    }

    fun assertBoundAuthority() {
        val complete = results[0]
        val openCall = results[1]
        assertEquals(JsonPrimitive(0), complete["activeParameter"])
        assertEquals(JsonPrimitive(1), openCall["activeParameter"])
        assertLabel(complete, "int score(int count, String text)")
        assertLabel(openCall, "int consume(int count, String text)")
        assertEquals(JsonPrimitive("unique-synthetic-completion"), openCall["openCallResolution"])
        assertSameAuthority(complete, openCall)
    }

    private fun assertLabel(result: JsonObject, expected: String) = assertEquals(
        JsonPrimitive(expected), result["signatures"]?.jsonArray?.firstOrNull()?.jsonObject?.get("label"),
    )

    private fun assertSameAuthority(first: JsonObject, second: JsonObject) {
        listOf("snapshotHash", "indexGeneration", "contextHash", "sourceAuthority").forEach { key ->
            assertEquals(initial[key], first[key], key)
            assertEquals(initial[key], second[key], key)
        }
    }

    fun rejectMalformedSelector() {
        val malformed = query("malformed-open-call", true, true).toMutableMap().apply {
            put("javaOpenCallSignatureHelp", JsonPrimitive("true"))
        }.let(::JsonObject)
        val refusal = assertFailsWith<JsonRpcException> { daemon.prepareParallelRead(malformed, true) }
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, refusal.code)
    }

    private fun writeMeasurement(serialMillis: List<Long>, parallelMillis: List<Long>) {
        val output = System.getenv("REFACTORKIT_PARALLEL_OPEN_CALL_MEASUREMENT") ?: return
        Files.writeString(Path.of(output), measurementJson(serialMillis, parallelMillis).toString())
    }

    private fun measurementJson(serial: List<Long>, parallel: List<Long>) = buildJsonObject {
        put("jdk", System.getProperty("java.runtime.version"))
        put("os", System.getProperty("os.name"))
        put("architecture", System.getProperty("os.arch"))
        put("availableProcessors", Runtime.getRuntime().availableProcessors())
        put("fixture", "two-document Maven Java 21 MAIN overlay; complete score and unique open consume call")
        put("serialPairMillis", JsonArray(serial.map(::JsonPrimitive)))
        put("parallelPairMillis", JsonArray(parallel.map(::JsonPrimitive)))
        put("serialMedianMillis", serial.sorted()[serial.size / 2])
        put("parallelMedianMillis", parallel.sorted()[parallel.size / 2])
    }

    private fun timed(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
    }

    private fun assertReady(result: JsonObject) = assertEquals(JsonPrimitive("ready"), result["status"], result.toString())

    fun close() = scheduler.close()
}

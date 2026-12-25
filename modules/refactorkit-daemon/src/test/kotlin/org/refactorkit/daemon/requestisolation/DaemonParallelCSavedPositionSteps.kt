package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.daemon.DaemonPreparedRead
import org.refactorkit.daemon.DaemonRequestScheduler
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DaemonParallelCSavedPositionSteps {
    private val daemon = DaemonSession()
    private val responses = LinkedBlockingQueue<JsonRpcResponse>()
    private val firstStarted = CountDownLatch(1)
    private val releaseFirst = CountDownLatch(1)
    private val applyStarted = CountDownLatch(1)
    private val sources = linkedMapOf(
        "first.c" to "static int same(void) { return 11; }\nint first(void) { return same(); }\n",
        "second.c" to "static int same(void) { return 17; }\nint second(void) { return same(); }\n",
    )
    private lateinit var workspace: Path
    private lateinit var toolchain: Path
    private lateinit var opened: JsonObject
    private lateinit var database: String
    private lateinit var scheduler: DaemonRequestScheduler
    private lateinit var peerSymbol: String

    @Given("a daemon with a pinned saved C11 and C17 workspace")
    fun open() {
        workspace = Files.createTempDirectory("rk-parallel-c-cursor-").toRealPath()
        toolchain = Path.of(assertNotNull(System.getenv("REFACTORKIT_C_QUALIFICATION_TOOLCHAIN"))).resolve("usr/bin")
        for ((path, text) in sources) Files.writeString(workspace.resolve(path), text)
        database = buildJsonArray {
            sources.keys.zip(listOf("c11", "c17")).forEach { (path, standard) ->
                add(buildJsonObject {
                    put("directory", workspace.toString())
                    put("file", path)
                    put("arguments", buildJsonArray {
                        listOf(toolchain.resolve("clang-22").toString(), "-std=$standard", "-c", path)
                            .forEach { add(JsonPrimitive(it)) }
                    })
                })
            }
        }.toString()
        Files.writeString(workspace.resolve("compile_commands.json"), database)
        opened = daemon.dispatch("project.open", buildJsonObject { put("root", workspace.toString()) }).jsonObject
        scheduler = DaemonRequestScheduler(
            dispatch = { method, params, cancellation ->
                if (method == "refactor.apply") applyStarted.countDown()
                daemon.dispatch(method, params, cancellation)
            },
            respond = responses::add,
            prepareRead = { params, canRefresh ->
                val prepared = daemon.prepareParallelRead(params, canRefresh)
                if (prepared != null && params["requestId"] == JsonPrimitive("first")) DaemonPreparedRead { cancellation ->
                    firstStarted.countDown()
                    check(releaseFirst.await(90, TimeUnit.SECONDS)) { "Test did not release the pinned first read" }
                    prepared.execute(cancellation)
                } else prepared
            },
        )
    }

    @When("the first parallel C cursor read is held while a peer and Apply arrive")
    fun submit() {
        scheduler.submit(query("first", "first.c", "definition", "background"))
        assertTrue(firstStarted.await(15, TimeUnit.SECONDS), "The C read did not enter the detached read worker")
        scheduler.submit(query("peer", "second.c", "references", "interactive"))
        scheduler.submit(JsonRpcRequest(id = JsonPrimitive("apply"), method = "refactor.apply"))
    }

    @Then("the peer resolves the selected C binding while Apply waits")
    fun peerFinishes() {
        peerSymbol = assertExactResult(response("peer"), "second.c", "references", 1)
        assertFalse(applyStarted.await(100, TimeUnit.MILLISECONDS), "Apply entered before the first C read drained")
    }

    @And("the held C cursor read is {string} before Apply can run")
    fun release(outcome: String) {
        val firstPath = workspace.resolve("first.c")
        val expectedFirst = sources.getValue("first.c") + if (outcome == "stale") "\n" else ""
        if (outcome == "stale") Files.writeString(firstPath, expectedFirst)
        if (outcome == "cancelled") assertTrue(scheduler.cancel("first"))
        releaseFirst.countDown()

        val first = response("first")
        when (outcome) {
            "completed" -> assertTrue(assertExactResult(first, "first.c", "definition", 0) != peerSymbol)
            "cancelled" -> assertEquals(JsonRpcErrorCodes.REQUEST_CANCELLED, first.error?.code)
            "stale" -> {
                val refused = assertNotNull(first.result).jsonObject
                assertEquals(JsonPrimitive("refused"), refused["status"])
                assertEquals(JsonPrimitive("c.navigation.snapshotChanged"), refused["error"]?.jsonObject?.get("code"))
                assertFalse("items" in refused)
            }
            else -> error("Unknown C test outcome $outcome")
        }
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, response("apply").error?.code)
        assertTrue(applyStarted.await(5, TimeUnit.SECONDS))
        assertEquals(expectedFirst, Files.readString(firstPath))
        assertEquals(sources.getValue("second.c"), Files.readString(workspace.resolve("second.c")))
        assertEquals(database, Files.readString(workspace.resolve("compile_commands.json")))
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
    }

    private fun assertExactResult(response: JsonRpcResponse, file: String, kind: String, line: Int): String {
        val result = assertNotNull(response.result, response.error?.message).jsonObject
        assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
        assertEquals(JsonPrimitive("compiler"), result["evidence"])
        assertEquals(JsonPrimitive("captured-family"), result["coverage"])
        assertEquals(JsonPrimitive(kind), result["kind"])
        assertEquals(opened["snapshotHash"], result["snapshotHash"])
        assertEquals(opened["indexGeneration"], result["indexGeneration"])
        assertEquals(JsonPrimitive(sourceDigest(file)), result["sourceAuthority"]?.jsonObject?.get("sha256"))
        val site = result.getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(file), site["path"])
        assertEquals(JsonPrimitive(line), site["range"]?.jsonObject?.get("start")?.jsonObject?.get("line"))
        return result.getValue("symbolId").jsonPrimitive.content
    }

    private fun query(id: String, path: String, kind: String, priority: String): JsonRpcRequest = JsonRpcRequest(
        id = JsonPrimitive(id),
        method = "intelligence.query",
        params = buildJsonObject {
            put("requestId", id)
            put("kind", kind)
            put("languageId", "c")
            put("parallelCSavedPosition", true)
            put("priority", priority)
            put("path", path)
            put("position", buildJsonObject {
                put("line", 1)
                put("character", sources.getValue(path).lines()[1].indexOf("same") + 1)
            })
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
            put("expectedIndexGeneration", opened.getValue("indexGeneration"))
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("cSavedPosition", buildJsonObject { put("expectedSourceSha256", sourceDigest(path)) })
            put("clang", toolchain.resolve("clang-22").toString())
            put("clangd", toolchain.resolve("clangd").toString())
            put("clangFormat", toolchain.resolve("clang-format").toString())
        },
    )

    private fun sourceDigest(path: String): String = MessageDigest.getInstance("SHA-256")
        .digest(sources.getValue(path).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun response(id: String): JsonRpcResponse {
        val response = assertNotNull(responses.poll(60, TimeUnit.SECONDS), "No response for $id")
        assertEquals(JsonPrimitive(id), response.id)
        return response
    }

    @After
    fun close() {
        releaseFirst.countDown()
        if (::scheduler.isInitialized) scheduler.close()
        daemon.close()
        if (::workspace.isInitialized) Files.walk(workspace).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}

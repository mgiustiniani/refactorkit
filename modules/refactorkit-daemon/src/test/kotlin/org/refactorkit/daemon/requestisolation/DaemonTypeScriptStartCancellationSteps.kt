package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SymbolIndex
import org.refactorkit.daemon.DaemonRequestScheduler
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.typescript.*
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DaemonTypeScriptStartCancellationSteps {
    private lateinit var root: Path
    private lateinit var session: DaemonSession
    private lateinit var scheduler: DaemonRequestScheduler
    private val responses = LinkedBlockingQueue<JsonRpcResponse>()
    private var projecting = CountDownLatch(1)
    private var release = CountDownLatch(1)
    private val committing = CountDownLatch(1)
    private val finishCommit = CountDownLatch(1)
    private val blockLease = AtomicBoolean()
    private val failClose = AtomicBoolean()
    private val failLease = AtomicBoolean()
    private val failProjection = AtomicBoolean()
    private val closed = AtomicInteger()
    private lateinit var opened: JsonObject
    private var accepted = false
    private val source = "export function savedValue(): number { return 7; }\n"
    private val config = "{\"compilerOptions\":{\"strict\":true},\"files\":[\"sample.ts\"]}\n"

    @Given("a TypeScript daemon startup paused during its index projection")
    fun prepare() {
        println("DaemonSession code source=${DaemonSession::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-ts-start-cancel-")
        Files.writeString(root.resolve("sample.ts"), source)
        Files.writeString(root.resolve("tsconfig.json"), config)
        val dummy = root.resolve("unused-tool")
        val toolchain = TypeScriptSemanticToolchain(dummy, dummy, dummy, listOf(dummy.toString()),
            TypeScriptToolchainProvenance(nodeVersion = "22.23.0", languageServerVersion = "5.1.3", typeScriptVersion = "5.9.3", evidence = emptyList()))
        session = DaemonSession(toolchainDiscovery = { _, _ -> TypeScriptToolchainDiscovery.Available(toolchain) },
            semanticAdapterFactory = { language, tools, model -> TypeScriptSemanticAdapter(language, tools, model, client()) },
            semanticLeaseFactory = {
                if (failLease.get()) error("controlled lease failure")
                if (blockLease.get()) { committing.countDown(); check(finishCommit.await(5, TimeUnit.SECONDS)) }
                "lease-test"
            })
        opened = session.dispatch("project.open", buildJsonObject { put("root", root.toString()); put("resolveDependencies", false) }).jsonObject
        scheduler = DaemonRequestScheduler(session, responses::add)
    }

    private fun client(): TypeScriptSemanticClient {
        var running = false
        return Proxy.newProxyInstance(TypeScriptSemanticClient::class.java.classLoader,
            arrayOf(TypeScriptSemanticClient::class.java, CancellableTypeScriptSymbolClient::class.java)) { _, method, args ->
            when (method.name) {
                "start" -> { running = true; null }
                "close" -> {
                    if (running) closed.incrementAndGet()
                    running = false
                    if (failClose.get()) error("controlled cleanup failure")
                    null
                }
                "isRunning" -> running
                "getProvenance" -> null
                "supports" -> true
                "buildSymbolProjection", "buildCancellableSymbolProjection" -> {
                    projecting.countDown()
                    val token = args?.lastOrNull() as? SemanticCancellationToken
                    while (!release.await(10, TimeUnit.MILLISECONDS) && token?.isCancellationRequested() != true) { }
                    if (token?.isCancellationRequested() == true) TypeScriptClientSymbolProjection.Refused("semantic.requestCancelled", "cancelled")
                    else if (failProjection.get()) TypeScriptClientSymbolProjection.Refused("typescript.symbolCancellationUnavailable", "unsupported")
                    else TypeScriptClientSymbolProjection.Available(SymbolIndex(emptyList()), false)
                }
                else -> error("unexpected client call: ${method.name}")
            }
        } as TypeScriptSemanticClient
    }

    @When("the opted-in startup is cancelled before its index is committed")
    fun cancel() {
        submitStart("first")
        assertTrue(projecting.await(5, TimeUnit.SECONDS))
        accepted = scheduler.cancel("first")
        release.countDown()
    }

    @Then("no TypeScript lease or index is published and a later start succeeds")
    fun verify() {
        assertTrue(accepted)
        assertEquals(JsonRpcErrorCodes.REQUEST_CANCELLED, response("first").error?.code)
        val methods = session.dispatch("server.capabilities", null).jsonObject.getValue("methods").jsonArray
        val capability = methods.map { it.jsonObject }.single { it["name"] == JsonPrimitive("typescript.semantic.start") }
        assertEquals(JsonPrimitive(true), capability.getValue("features").jsonObject["cancellableIndexStart"])
        val status = session.dispatch("index.status", null).jsonObject
        assertEquals(opened.getValue("indexGeneration"), status.getValue("generation"))
        assertTrue(status.getValue("providers").jsonArray.none { it.jsonObject["languageId"] == JsonPrimitive("typescript") })
        assertEquals(1, closed.get())
        assertEquals(JsonPrimitive(false), session.dispatch("typescript.semantic.stop", null).jsonObject["stopped"])
        val direct = assertFailsWith<JsonRpcException> {
            session.dispatch("typescript.semantic.start", buildJsonObject { put("cancellableIndex", true) })
        }
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, direct.code)
        assertTrue(direct.message.contains("requestId"))
        scheduler.submit(JsonRpcRequest(id = JsonPrimitive("invalid-id"), method = "typescript.semantic.start", params = buildJsonObject {
            put("languageId", "typescript"); put("requestId", 7); put("cancellableIndex", true)
        }))
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, response("invalid-id").error?.code)
        scheduler.submit(JsonRpcRequest(id = JsonPrimitive("invalid-flag"), method = "typescript.semantic.start", params = buildJsonObject {
            put("languageId", "typescript"); put("requestId", "invalid-flag"); put("cancellableIndex", "true")
        }))
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, response("invalid-flag").error?.code)
        assertEquals(1, closed.get())
        blockLease.set(true)
        submitStart("second")
        assertTrue(committing.await(5, TimeUnit.SECONDS))
        assertFalse(scheduler.cancel("second"))
        finishCommit.countDown()
        val next = assertNotNull(response("second").result).jsonObject
        assertEquals(JsonPrimitive("started"), next["status"])
        assertTrue(next.getValue("semanticLease").jsonPrimitive.content.isNotBlank())
        assertEquals(JsonPrimitive("ready"), next.getValue("index").jsonObject["status"])
        assertEquals(JsonPrimitive(true), session.dispatch("typescript.semantic.stop", null).jsonObject["stopped"])
        assertEquals(2, closed.get())
        projecting = CountDownLatch(1)
        release = CountDownLatch(1)
        failClose.set(true)
        submitStart("cleanup-failure")
        assertTrue(projecting.await(5, TimeUnit.SECONDS))
        assertTrue(scheduler.cancel("cleanup-failure"))
        release.countDown()
        assertEquals(JsonRpcErrorCodes.INTERNAL_ERROR, response("cleanup-failure").error?.code)
        assertEquals(3, closed.get())
        assertEquals(JsonPrimitive(false), session.dispatch("typescript.semantic.stop", null).jsonObject["stopped"])
        failClose.set(false)
        failLease.set(true)
        val generation = session.dispatch("index.status", null).jsonObject.getValue("generation")
        submitStart("lease-failure")
        assertEquals(JsonRpcErrorCodes.INTERNAL_ERROR, response("lease-failure").error?.code)
        assertEquals(4, closed.get())
        assertEquals(generation, session.dispatch("index.status", null).jsonObject.getValue("generation"))
        assertEquals(JsonPrimitive(false), session.dispatch("typescript.semantic.stop", null).jsonObject["stopped"])
        failLease.set(false)
        failProjection.set(true)
        submitStart("unqualified-projection")
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, response("unqualified-projection").error?.code)
        assertEquals(5, closed.get())
        assertEquals(generation, session.dispatch("index.status", null).jsonObject.getValue("generation"))
        assertEquals(JsonPrimitive(false), session.dispatch("typescript.semantic.stop", null).jsonObject["stopped"])
    }

    private fun submitStart(id: String) = scheduler.submit(JsonRpcRequest(id = JsonPrimitive(id), method = "typescript.semantic.start", params = buildJsonObject {
        put("languageId", "typescript"); put("requestId", id); put("cancellableIndex", true)
    }))

    private fun response(id: String): JsonRpcResponse = checkNotNull(responses.poll(10, TimeUnit.SECONDS)).also { assertEquals(JsonPrimitive(id), it.id) }

    @And("the TypeScript workspace inputs remain unchanged")
    fun verifyInputs() {
        assertEquals(source, Files.readString(root.resolve("sample.ts")))
        assertEquals(config, Files.readString(root.resolve("tsconfig.json")))
        assertTrue(!Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @After
    fun close() {
        release.countDown()
        finishCommit.countDown()
        if (::scheduler.isInitialized) scheduler.close()
        if (::session.isInitialized) session.close()
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }
}

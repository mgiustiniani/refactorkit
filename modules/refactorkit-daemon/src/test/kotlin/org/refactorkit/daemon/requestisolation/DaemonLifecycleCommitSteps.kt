package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.daemon.DaemonRequestScheduler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DaemonLifecycleCommitSteps {
    private val responses = LinkedBlockingQueue<JsonRpcResponse>()
    private val started = CountDownLatch(1)
    private val attempt = CountDownLatch(1)
    private val committed = CountDownLatch(1)
    private val finish = CountDownLatch(1)
    private val changes = AtomicInteger()
    private lateinit var scheduler: DaemonRequestScheduler
    private var phase = ""
    private var cancellationAccepted = false

    @Given("a daemon scheduler with a staged lifecycle operation")
    fun prepare() {
        println("DaemonRequestScheduler code source=${DaemonRequestScheduler::class.java.protectionDomain.codeSource.location}")
        scheduler = DaemonRequestScheduler(dispatch = { _, _, token ->
            started.countDown()
            check(attempt.await(5, TimeUnit.SECONDS))
            val gate = token.javaClass.methods.singleOrNull { it.name == "tryCommitLifecycle" && it.parameterCount == 0 }
            val allowed = if (gate == null) true else gate.apply { isAccessible = true }.invoke(token) as Boolean
            if (allowed) changes.incrementAndGet()
            committed.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            JsonPrimitive("finished")
        }, respond = responses::add)
    }

    @When("cancellation arrives {string} the lifecycle commit")
    fun cancel(whenPhase: String) {
        phase = whenPhase
        scheduler.submit(JsonRpcRequest(id = JsonPrimitive("rpc"), method = "intelligence.query", params = buildJsonObject {
            put("requestId", "lifecycle"); put("kind", "workspaceSymbols")
        }))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        if (phase == "before") {
            cancellationAccepted = scheduler.cancel("lifecycle")
            attempt.countDown()
            assertTrue(committed.await(5, TimeUnit.SECONDS))
        } else {
            attempt.countDown()
            assertTrue(committed.await(5, TimeUnit.SECONDS))
            cancellationAccepted = scheduler.cancel("lifecycle")
        }
        finish.countDown()
    }

    @Then("cancellation and the lifecycle result agree on the committed state")
    fun verify() {
        val response = checkNotNull(responses.poll(5, TimeUnit.SECONDS))
        if (phase == "before") {
            assertTrue(cancellationAccepted)
            assertEquals(0, changes.get())
            assertEquals(JsonRpcErrorCodes.REQUEST_CANCELLED, response.error?.code)
        } else {
            assertFalse(cancellationAccepted)
            assertEquals(1, changes.get())
            assertEquals(JsonPrimitive("finished"), response.result)
        }
    }

    @After
    fun close() {
        attempt.countDown()
        finish.countDown()
        if (::scheduler.isInitialized) scheduler.close()
    }
}

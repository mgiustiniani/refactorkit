package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.daemon.DaemonPreparedRead
import org.refactorkit.daemon.DaemonRequestScheduler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DaemonParallelIndexReadSteps {
    private val responses = LinkedBlockingQueue<JsonRpcResponse>()
    private val backgroundStarted = CountDownLatch(1)
    private val releaseBackground = CountDownLatch(1)
    private val controlStarted = CountDownLatch(1)
    private val generation = AtomicInteger(1)
    private lateinit var scheduler: DaemonRequestScheduler

    @Given("a daemon scheduler with two snapshot reads and a control barrier")
    fun prepareScheduler() {
        scheduler = DaemonRequestScheduler(
            dispatch = { method, _, _ ->
                assertEquals("project.open", method)
                controlStarted.countDown()
                JsonPrimitive(generation.incrementAndGet())
            },
            respond = responses::add,
            prepareRead = { params, canRefresh ->
                val requestId = params.getValue("requestId").jsonPrimitive.content
                val captured = generation.get()
                if (requestId == "interactive") assertFalse(canRefresh)
                DaemonPreparedRead {
                    if (requestId == "background") {
                        backgroundStarted.countDown()
                        assertTrue(releaseBackground.await(10, TimeUnit.SECONDS))
                    }
                    JsonPrimitive(captured)
                }
            },
        )
    }

    @When("overlapping reads are followed by a control request")
    fun submitReadsAndControl() {
        scheduler.submit(query("background", "background"))
        assertTrue(backgroundStarted.await(5, TimeUnit.SECONDS))
        scheduler.submit(query("interactive", "interactive"))
        scheduler.submit(JsonRpcRequest(id = JsonPrimitive("control"), method = "project.open"))
        scheduler.submit(query("after", "interactive"))
    }

    @Then("the interactive read completes while the background read is active")
    fun interactiveCompletesFirst() {
        assertEquals(JsonPrimitive(1), response("interactive").result)
        assertFalse(controlStarted.await(100, TimeUnit.MILLISECONDS))
        assertTrue(scheduler.cancel("background"))
        assertFalse(controlStarted.await(100, TimeUnit.MILLISECONDS))
    }

    @And("the control request waits for the reads to finish")
    fun waitsForReadCompletion() {
        releaseBackground.countDown()
        assertEquals(JsonRpcErrorCodes.REQUEST_CANCELLED, response("background").error?.code)
        assertEquals(JsonPrimitive(2), response("control").result)
        assertEquals(JsonPrimitive(2), response("after").result)
    }

    private fun response(requestId: String): JsonRpcResponse {
        val result = checkNotNull(responses.poll(5, TimeUnit.SECONDS)) { "No response for ${requestId}" }
        assertEquals(JsonPrimitive(requestId), result.id)
        return result
    }

    private fun query(id: String, priority: String) = JsonRpcRequest(
        id = JsonPrimitive(id),
        method = "intelligence.query",
        params = buildJsonObject {
            put("requestId", id)
            put("priority", priority)
            put("parallelIndexRead", true)
        },
    )

    @After
    fun close() {
        releaseBackground.countDown()
        if (::scheduler.isInitialized) scheduler.close()
    }
}

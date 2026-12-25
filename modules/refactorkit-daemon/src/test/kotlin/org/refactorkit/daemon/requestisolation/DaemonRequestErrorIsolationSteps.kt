package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.daemon.DaemonPreparedRead
import org.refactorkit.daemon.DaemonRequestScheduler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DaemonRequestErrorIsolationSteps {
    private val dispatcherFailed = AtomicBoolean(false)
    private val responses = LinkedBlockingQueue<JsonRpcResponse>()
    private val failurePending = CountDownLatch(1)
    private val releaseFailure = CountDownLatch(1)
    private lateinit var scheduler: DaemonRequestScheduler
    private var failedRequestResponse: JsonRpcResponse? = null

    @Given("a daemon request dispatcher raises an assertion error once")
    fun dispatcherRaisesAssertionErrorOnce() {
        scheduler = DaemonRequestScheduler({ method, _, _ ->
            if (method == "intelligence.query" && dispatcherFailed.compareAndSet(false, true)) {
                throw AssertionError("simulated non-fatal query handler failure")
            }
            JsonPrimitive("follow-up-ok")
        }, responses::offer)
    }

    @When("the failing request and a valid follow-up are submitted to one daemon scheduler")
    fun submitFailingRequestAndFollowUp() {
        scheduler.submit(JsonRpcRequest(
            id = JsonPrimitive("query-failure"),
            method = "intelligence.query",
            params = buildJsonObject {
                put("requestId", "failing-query")
                put("priority", "interactive")
            },
        ))
        scheduler.submit(JsonRpcRequest(id = JsonPrimitive("follow-up"), method = "project.summary"))
    }

    @Then("the failing request receives a JSON-RPC internal error response")
    fun failingRequestReceivesInternalError() {
        failedRequestResponse = responses.poll(2, TimeUnit.SECONDS)
        assertNotNull(failedRequestResponse, "the failed request must receive a response")
        assertEquals(JsonPrimitive("query-failure"), failedRequestResponse!!.id)
        assertEquals(JsonRpcErrorCodes.INTERNAL_ERROR, failedRequestResponse!!.error?.code)
    }

    @Given("a daemon query can fail during {string}")
    fun stageRequestFailure(stage: String) {
        scheduler = DaemonRequestScheduler(
            dispatch = { method, _, _ ->
                if (method == "intelligence.query") {
                    assertEquals("serial execution", stage)
                    failAfterRelease()
                }
                JsonPrimitive("follow-up-ok")
            },
            respond = responses::offer,
            prepareRead = { _, _ ->
                when (stage) {
                    "parallel preparation" -> failAfterRelease()
                    "parallel execution" -> DaemonPreparedRead { failAfterRelease() }
                    "serial execution" -> null
                    else -> error("Unknown failure stage: $stage")
                }
            },
        )
    }

    private fun failAfterRelease(): Nothing {
        failurePending.countDown()
        assertTrue(releaseFailure.await(5, TimeUnit.SECONDS), "The query failure was never released")
        dispatcherFailed.set(true)
        throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Controlled query refusal")
    }

    @When("the client chooses {string} while the failing query is active")
    fun chooseBeforeFailure(decision: String) {
        scheduler.submit(JsonRpcRequest(
            id = JsonPrimitive("query-failure"),
            method = "intelligence.query",
            params = buildJsonObject {
                put("requestId", "failing-query")
                put("parallelCSavedPosition", true)
            },
        ))
        assertTrue(failurePending.await(5, TimeUnit.SECONDS), "The query did not reach the failure stage")
        scheduler.submit(JsonRpcRequest(id = JsonPrimitive("follow-up"), method = "project.summary"))
        when (decision) {
            "cancel" -> assertTrue(scheduler.cancel("failing-query"))
            "wait" -> Unit
            else -> error("Unknown client decision: $decision")
        }
        releaseFailure.countDown()
    }

    @Then("the query receives the {string} response exactly once")
    fun queryResponseMatchesDecision(outcome: String) {
        val response = checkNotNull(responses.poll(5, TimeUnit.SECONDS)) { "No terminal query response" }
        assertEquals(JsonPrimitive("query-failure"), response.id)
        val expected = when (outcome) {
            "cancellation" -> JsonRpcErrorCodes.REQUEST_CANCELLED
            "refusal" -> JsonRpcErrorCodes.INVALID_PARAMS
            else -> error("Unknown response outcome: $outcome")
        }
        assertEquals(expected, response.error?.code)
        assertFalse(scheduler.cancel("failing-query"), "The completed query still accepted cancellation")
    }

    @And("the follow-up receives a success response from the same scheduler")
    fun followUpSucceedsOnSameScheduler() {
        val followUpResponse = responses.poll(2, TimeUnit.SECONDS)
        assertNotNull(followUpResponse, "the same daemon worker must process the follow-up")
        assertEquals(JsonPrimitive("follow-up"), followUpResponse!!.id)
        assertEquals(JsonPrimitive("follow-up-ok"), followUpResponse!!.result)
        assertTrue(dispatcherFailed.get())
        assertTrue(responses.isEmpty(), "Unexpected duplicate response")
    }

    @After
    fun closeScheduler() {
        releaseFailure.countDown()
        if (::scheduler.isInitialized) scheduler.close()
    }
}

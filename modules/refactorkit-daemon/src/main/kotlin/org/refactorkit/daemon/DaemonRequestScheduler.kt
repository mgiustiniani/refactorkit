package org.refactorkit.daemon

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.refactorkit.c.CSavedCompilerPositionQuery
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.JsonRpcResponse
import org.refactorkit.core.ProtocolLimits
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.errorResponse
import org.refactorkit.core.isNotification
import org.refactorkit.core.successResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal fun interface DaemonPreparedRead {
    fun execute(cancellation: SemanticCancellationToken): JsonElement
}

/** Publishes fully detached reads concurrently and drains them before serial dispatch. */
internal class DaemonRequestScheduler(
    private val dispatch: (String, JsonObject?, SemanticCancellationToken) -> JsonElement,
    private val respond: (JsonRpcResponse) -> Unit,
    private val prepareRead: (JsonObject, Boolean) -> DaemonPreparedRead? = { _, _ -> null },
) : AutoCloseable {
    constructor(session: DaemonSession, respond: (JsonRpcResponse) -> Unit) : this(
        session::dispatch, respond, session::prepareParallelRead,
    )

    private val sequence = AtomicLong()
    private val queue = PriorityBlockingQueue<ScheduledRequest>()
    private val registrations = ConcurrentHashMap<String, ScheduledRequest>()
    private val running = AtomicBoolean(true)
    private val readSlots = Semaphore(READ_WORKERS)
    private val readWorkers = Executors.newFixedThreadPool(READ_WORKERS) { operation ->
        Thread(operation, "refactorkit-daemon-index-read").apply { isDaemon = true }
    }
    private var barrierGroup = 0L
    private val worker = Thread(::runLoop, "refactorkit-daemon-dispatch").apply {
        isDaemon = true
        start()
    }

    @Synchronized
    fun submit(request: JsonRpcRequest) {
        check(running.get()) { "daemon request scheduler is closed" }
        val params = request.params as? JsonObject
        val query = request.method == "intelligence.query" || request.method == "kotlin.dependencySource"
        val lifecycle = request.method == "typescript.semantic.start" && params?.get("cancellableIndex") == JsonPrimitive(true)
        val cancellable = query || lifecycle || request.method in setOf("kotlin.script.query", "kotlin.symbols", "kotlin.entryPoints")
        val requestId = if (request.method == "project.dependencyCycles" && params != null) {
            try {
                dependencyCycleCancellationId(params)
            } catch (failure: JsonRpcException) {
                if (!isNotification(request)) publish(request, errorResponse(request.id, failure))
                return
            }
        } else if (cancellable) params?.string("requestId") else null
        if (lifecycle) {
            val semanticId = params?.get("requestId") as? JsonPrimitive
            if (semanticId?.isString != true || requestId.isNullOrBlank() ||
                requestId.length > ProtocolLimits.MAX_DIAGNOSTICS_REQUEST_ID_CHARS) {
                if (!isNotification(request)) publish(request, errorResponse(
                    request.id, JsonRpcErrorCodes.INVALID_PARAMS, "Cancellable startup requestId is missing or exceeds its bound",
                ))
                return
            }
        }
        if (isEntryPointQuery(request)) {
            if (!DaemonResponseEncoder.validEntryPointRpcId(request.id)) {
                if (!isNotification(request)) publish(request, errorResponse(
                    kotlinx.serialization.json.JsonNull, JsonRpcErrorCodes.INVALID_REQUEST,
                    "Entry-point RPC id must be a string or number within 1024 encoded UTF-8 bytes",
                ))
                return
            }
            val semanticId = params?.get("requestId") as? JsonPrimitive
            if (semanticId?.isString != true || requestId.isNullOrBlank() ||
                requestId.length > ProtocolLimits.MAX_DIAGNOSTICS_REQUEST_ID_CHARS) {
                if (!isNotification(request)) publish(request, errorResponse(
                    request.id, JsonRpcErrorCodes.INVALID_PARAMS, "Entry-point requestId is missing or exceeds its bound",
                ))
                return
            }
        }
        if (queue.size >= ProtocolLimits.MAX_DAEMON_QUEUED_REQUESTS) {
            if (!isNotification(request)) publish(request, errorResponse(
                request.id, JsonRpcErrorCodes.INVALID_REQUEST, "Daemon request queue capacity exceeded",
            ))
            return
        }
        val cancellation = CancellationSource()
        val task = ScheduledRequest(
            request = request,
            params = params,
            cancellation = cancellation,
            semanticRequestId = requestId,
            cancellableLifecycle = lifecycle,
            group = barrierGroup,
            priority = if (query) priority(params?.string("priority")) else CONTROL_PRIORITY,
            sequence = sequence.getAndIncrement(),
        )
        if (!query) barrierGroup++
        if (requestId != null && registrations.putIfAbsent(requestId, task) != null) {
            if (!isNotification(request)) publish(request, errorResponse(
                request.id, JsonRpcErrorCodes.INVALID_REQUEST, "Duplicate active intelligence requestId: $requestId",
            ))
            return
        }
        queue.put(task)
    }

    fun cancel(requestId: String): Boolean {
        val task = registrations[requestId] ?: return false
        if (!task.cancellation.cancel()) return false
        if (queue.remove(task)) complete(task, cancelledResponse(task.request))
        return true
    }

    private fun runLoop() {
        while (running.get()) {
            try {
                awaitReadSlots(1)
                schedule(queue.take())
            } catch (_: InterruptedException) {
                if (!running.get()) return
            }
        }
    }

    private fun schedule(task: ScheduledRequest) {
        if (task.cancellation.isCancellationRequested()) {
            complete(task, cancelledResponse(task.request))
            return
        }
        val read = try {
            val params = task.params
            if (task.request.method == "intelligence.query" && params != null && requestsParallelRead(params)) {
                prepareRead(params, readSlots.availablePermits() == READ_WORKERS)
            } else null
        } catch (failure: Throwable) {
            complete(task, failureResponse(task.request, failure))
            return
        }
        if (read == null) {
            awaitReadSlots(READ_WORKERS)
            execute(task) { dispatch(task.request.method, task.params, task.cancellation) }
        } else {
            launchRead(task, read)
        }
    }

    private fun requestsParallelRead(params: JsonObject): Boolean =
        params["parallelIndexRead"] == JsonPrimitive(true) || params["parallelJavaSignatureHelp"] == JsonPrimitive(true) ||
            params[CSavedCompilerPositionQuery.PARALLEL_FEATURE] == JsonPrimitive(true)

    private fun launchRead(task: ScheduledRequest, read: DaemonPreparedRead) {
        readSlots.acquire()
        try {
            readWorkers.execute {
                try {
                    execute(task) { read.execute(task.cancellation) }
                } finally {
                    readSlots.release()
                }
            }
        } catch (failure: RejectedExecutionException) {
            readSlots.release()
            if (running.get()) complete(task, failureResponse(task.request, failure))
        }
    }

    private fun awaitReadSlots(count: Int) {
        readSlots.acquire(count)
        readSlots.release(count)
    }

    private fun execute(task: ScheduledRequest, work: () -> JsonElement) {
        val request = task.request
        val response = if (task.cancellation.isCancellationRequested()) {
            cancelledResponse(request)
        } else try {
            successResponse(request.id, work())
        } catch (failure: Throwable) {
            failureResponse(request, failure)
        }
        complete(task, response)
    }

    private fun failureResponse(request: JsonRpcRequest, failure: Throwable): JsonRpcResponse = when (failure) {
        is VirtualMachineError -> throw failure
        is ThreadDeath -> throw failure
        is JsonRpcException -> errorResponse(request.id, failure)
        else -> errorResponse(request.id, JsonRpcErrorCodes.INTERNAL_ERROR, "Internal error")
    }

    private fun complete(task: ScheduledRequest, response: JsonRpcResponse) {
        val committed = task.cancellation.commitResponse()
        // The staged TypeScript start must still report errors encountered during cleanup.
        val lifecycleFailure = task.cancellableLifecycle && response.error != null
        val completed = if (committed || lifecycleFailure) response else cancelledResponse(task.request)
        task.semanticRequestId?.let { registrations.remove(it, task) }
        if (!isNotification(task.request)) publish(task.request, completed)
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        registrations.values.forEach { it.cancellation.cancel() }
        worker.interrupt()
        readWorkers.shutdownNow()
        worker.join(2_000)
        readWorkers.awaitTermination(2_000, TimeUnit.MILLISECONDS)
        queue.clear()
        registrations.clear()
    }

    private fun isEntryPointQuery(request: JsonRpcRequest): Boolean =
        request.method == "intelligence.query" && (request.params as? JsonObject)?.string("kind") == "entryPoints"

    private fun publish(request: JsonRpcRequest, response: JsonRpcResponse) {
        respond(if (isEntryPointQuery(request)) DaemonResponseEncoder.boundEntryPointResponse(response) else response)
    }

    private fun priority(value: String?): Int = when (value ?: "interactive") {
        "interactive" -> 0
        "normal" -> 1
        "background" -> 2
        else -> 1 // DaemonSession performs typed protocol validation.
    }

    private fun cancelledResponse(request: JsonRpcRequest) = errorResponse(
        request.id, JsonRpcErrorCodes.REQUEST_CANCELLED, "Request cancelled",
    )

    private data class ScheduledRequest(
        val request: JsonRpcRequest,
        val params: JsonObject?,
        val cancellation: CancellationSource,
        val semanticRequestId: String?,
        val cancellableLifecycle: Boolean,
        val group: Long,
        val priority: Int,
        val sequence: Long,
    ) : Comparable<ScheduledRequest> {
        override fun compareTo(other: ScheduledRequest): Int =
            compareValuesBy(this, other, ScheduledRequest::group, ScheduledRequest::priority, ScheduledRequest::sequence)
    }

    private class CancellationSource : DaemonLifecycleCommitToken {
        private val state = java.util.concurrent.atomic.AtomicInteger(ACTIVE)
        override fun isCancellationRequested(): Boolean = state.get() == CANCELLED
        override fun tryCommitLifecycle(): Boolean = state.compareAndSet(ACTIVE, COMMITTED)

        // An already committed lifecycle keeps its result. Otherwise the response and cancellation arbitrate here.
        fun commitResponse(): Boolean = state.compareAndSet(ACTIVE, COMMITTED) || state.get() == COMMITTED

        fun cancel(): Boolean {
            while (true) when (state.get()) {
                CANCELLED -> return true
                COMMITTED -> return false
                else -> if (state.compareAndSet(ACTIVE, CANCELLED)) return true
            }
        }

        companion object {
            private const val ACTIVE = 0
            private const val CANCELLED = 1
            private const val COMMITTED = 2
        }
    }

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.content

    private companion object {
        const val CONTROL_PRIORITY = 3
        const val READ_WORKERS = 2
    }
}


/** The optional daemon execution identity is separate from the shared inspection request. */
internal fun dependencyCycleCancellationId(params: JsonObject): String? {
    val value = params["requestId"] ?: return null
    val id = (value as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
    if (id.isNullOrBlank() || id.length > ProtocolLimits.MAX_DIAGNOSTICS_REQUEST_ID_CHARS || id.any(Char::isISOControl)) {
        throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Dependency inspection requestId must be a bounded nonblank string")
    }
    return id
}

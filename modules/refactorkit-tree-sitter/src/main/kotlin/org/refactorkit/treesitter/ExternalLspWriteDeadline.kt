package org.refactorkit.treesitter

import org.refactorkit.core.SemanticCancellationToken
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Observes one in-flight frame write without assuming that pipe writes are interruptible. */
internal object ExternalLspWriteDeadline {
    fun await(
        write: Future<*>, deadline: Long, method: String, timeoutMillis: Long,
        cancellation: SemanticCancellationToken, stopping: () -> Boolean,
    ): ExternalSemanticFailure? {
        while (true) {
            if (stopping()) return ExternalSemanticFailure("semantic.sessionClosed", "External semantic session is stopping")
            if (cancellation.isCancellationRequested()) return ExternalSemanticFailure(
                "semantic.requestCancelled", "LSP request '$method' was cancelled",
            )
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return ExternalSemanticFailure(
                "semantic.requestTimeout", "LSP request '$method' exceeded ${timeoutMillis}ms",
            )
            try {
                write.get(minOf(25L, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)), TimeUnit.MILLISECONDS)
                return null
            } catch (_: TimeoutException) {
                // Observe cancellation and the deadline while the process pipe is full.
            } catch (failure: ExecutionException) {
                return ExternalSemanticFailure("semantic.protocolFailure", failure.cause?.message ?: "LSP protocol write failed")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ExternalSemanticFailure("semantic.requestCancelled", "LSP request '$method' was cancelled")
            }
        }
    }
}

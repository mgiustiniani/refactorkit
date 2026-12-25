package org.refactorkit.c

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/**
 * One retained discovery per read session. A hit still validates native inputs
 * against their captured bytes. Source snapshots and compiler results belong to
 * the individual query and are never retained here.
 */
class CReadToolchainSession {
    private val discoverer = ClangToolchainDiscoverer()
    private val retained = AtomicReference(Slot(null))

    internal fun discover(request: ClangToolchainRequest): ClangToolchainDiscovery {
        val paths = listOfNotNull(request.clangExecutable, request.clangdExecutable, request.clangFormatExecutable)
        if (!request.workspaceRoot.isAbsolute || paths.size != 3 || paths.any { !it.isAbsolute }) {
            return discoverer.discover(request)
        }

        val slot = retained.get()
        val previous = slot.discovery
        if (previous != null && previous.request == request && selectorsAvailable(request, paths) &&
            CCompilationSnapshotCapture.compilerIsCurrent(previous.result.toolchain)
        ) {
            return previous.result
        }

        val discovery = discoverer.discover(request)
        val next = (discovery as? ClangToolchainDiscovery.Available)?.let { available ->
            val toolchain = available.toolchain
            if (toolchain.resources !is ClangResourceCaptureResult.Captured) null else {
                val evidence = Collections.unmodifiableList(ArrayList(toolchain.provenance.evidence))
                val snapshot = toolchain.copy(provenance = toolchain.provenance.copy(evidence = evidence))
                CapturedDiscovery(request.copy(readOnlySdks = request.readOnlySdks.toList()), ClangToolchainDiscovery.Available(snapshot))
            }
        }
        // A slower request cannot replace evidence already published by another request.
        retained.compareAndSet(slot, Slot(next))
        return discovery
    }

    private fun selectorsAvailable(request: ClangToolchainRequest, paths: List<Path>): Boolean = runCatching {
        Files.isDirectory(request.workspaceRoot.normalize(), NOFOLLOW_LINKS) && paths.all { requested ->
            val path = requested.normalize()
            Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.isExecutable(path)
        }
    }.getOrDefault(false)

    private data class CapturedDiscovery(val request: ClangToolchainRequest, val result: ClangToolchainDiscovery.Available)
    private class Slot(val discovery: CapturedDiscovery?)
}

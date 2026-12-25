package org.refactorkit.java

import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import java.nio.file.Path

/** Owns one detached saved-source analysis for a workspace's serialized Java reads. */
class JavaProjectContextReadSession {
    private val provider = JavaEffectiveProjectContextProvider()
    internal var retainedAnalysis: JavaSavedContextAnalysis? = null
        private set

    fun read(
        request: JavaProjectContextRequest,
        scan: () -> ProjectSnapshot,
        cancellation: SemanticCancellationToken,
    ): JavaProjectContextResolution {
        val result = provider.read(request, scan, cancellation, retainedAnalysis)
        if (result is JavaProjectContextResolution.Available && !cancellation.isCancellationRequested()) {
            retain(result.view, request.contextSchemaVersion)
        }
        return result
    }

    /** Reacquires project authority and rechecks it after the bound read. */
    fun <T> readBound(
        request: JavaProjectContextRequest,
        scan: () -> ProjectSnapshot,
        cancellation: SemanticCancellationToken,
        query: (JavaBoundContext) -> T,
    ): JavaBoundReadResult<T> {
        val previous = retainedAnalysis?.forBoundRead(request.contextSchemaVersion)
        val result = JavaBoundContext.read(request, scan, cancellation, previous, query)
        if (result is JavaBoundReadResult.Available && !cancellation.isCancellationRequested()) {
            retain(result.context.view, result.context.contextSchemaVersion)
        }
        return result
    }

    internal fun retain(view: JavaProjectContextView, schemaVersion: String): JavaSavedContextKey? {
        retainedAnalysis = JavaSavedContextAnalysis.capture(view, schemaVersion)
        return retainedAnalysis?.key
    }

    fun clear() {
        retainedAnalysis = null
    }
}

internal data class JavaSavedContextKey(
    val workspaceRoot: Path,
    val snapshotHash: String,
    val contextHash: String,
    val schemaVersion: String,
) {
    fun matches(snapshot: ProjectSnapshot, contextHash: String, schemaVersion: String): Boolean =
        workspaceRoot == snapshot.workspace.root && snapshotHash == snapshot.hash &&
            this.contextHash == contextHash && this.schemaVersion == schemaVersion
}

/** A fresh context acquisition must reproduce the complete authority before using this analysis. */
internal class JavaSavedContextAnalysis private constructor(
    val key: JavaSavedContextKey,
    val result: JdtAuthoritativeJavaAnalysisResolution.Available,
) {
    fun forBoundRead(schemaVersion: String): JavaSavedContextAnalysis? {
        if (key.schemaVersion == schemaVersion) return this
        // The v2 and v3 wire forms share the same analysis policy. The provider
        // still checks the workspace, snapshot and context hash before reuse.
        if (key.schemaVersion !in equivalentBoundReadSchemas || schemaVersion !in equivalentBoundReadSchemas) return null
        return JavaSavedContextAnalysis(key.copy(schemaVersion = schemaVersion), result)
    }

    companion object {
        private val equivalentBoundReadSchemas = setOf(JavaProjectContextRequest.DEFAULT_CONTEXT_SCHEMA_VERSION, "java-project-context-v3")

        fun capture(view: JavaProjectContextView, schemaVersion: String): JavaSavedContextAnalysis? {
            val analysis = view.analysis ?: return null
            val snapshot = view.snapshot
            val sources = snapshot.files.filter { it.languageId == "java" }
            if (sources.size > 1_000 || sources.sumOf { it.content.length.toLong() } > 8_388_608) return null
            if (analysis.analysis.snapshotHash != snapshot.hash) return null
            val key = JavaSavedContextKey(snapshot.workspace.root, snapshot.hash, view.contextHash, schemaVersion)
            return JavaSavedContextAnalysis(key, analysis)
        }
    }
}

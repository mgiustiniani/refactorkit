package org.refactorkit.c

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.refactorkit.core.ImmutableEditorOverlayDocument
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.WorkspaceIndex
import java.nio.file.Path

/** Shares retained toolchain discovery across the saved compiler queries of one caller session. */
class CSavedCompilerQuerySession {
    private val toolchain = CReadToolchainSession()

    fun search(snapshot: ProjectSnapshot, params: JsonObject): JsonArray =
        CCompilerSymbolSearch.search(snapshot, params) { discover(snapshot, params) }

    fun definition(snapshot: ProjectSnapshot, params: JsonObject): JsonObject =
        CCompilerSymbolNavigation.definition(snapshot, params) { discover(snapshot, params) }

    fun references(snapshot: ProjectSnapshot, params: JsonObject): JsonArray =
        CCompilerSymbolNavigation.references(snapshot, params) { discover(snapshot, params) }

    fun position(
        snapshot: ProjectSnapshot,
        index: WorkspaceIndex,
        params: JsonObject,
        cancellation: SemanticCancellationToken,
    ): JsonObject = CSavedCompilerPositionQuery.execute(snapshot, index, params, cancellation) {
        discover(snapshot, params)
    }

    fun editorQuery(
        root: Path,
        operation: CCompilerEditorQuery,
        params: JsonObject,
        documents: List<ImmutableEditorOverlayDocument>,
    ): JsonElement = CCompilerEditorQueries.execute(root, operation, params, documents) {
        CToolchainRequestJson.discoverRead(root, params, toolchain)
    }

    private fun discover(snapshot: ProjectSnapshot, params: JsonObject): ClangSemanticToolchain =
        CToolchainRequestJson.discoverRead(snapshot.workspace.root, params, toolchain)
}

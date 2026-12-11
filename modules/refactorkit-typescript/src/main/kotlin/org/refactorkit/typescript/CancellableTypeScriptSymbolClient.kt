package org.refactorkit.typescript

import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken

/** Optional capability for clients that can honour cancellation during symbol projection. */
interface CancellableTypeScriptSymbolClient {
    fun buildCancellableSymbolProjection(
        snapshot: ProjectSnapshot,
        limit: Int,
        cancellation: SemanticCancellationToken,
    ): TypeScriptClientSymbolProjection
}

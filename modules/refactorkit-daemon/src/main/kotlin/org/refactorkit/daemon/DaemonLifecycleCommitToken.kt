package org.refactorkit.daemon

import org.refactorkit.core.SemanticCancellationToken

/** Arbitrates cancellation against a single lifecycle commit. */
internal interface DaemonLifecycleCommitToken : SemanticCancellationToken {
    fun tryCommitLifecycle(): Boolean
}

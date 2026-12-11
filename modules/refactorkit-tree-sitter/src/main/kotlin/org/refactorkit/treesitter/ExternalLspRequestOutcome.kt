package org.refactorkit.treesitter

/** A response or refusal belonging to one external LSP request. */
sealed interface ExternalLspRequestOutcome {
    data class Received(val response: String) : ExternalLspRequestOutcome
    data class Refused(val failure: ExternalSemanticFailure) : ExternalLspRequestOutcome
}

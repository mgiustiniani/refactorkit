package org.refactorkit.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class SemanticQueryCapabilityOperationSpec : StringSpec({
    "workspace and document symbols map to distinct adapter operations" {
        SemanticQueryKind.WORKSPACE_SYMBOLS.adapterOperation() shouldBe "workspaceSymbols"
        SemanticQueryKind.DOCUMENT_SYMBOLS.adapterOperation() shouldBe "documentSymbols"
    }
})

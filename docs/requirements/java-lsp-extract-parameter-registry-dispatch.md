# Java LSP Extract Parameter Registry Dispatch

Requirement: `REQ-JAVA-LSP-EXTRACT-PARAMETER-REGISTRY-DISPATCH-001`

Status: implemented and validated for one source-built, in-process case.

The explicit LSP `refactorkit.extractParameter` command must obtain its Java
plan through the `LanguageAdapterRegistry` composed into its `LspSession`,
while retaining the existing editor-overlay checks and client-managed edit
contract.

The qualified case selects a bound integer return expression in one open Java
document. The returned versioned workspace edit matches an independent
registered `extractParameter` plan. Saved bytes remain unchanged and no
managed transaction is created.

This evidence does not qualify other expression or call-site shapes, client
application, managed Apply or rollback, packaged or external transport, or
cross-platform behavior. The registry migration is operation-scoped; it does
not establish that every semantic LSP route uses the registry.

Architecture authority: [ARC42 requirement evidence](../arc42/appendix-requirements.adoc#java-lsp-extract-parameter-registry-dispatch-2026-12-23).
Executable behavior: [Story feature](../../features/java-lsp-extract-parameter-registry-dispatch.feature).
Qualification: [hash-bound receipt](../../.refactorkit/runs/strategic-realignment/integration/java-lsp-extract-parameter-registry-dispatch-gherkin-receipt.json).

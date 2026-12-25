# Java LSP Move Source Root Registry Dispatch

`refactorkit.moveSourceRoot` in a source-built, in-process `LspSession` must
obtain its Java plan through the session-composed `LanguageAdapterRegistry`.
The existing client-managed workspace-edit response and plan-retention behavior
remain in force. No managed Apply or rollback authority is introduced.

The acceptance Story covers one Maven reactor source root whose relocation
returns resource rename operations matching an independent registered
`moveSourceRoot` plan. It also checks that saved source and POM bytes remain
unchanged and no managed transaction is created.

This requirement does not qualify client application of the edit, other source
root layouts, external or packaged transport, cross-platform behavior, or
managed Apply/rollback. The integrated architecture and current qualification
state are owned by [ARC42](../arc42/appendix-requirements.adoc#java-lsp-move-source-root-registry-dispatch-2026-12-23).

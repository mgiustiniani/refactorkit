# Java LSP Extract Constant Registry Dispatch

The explicit `refactorkit.extractConstant` command in a source-built,
in-process `LspSession` must obtain its Java plan through the session-composed
`LanguageAdapterRegistry` after the existing editor-buffer selection,
snapshot, and SDK authority checks. Preserve the command payload, versioned
workspace-edit response, and client-managed ownership. Do not introduce
managed Apply or rollback authority.

The acceptance Story covers one open Java source file and one selected,
JDT-bound integer expression. Its returned edit must equal an independent
registered `extractConstant` plan, include the existing document version, and
leave saved bytes and managed transaction state unchanged.

Other expression shapes, client application of the edit, packaged or external
transport, cross-platform behavior, and managed Apply/rollback are not covered.
The integrated architecture and current qualification state are owned by
[ARC42](../arc42/appendix-requirements.adoc#java-lsp-extract-constant-registry-dispatch-2026-12-23).

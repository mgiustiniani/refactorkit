# Java LSP rename registry dispatch

## Requirement

The LSP must route cursor-based Java `renameClass` and `renameMember` requests
through the composed language adapter registry and its compiler-backed
capability. It must preserve the existing LSP workspace-edit response and
client-managed mutation ownership. The established lexical rename fallback
remains available only after the registry reports
`language.evidenceInsufficient`; it does not create a managed transaction.

## Qualification scope

The source-built Story covers the standard `textDocument/rename` request for
a nested Java class and an exact signed-method selector. It verifies JDT
evidence, the returned client-managed workspace edit, unchanged saved bytes,
and absence of a RefactorKit transaction directory. It does not qualify every
rename shape, custom `workspace/executeCommand` invocations, lexical fallback,
packaged or external LSP transports, client application of the workspace edit,
or cross-platform behavior.

See the central [ARC42 entry](../arc42/appendix-requirements.adoc#java-lsp-rename-registry-dispatch-2026-12-13)
and the hash-bound qualification receipt under
`.refactorkit/runs/strategic-realignment/integration/`.

# Java daemon and MCP single-file organize-imports registry dispatch

## Requirement

Daemon and MCP Java `organizeImports` requests for one source file must pass
through the registered stable structural-parse managed capability. The exact
file path and snapshot remain bound to the preview and managed Apply. Kotlin
and non-Java routes keep their existing behavior; this requirement does not
extend the registry operation to multi-file input or change public payloads.

## Qualified behavior

`REQ-JAVA-DAEMON-MCP-ORGANIZE-IMPORTS-REGISTRY-DISPATCH-001` runs one
source-built Maven fixture through daemon and MCP sessions. It verifies the
registered stable/managed/`STRUCTURAL_PARSE` capability, read-only plans,
canonical import ordering, managed Apply on both surfaces, post-Apply
diagnostics, and exact restoration of the original project paths and bytes by
rollback.

See the central [ARC42 requirement entry](../arc42/appendix-requirements.adoc#java-daemon-mcp-organize-imports-registry-dispatch-2026-12-13)
and the hash-bound Story receipt under
`.refactorkit/runs/strategic-realignment/integration/`.

This evidence is limited to source-built, in-process sessions and one Java
file. Packaged daemon, external transport, Maven lifecycle execution, LSP,
cross-platform behavior, and multi-file daemon/MCP organize-imports remain
unqualified.

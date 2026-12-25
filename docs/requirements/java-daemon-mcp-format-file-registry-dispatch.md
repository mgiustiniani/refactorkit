# Java daemon and MCP formatter registry dispatch

## Requirement

For Java `formatFile` previews, daemon and MCP must pass the request through the
registered stable managed capability while preserving each surface's existing
input contract, preview behavior, apply semantics, diagnostics, and rollback.

## Qualified behavior

`REQ-JAVA-DAEMON-MCP-FORMAT-FILE-REGISTRY-DISPATCH-001` exercises one
source-built Maven fixture through the daemon and MCP sessions. It verifies
read-only previews, equivalent default-profile formatting, managed Apply on
both surfaces, and exact original-byte restoration by rollback. The daemon
forwards its selected formatter-profile arguments. MCP retains its existing
default-profile request shape. The registry branch is limited to Java; the existing Kotlin saved-document
route and other language behavior remain unchanged.

See the central [ARC42 requirement entry](../arc42/appendix-requirements.adoc#java-daemon-mcp-format-file-registry-dispatch-2026-12-13)
and the hash-bound Story receipt under
`.refactorkit/runs/strategic-realignment/integration/`.

This evidence is limited to the source-built, in-process sessions. MCP
formatter-profile approval, packaged execution, external transport, LSP,
Maven lifecycle execution, and cross-platform behavior remain unqualified.

# Java daemon and MCP safe-delete registry dispatch

## Requirement

Java `safeDelete` previews on daemon and MCP must use the registered Java
adapter capability while preserving each surface's established Apply policy.
The daemon may apply only a snapshot-bound, complete Maven-reactor reference
closure. MCP remains preview-only for Java safe-delete until a separately
qualified managed policy is introduced; its refusal must not mutate the
workspace. The public JSON-RPC and MCP payloads remain unchanged.

## Qualified behavior

`REQ-JAVA-DAEMON-MCP-SAFE-DELETE-REGISTRY-DISPATCH-001` runs one source-built
Story against a two-module Maven reactor. The daemon preview reports complete,
snapshot-bound compiler-backed reference authority and completes managed
Apply/rollback with exact restoration of the project paths and bytes. MCP uses
the registered preview route, then rejects managed Apply with its documented
`java.safeDelete.referenceClosureIncomplete` policy; source and project bytes
remain unchanged. The transaction journal contains only the daemon's rolled
back transaction.

See the central [ARC42 requirement entry](../arc42/appendix-requirements.adoc#java-daemon-mcp-safe-delete-registry-dispatch-2026-12-13)
and the hash-bound Story receipt under
`.refactorkit/runs/strategic-realignment/integration/`.

This evidence is source-built and in-process. Packaged daemon, external
JSON-RPC/MCP transport, Maven lifecycle execution, LSP, cross-platform behavior,
and managed Java safe-delete through MCP remain unqualified or explicitly
preview-only as described above.

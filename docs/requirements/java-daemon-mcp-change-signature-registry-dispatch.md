# Java daemon and MCP Change Signature registry dispatch

Authority: [the executable feature](../../features/java-daemon-mcp-change-signature-registry-dispatch.feature)
owns `REQ-JAVA-DAEMON-MCP-CHANGE-SIGNATURE-REGISTRY-DISPATCH-001#all-five-java-change-signature-operations-use-the-registered-managed-capability`.
[ARC42](../arc42/appendix-requirements.adoc) owns the integrated architecture and
qualification state.

The daemon and MCP Java routes for the five registered Change Signature
operations must submit canonical operations, the selected symbol, normalized
arguments, and the current snapshot through the shared JVM
`LanguageAdapterRegistry` helper. This enforces the registered capability's
managed authority and compiler-evidence requirement. Kotlin-specific rename
and mixed Java/Kotlin add-parameter routes retain their existing owners.

The five-example Story verifies rename, parameter type change, parameter add,
parameter reorder, and parameter removal through both surfaces, including
managed Apply, diagnostics, rollback, and exact source/build-file restoration.
This is source-built/in-process qualification; it does not qualify a packaged
daemon, external transport, other Java mutation surfaces, or a Maven lifecycle,
and changes no JSON-RPC or MCP wire contract.

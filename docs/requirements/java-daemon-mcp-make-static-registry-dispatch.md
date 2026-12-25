# Java daemon and MCP Make Static registry dispatch

Authority: [the executable feature](../../features/java-daemon-mcp-make-static-registry-dispatch.feature)
owns `REQ-JAVA-DAEMON-MCP-MAKE-STATIC-REGISTRY-DISPATCH-001#daemon-and-mcp-use-registered-managed-authority-for-make-static`.
[ARC42](../arc42/appendix-requirements.adoc) owns the integrated architecture and
qualification state.

The daemon and MCP must route Java `makeStatic` previews through the shared JVM
`LanguageAdapterRegistry` helper. The registry must enforce the existing stable
managed capability and compiler-evidence requirement before either surface
retains a preview. This adds the already-advertised Java operation to MCP and
does not change JSON-RPC, MCP, or library request/response contracts.

The Story exercises daemon and MCP preview, managed Apply, diagnostics,
rollback, and exact Java/POM restoration in an isolated Maven fixture. It does
not invoke a Maven lifecycle or qualify packaged/external transport behavior.

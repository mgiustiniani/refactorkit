# Java daemon and MCP Extract Method registry dispatch

Authority: [the executable feature](../../features/java-daemon-mcp-extract-method-registry-dispatch.feature)
owns `REQ-JAVA-DAEMON-MCP-EXTRACT-METHOD-REGISTRY-DISPATCH-001#daemon-and-mcp-use-the-stable-registered-extract-method-capability`.
[ARC42](../arc42/appendix-requirements.adoc) owns the integrated architecture and
qualification state.

The daemon and MCP Java Extract Method routes must consult the registered stable
capability and its evidence requirement before retaining a plan for managed use.
The existing line-based compatibility preview remains available only when the
registry refuses for insufficient evidence. Kotlin Extract Method keeps its
separate capability and authority path. This slice changes no wire contract and
does not qualify other Java routes or packaged/cross-platform execution.

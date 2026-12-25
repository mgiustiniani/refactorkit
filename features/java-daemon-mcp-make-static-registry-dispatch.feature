# language: en
@partial
Ability: Daemon and MCP route Java make-static through stable registry authority
  As a caller of the JSON-RPC daemon or MCP server
  I need make-static to use its declared Java adapter capability
  So that both managed surfaces apply the same compiler-evidence gate

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This scenario covers the existing Java operation on
  both surfaces; it introduces no protocol change.

  @REQ-JAVA-DAEMON-MCP-MAKE-STATIC-REGISTRY-DISPATCH-001#daemon-and-mcp-use-registered-managed-authority-for-make-static
  @functional-requirement
  Scenario: Daemon and MCP use registered managed authority for make-static
    Given an isolated Maven workspace for registered make-static
    When daemon and MCP preview apply and roll back make-static through the registry
    Then operation "makeStatic" has stable compiler-backed managed authority
    And daemon and MCP transactions restore exact source and POM bytes

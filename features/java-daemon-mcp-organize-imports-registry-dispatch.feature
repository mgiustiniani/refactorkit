# language: en
@partial
Ability: Daemon and MCP route Java single-file organize-imports through the registry
  As a caller of the JSON-RPC daemon or MCP server
  I need a Java organize-imports plan to use its registered capability
  So that the managed preview and rollback paths share the declared authority

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This scenario covers one Java source file and does
  not change the existing request payload.

  @REQ-JAVA-DAEMON-MCP-ORGANIZE-IMPORTS-REGISTRY-DISPATCH-001#daemon-and-mcp-organize-imports-use-registered-managed-authority
  @functional-requirement
  Scenario: Daemon and MCP organize imports use registered managed authority
    Given an isolated Maven workspace for registered Java organize-imports
    When daemon and MCP apply and roll back registered operation "organizeImports"
    Then operation "organizeImports" has stable structural managed authority
    And daemon and MCP transactions restore exact source and POM bytes

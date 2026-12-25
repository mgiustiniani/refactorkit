# language: en
@partial
Ability: Daemon and MCP route Java Extract Method through stable registry authority
  As a caller of the JSON-RPC daemon or MCP server
  I need binding-backed Extract Method to use its declared stable adapter capability
  So that both public surfaces preserve the same preview and managed transaction guarantees

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This feature owns only registry dispatch for the existing
  Java Extract Method mutation; it does not introduce another planner or change wire contracts.

  @REQ-JAVA-DAEMON-MCP-EXTRACT-METHOD-REGISTRY-DISPATCH-001#daemon-and-mcp-use-the-stable-registered-extract-method-capability
  @functional-requirement
  Scenario: Daemon and MCP use the stable registered Extract Method capability
    Given a Java workspace snapshot for an extractMethod preview under the condition the selection spans multiple statements, reads method parameters and a preceding direct local, updates one local through a conditional branch and invokes a checked-exception method
    When the caller requests a binding-aware extractMethod preview for the fixture's checked-exception multi-statement selection as "readContents" through daemon and MCP
    Then the adapter returns a PREVIEW patch plan for the operation extractMethod
    And the preview passes the input parameters and returns the selected local from the multi-statement control-flow block with its checked exception
    And the staged before and after Java fixtures compile and preserve the method result
    And extractMethod is advertised as stable managed mutation for binding-backed plans
    And daemon and MCP apply and roll back the plan with exact source restoration while line-based fallback remains non-applicable
    And the managed planner refuses a selected write to a preceding local without edits

# language: en
@partial
Ability: Daemon and MCP route Java change-signature operations through stable registry authority
  As a caller of the JSON-RPC daemon or MCP server
  I need Java change-signature mutations to use their declared stable adapter capabilities
  So that managed plans pass through the same evidence checks as the CLI

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. The five outline examples qualify Java rename, type
  change, add, reorder, and remove routes through both managed surfaces. Kotlin
  and mixed Java/Kotlin routes retain separate owners. No wire contract changes here.

  @REQ-JAVA-DAEMON-MCP-CHANGE-SIGNATURE-REGISTRY-DISPATCH-001#all-five-java-change-signature-operations-use-the-registered-managed-capability
  @functional-requirement
  Scenario Outline: All five Java Change Signature operations use the registered managed capability
    Given an isolated Maven workspace for registered Java Change Signature
    When daemon and MCP apply and roll back registered operation "<operation>"
    Then operation "<operation>" has stable compiler-backed managed authority
    And daemon and MCP transactions restore exact source and POM bytes

    Examples:
      | operation                          |
      | changeSignature.renameParameter    |
      | changeSignature.changeParameterType|
      | changeSignature.addParameter       |
      | changeSignature.reorderParameters  |
      | changeSignature.removeParameter    |

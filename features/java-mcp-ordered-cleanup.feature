@functional-requirement
Feature: Managed Java ordered cleanup through MCP
  Requirement: REQ-JAVA-IDE-ENGINE-OPERATIONS-001
  ARC42 owns integrated status and release qualification: docs/arc42/appendix-requirements.adoc.
  A saved Java file can be organized and formatted in the same reviewed transaction.
  The selected formatter remains bound to that preview until Apply.

  @partial
  @REQ-JAVA-IDE-ENGINE-OPERATIONS-001#mcp-reviews-and-applies-one-ordered-java-cleanup
  Scenario Outline: MCP reviews and applies one ordered Java cleanup
    Given a saved Java file with disordered imports and formatting for MCP cleanup
    When an MCP client requests ordered cleanup with "<authority>"
    Then MCP reports "<outcome>" and preserves the exact saved workspace

    Examples:
      | authority               | outcome                               |
      | matching approval       | applied and rolled back               |
      | missing approval        | java.formatterProfile.approvalMissing  |
      | changed approval        | java.formatterProfile.identityStale    |
      | stale saved snapshot    | java.cleanupFile.snapshotStale         |
      | inline unbound profile  | invalid parameters                    |
      | changed workspace style | java.context.snapshotStale            |

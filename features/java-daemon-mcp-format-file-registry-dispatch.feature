@functional-requirement
Feature: Route Java format-file preview through registered authority on daemon and MCP

  @REQ-JAVA-DAEMON-MCP-FORMAT-FILE-REGISTRY-DISPATCH-001#daemon-and-mcp-format-file-use-registered-managed-authority
  @functional-requirement @implemented-and-validated
  Scenario: Daemon and MCP format-file use registered managed authority
    Given the Java registry declares stable structural format-file authority
    And an isolated Maven source is ready for daemon and MCP formatting
    When daemon and MCP preview and apply the registered format-file operation
    Then both surfaces return equivalent formatting plans and rollback restores exact source bytes

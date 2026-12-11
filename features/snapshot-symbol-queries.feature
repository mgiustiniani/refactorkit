Feature: Saved snapshot symbol queries preserve language authority
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: Daemon and MCP preserve snapshot symbol query authority
    Given a saved Java project and an unstarted TypeScript provider
    When daemon and MCP search and navigate symbols by ID in their saved snapshots
    Then each protocol preserves its Java results and refuses the unstarted provider

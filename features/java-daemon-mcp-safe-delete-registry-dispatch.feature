# language: en
@partial
Ability: Daemon and MCP route Java safe-delete through stable registry authority
  As a caller of the JSON-RPC daemon or MCP server
  I need Java safe-delete previews to use the declared adapter capability
  So that each surface preserves its documented managed-apply policy

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This scenario covers the existing Java operation on
  both surfaces; it introduces no protocol change.

  @REQ-JAVA-DAEMON-MCP-SAFE-DELETE-REGISTRY-DISPATCH-001#daemon-and-mcp-use-the-java-registry-while-preserving-safe-delete-policy
  @functional-requirement
  Scenario: Daemon and MCP use the Java registry while preserving safe-delete policy
    Given an isolated Maven workspace for registered Java safe-delete
    When the daemon applies safe-delete through the registry and MCP refuses managed Apply by policy
    Then operation "safeDelete" has stable compiler-backed managed authority
    And MCP refusal preserves the project and daemon rollback restores exact project bytes

  @REQ-JAVA-DAEMON-MCP-SAFE-DELETE-REGISTRY-DISPATCH-001#maven-pom-only-references-retain-an-ineligible-safe-delete-review
  @functional-requirement
  Scenario Outline: Maven POM-only references retain an ineligible safe-delete review
    Given an isolated Maven workspace for registered Java safe-delete
    And the safe-delete target is referenced by "<location>"
    When the daemon requests the existing managed safe-delete preview for review
    Then safe-delete returns "<outcome>" without changing saved inputs or creating a journal

    Examples:
      | location             | outcome                 |
      | captured Maven POM   | ineligible review       |
      | bound Java source    | reference refusal       |

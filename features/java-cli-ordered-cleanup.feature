@functional-requirement
Feature: Managed Java ordered cleanup from the CLI
  Requirement: REQ-JAVA-IDE-ENGINE-OPERATIONS-001
  ARC42 owns integrated status and release qualification: docs/arc42/appendix-requirements.adoc.
  A saved Java file can be organized and formatted in one review and transaction from the command line.
  Apply uses the same workspace and formatter authority shown at preview.

  @partial
  @REQ-JAVA-IDE-ENGINE-OPERATIONS-001#the-cli-reviews-and-applies-one-ordered-java-cleanup
  Scenario Outline: The CLI reviews and applies one ordered Java cleanup
    Given a saved Java file with disordered imports and formatting for CLI cleanup
    When the caller runs cleanup-file with "<authority>"
    Then the CLI reports "<outcome>" and preserves the exact saved workspace

    Examples:
      | authority               | outcome                               |
      | matching approval       | applied and rolled back               |
      | workspace style         | applied and rolled back               |
      | missing approval        | java.formatterProfile.approvalMissing  |
      | changed profile         | java.formatterProfile.identityStale    |
      | changed workspace style | java.cleanupFile.snapshotStale         |
      | outside profile path    | invalid input                         |

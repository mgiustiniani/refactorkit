@functional-requirement
Feature: Versioned Java ordered cleanup through LSP
  Requirement: REQ-JAVA-IDE-ENGINE-OPERATIONS-001
  ARC42 owns integrated status and release qualification: docs/arc42/appendix-requirements.adoc.
  The editor can review one registered cleanup of its saved Java document.
  The returned edit is bound to the reviewed document version and belongs to the client.

  @partial
  @REQ-JAVA-IDE-ENGINE-OPERATIONS-001#lsp-reviews-one-versioned-ordered-java-cleanup
  Scenario Outline: LSP reviews one versioned ordered Java cleanup
    Given a saved Java cleanup fixture for an LSP client with "<client>" document changes
    When the LSP client requests ordered cleanup with "<authority>"
    Then LSP reports "<outcome>" and the server preserves the saved workspace

    Examples:
      | client  | authority             | outcome                            |
      | current | selected profile      | versioned client edit              |
      | current | workspace style       | versioned client edit              |
      | current | unsaved target        | java.cleanupFile.documentDirty      |
      | current | old document version  | java.cleanupFile.documentVersionStale |
      | current | old saved snapshot    | java.cleanupFile.snapshotStale      |
      | legacy  | workspace style       | versioned changes unsupported      |

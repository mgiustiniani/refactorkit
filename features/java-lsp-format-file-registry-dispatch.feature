# language: en
@partial
Ability: LSP Java formatting uses the registered capability
  As a caller of the Language Server Protocol
  I need document formatting to use the registered Java formatter capability
  So that editor-owned edits keep the same deterministic formatting behavior

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story is limited to standard document formatting.

  @REQ-JAVA-LSP-FORMAT-FILE-REGISTRY-DISPATCH-001#lsp-document-formatting-uses-registered-format-file
  @functional-requirement
  Scenario: LSP document formatting uses registered format-file
    Given an isolated LSP Java workspace with a source file suitable for formatting
    When the LSP requests document formatting for that file
    Then the returned edits match the registered Java formatFile result
    And the LSP leaves workspace bytes and managed transaction state unchanged

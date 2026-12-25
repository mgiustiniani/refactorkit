# language: en
@partial
Ability: LSP Java explicit format-file uses the registered capability
  As a caller of the Language Server Protocol
  I need the explicit format command to use registered authority
  So that editor-owned changes match the Java adapter's deterministic plan

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story is limited to the explicit one-file command.

  @REQ-JAVA-LSP-FORMAT-FILE-COMMAND-REGISTRY-DISPATCH-001#lsp-format-file-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP format-file command uses registered capability
    Given an isolated LSP Java workspace with compact command-formatting input
    When the LSP executes the explicit format-file command for that source
    Then the returned command edit matches the registered Java formatFile result
    And the command-format source bytes remain unchanged with no managed transaction

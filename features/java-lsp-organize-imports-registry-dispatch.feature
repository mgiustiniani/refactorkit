# language: en
@partial
Ability: LSP Java organize-imports uses the registered capability
  As a caller of the Language Server Protocol
  I need the explicit single-file import command to use registered authority
  So that editor-owned changes match the Java adapter's deterministic plan

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story is limited to the explicit one-file command.

  @REQ-JAVA-LSP-ORGANIZE-IMPORTS-REGISTRY-DISPATCH-001#lsp-organize-imports-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP organize-imports command uses registered capability
    Given an isolated LSP Java workspace with unsorted used imports
    When the LSP executes single-file organizeImports for that source
    Then the returned edit matches the registered Java organizeImports result
    And the original bytes remain on disk and no managed transaction is recorded

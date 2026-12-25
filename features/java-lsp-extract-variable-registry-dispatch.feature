# language: en
@partial
Ability: LSP Java extract-variable uses registered capability authority
  As a caller of the Language Server Protocol
  I need extract-variable edits to use the registered Java capability
  So that editor proposals share the adapter's semantic authority

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story checks the bounded client-managed edit.

  @REQ-JAVA-LSP-EXTRACT-VARIABLE-REGISTRY-DISPATCH-001#lsp-extract-variable-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP extract-variable command uses registered capability
    Given an isolated LSP Java workspace with an open extract-variable source
    When the LSP executes registered extractVariable for the selected expression
    Then the returned edit matches the registered Java extractVariable plan
    And the source bytes remain unchanged with no managed transaction

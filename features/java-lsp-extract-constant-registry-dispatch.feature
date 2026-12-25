# language: en
@partial
Ability: LSP Java extract-constant uses registered capability authority
  As a caller of the Language Server Protocol
  I need extract-constant edits to use the registered Java capability
  So that editor proposals share the adapter's semantic authority

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story checks the bounded client-managed edit.

  @REQ-JAVA-LSP-EXTRACT-CONSTANT-REGISTRY-DISPATCH-001#lsp-extract-constant-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP extract-constant command uses registered capability
    Given an isolated LSP Java workspace with an open extract-constant source
    When the LSP executes registered extractConstant for the selected expression
    Then the returned edit matches the registered Java extractConstant plan
    And the constant proposal leaves saved source bytes unchanged without a transaction journal

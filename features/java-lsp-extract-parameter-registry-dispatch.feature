# language: en
@partial
Ability: LSP Java extract-parameter uses registered capability authority
  As a caller of the Language Server Protocol
  I need extract-parameter edits to use the registered Java capability
  So that editor proposals share the adapter's semantic authority

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story checks the bounded client-managed edit.

  @REQ-JAVA-LSP-EXTRACT-PARAMETER-REGISTRY-DISPATCH-001#lsp-extract-parameter-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP extract-parameter command uses registered capability
    Given an isolated LSP Java workspace with an open extract-parameter source
    When the LSP executes registered extractParameter for the selected expression
    Then the returned edit matches the registered Java extractParameter plan
    And the parameter proposal leaves saved source bytes unchanged without a transaction journal

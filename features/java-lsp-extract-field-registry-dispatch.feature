# language: en
@partial
Ability: LSP Java extract-field uses registered capability authority
  As a caller of the Language Server Protocol
  I need extract-field edits to use the registered Java capability
  So that editor proposals share the adapter's semantic authority

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story checks the bounded client-managed edit.

  @REQ-JAVA-LSP-EXTRACT-FIELD-REGISTRY-DISPATCH-001#lsp-extract-field-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP extract-field command uses registered capability
    Given an isolated LSP Java workspace with an open extract-field source
    When the LSP executes registered extractField for the selected expression
    Then the returned edit matches the registered Java extractField plan
    And the registry-owned field proposal leaves saved source bytes unchanged without a transaction journal

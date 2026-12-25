# language: en
@partial
Ability: LSP Java extract-method uses the registered capability
  As a caller of the Language Server Protocol
  I need the explicit extract-method command to use registered authority
  So that editor-owned changes match the compiler-backed Java adapter plan

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story is limited to the compiler-bound one-file shape.

  @REQ-JAVA-LSP-EXTRACT-METHOD-REGISTRY-DISPATCH-001#lsp-extract-method-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP extract-method command uses registered capability
    Given an isolated LSP Java workspace with a single live-out extraction selection
    When the LSP executes the explicit extract-method command for that selection
    Then the returned command edit matches the registered JDT-bound extractMethod result
    And the extract-method source bytes remain unchanged with no managed transaction

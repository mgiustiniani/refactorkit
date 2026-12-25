# language: en
@partial
Ability: LSP Java make-static code actions use the registered capability
  As a caller of the Language Server Protocol
  I need make-static proposals to use the registered Java authority
  So that the LSP preserves editor-owned edits and the engine's semantic refusal

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story is limited to the standard code-action route.

  @REQ-JAVA-LSP-MAKE-STATIC-REGISTRY-DISPATCH-001#lsp-make-static-code-actions-preserve-registered-authority
  @functional-requirement
  Scenario Outline: LSP make-static code actions preserve registered authority
    Given an isolated Java LSP workspace with method shape "<shape>"
    When the LSP requests the make-static action at the method declaration
    Then the LSP make-static action is "<outcome>" with registered Java authority
    And the source remains unchanged and no managed transaction is created

    Examples:
      | shape               | outcome   |
      | isolated            | available |
      | instance-dependent  | disabled  |

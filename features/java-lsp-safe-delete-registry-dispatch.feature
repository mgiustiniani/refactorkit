# language: en
@partial
Ability: LSP Java safe-delete uses registered capability authority
  As a caller of the Language Server Protocol
  I need safe-delete refusals to use the registered Java capability
  So that semantic references cannot be bypassed by a surface-local planner

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story qualifies the JDT-bound reference refusal.

  @REQ-JAVA-LSP-SAFE-DELETE-REGISTRY-DISPATCH-001#lsp-safe-delete-command-preserves-registered-semantic-refusal
  @functional-requirement
  Scenario: LSP safe-delete command preserves registered semantic refusal
    Given an isolated LSP Java workspace with a referenced safe-delete target
    When the LSP executes registered safe-delete command for that target
    Then the command refusal matches the registered Java safe-delete plan
    And the safe-delete source bytes remain unchanged with no managed transaction

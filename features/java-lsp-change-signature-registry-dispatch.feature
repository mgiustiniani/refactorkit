# language: en
@partial
Ability: LSP Java change-signature commands use the registered capabilities
  As a caller of the Language Server Protocol
  I need explicit parameter-change commands to use registered authority
  So that editor-owned changes match the Java adapter's deterministic plans

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. This Story is limited to four existing one-file commands.

  @REQ-JAVA-LSP-CHANGE-SIGNATURE-REGISTRY-DISPATCH-001#lsp-change-signature-command-uses-registered-capability
  @functional-requirement
  Scenario Outline: LSP change-signature command uses registered capability
    Given an isolated LSP Java workspace for signature case "<case>"
    When the LSP executes registered signature case "<case>"
    Then the returned command edit matches the registered Java signature plan
    And the signature source bytes remain unchanged with no managed transaction

    Examples:
      | case   |
      | rename |
      | add    |
      | reorder|
      | remove |

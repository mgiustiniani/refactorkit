# language: en
@partial
Ability: Java source-root moves use registered capability authority
  As a caller relocating a Java source root
  I need source-root moves to use the registered Java capability
  So that editor proposals and managed transactions preserve the same Java source identity

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state.

  @REQ-JAVA-LSP-MOVE-SOURCE-ROOT-REGISTRY-DISPATCH-001#lsp-move-source-root-command-uses-registered-capability
  @functional-requirement
  Scenario: LSP move-source-root command uses registered capability
    Given an isolated LSP Java workspace with a source root and one compilation unit
    When the LSP executes registered moveSourceRoot from the selected root to the destination
    Then the returned workspace edit matches the registered Java moveSourceRoot plan
    And the source-root bytes remain unchanged with no managed transaction

  @REQ-JAVA-MOVE-SOURCE-ROOT-REGISTRY-DISPATCH-001#managed-java-source-root-moves-use-registered-authority
  @functional-requirement
  Scenario: Managed Java source-root moves use registered authority
    Given a Maven reactor has two Java files under one root and an empty destination module
    When the CLI, daemon, MCP and a recipe preview and apply the Java source-root move
    Then each managed transaction rolls back the move and restores the original reactor bytes

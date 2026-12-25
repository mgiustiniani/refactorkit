# language: en
@partial
Ability: The Java LSP routes rename requests through registered compiler authority
  As a caller of the standard Language Server Protocol
  I need cursor-based Java renames to use the registered language capability
  So that the LSP keeps its client-managed edit contract while sharing engine dispatch

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. The bounded scenario covers nested-type and signed-method
  cursor renames through `textDocument/rename` without changing the LSP response shape.

  @REQ-JAVA-LSP-RENAME-REGISTRY-DISPATCH-001#cursor-renames-use-registered-java-authority-and-preserve-client-ownership
  @functional-requirement
  Scenario Outline: Cursor renames use registered Java authority and preserve client ownership
    Given a Java LSP workspace with registered rename targets
    When the LSP requests the registered "<operation>" rename at its declaration
    Then the LSP returns a JDT-backed client-managed edit for "<operation>"
    And the saved source remains unchanged and the LSP creates no managed transaction

    Examples:
      | operation   |
      | renameClass |
      | renameMember |

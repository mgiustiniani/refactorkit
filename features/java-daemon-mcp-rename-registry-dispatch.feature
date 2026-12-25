# language: en
@partial
Ability: Daemon and MCP route Java renames through the registered capability
  As a caller of the JSON-RPC daemon or MCP server
  I need Java class and member rename plans to use their declared authority
  So that semantic edits retain registry evidence checks and managed rollback

  [ARC42](../docs/arc42/appendix-requirements.adoc) owns the integrated architecture
  and qualification state. The scenario outline covers the nested-class and
  member rename routes without changing public request payloads.

  @REQ-JAVA-DAEMON-MCP-RENAME-REGISTRY-DISPATCH-001#daemon-and-mcp-java-renames-use-registered-managed-authority
  @functional-requirement
  Scenario Outline: Daemon and MCP Java renames use registered managed authority
    Given an isolated Maven workspace for registered Java rename
    When daemon and MCP apply and roll back registered operation "<operation>"
    Then operation "<operation>" has stable compiler-backed managed authority
    And daemon and MCP transactions restore exact source and POM bytes

    Examples:
      | operation    |
      | renameClass  |
      | renameMember |

  @REQ-JAVA-SYMBOL-REVIEW-001#registered-java-symbol-previews-keep-one-authority
  @functional-requirement
  Scenario Outline: Registered Java symbol previews keep one authority
    Given a saved Java symbol workspace for "<case>"
    When the shared Java preview is requested for that case
    Then the registered symbol preview preserves the expected evidence and write boundary

    Examples:
      | case                       |
      | registered lexical rename  |
      | lexical rename with lease  |
      | wrong rename snapshot      |
      | compiler-backed rename     |
      | Maven POM-only safe delete |
      | unresolved safe delete     |

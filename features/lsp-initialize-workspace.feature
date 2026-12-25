# language: en
@functional-requirement @REQ-LSP-INITIALIZE-WORKSPACE-001
Feature: Resolve the workspace during LSP initialization
  The LSP 3.17 initialize request can carry a null root URI.
  An explicit file root takes precedence over workspace folders.
  The ARC42 requirements appendix records integrated acceptance.

  @REQ-LSP-INITIALIZE-WORKSPACE-001#lsp-initialization-selects-a-file-workspace-or-starts-without-a-root
  Scenario Outline: LSP initialization selects a file workspace or starts without a root
    Given an LSP initialization fixture requests "<root>" root URI and "<folders>" workspace folders
    When the client initializes that LSP session and asks for the saved document symbols
    Then the LSP initialization exposes "<selected>" and preserves both saved sources

    Examples:
      | root    | folders | selected |
      | null    | absent  | neither  |
      | null    | present | folder   |
      | file    | present | explicit |
      | omitted | present | folder   |

  @REQ-LSP-INITIALIZE-WORKSPACE-001#a-second-initialize-cannot-change-the-session-workspace
  Scenario Outline: A second initialize cannot change the session workspace
    Given an LSP initialization fixture requests "<root>" root URI and "<folders>" workspace folders
    When the client sends a second initialize for "<second>" after the session is initialized
    Then the duplicate is refused and the LSP session preserves "<selected>" authority

    Examples:
      | root | folders | second   | selected |
      | file | absent  | folder   | explicit |
      | file | present | neither  | explicit |
      | null | present | explicit | folder   |
      | null | absent  | explicit | neither  |
      | file | absent  | explicit | explicit |

  @REQ-LSP-INITIALIZE-WORKSPACE-001#stdio-publishes-diagnostics-only-after-initialization
  Scenario Outline: Stdio publishes diagnostics only after initialization
    Given an LSP initialization fixture requests "<root>" root URI and "<folders>" workspace folders
    When the stdio client initializes and then sends initialized
    Then the initialization result precedes the diagnostics for "<selected>" and notifications omit request IDs

    Examples:
      | root | folders | selected |
      | file | present | explicit |
      | null | present | folder   |
      | null | absent  | neither  |

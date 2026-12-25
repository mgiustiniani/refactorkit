@functional-requirement @REQ-JAVA-EDITOR-OVERLAY-001
Feature: SDK-bound immutable Java editor queries
  Authority: this Story; architecture: docs/arc42/appendix-requirements.adoc.
  @REQ-JAVA-EDITOR-OVERLAY-001#java-editor-queries-analyze-closed-sdk-overlays-or-refuse-stale-document-versions
  Scenario Outline: Java editor queries analyze closed SDK overlays or refuse stale document versions
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java "<query>" reads the immutable overlay after "<event>"
    Then the Java overlay query reports "<outcome>" with exact document authority
    And Java overlay analysis leaves saved sources and transaction state unchanged
    Examples:
      | query           | event               | outcome                   |
      | hover           | current             | ready                     |
      | definition      | current             | ready                     |
      | references      | current             | ready                     |
      | documentSymbols | current             | ready                     |
      | hover           | older version       | java.overlay.versionStale |
      | hover           | same version changed| java.overlay.versionStale |

  @REQ-JAVA-EDITOR-OVERLAY-001#ordinary-java-overlay-queries-enforce-optional-authority-guards
  Scenario Outline: Ordinary Java overlay queries enforce optional authority guards
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When ordinary Java "<queries>" queries use optional editor authority guards
    Then matching authority preserves legacy behavior and stale guards refuse without advancing history
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | queries                            |
      | references                         |
      | definition,hover                   |
      | documentSymbols,workspaceSymbols   |
      | diagnostics,mutationSelection      |
      | typeDefinition,typeHierarchy       |
      | callHierarchy,implementations,signatureHelp |

  @REQ-JAVA-EDITOR-OVERLAY-001#signature-help-selects-the-compiler-proven-java-call
  Scenario Outline: Signature help selects the compiler proven Java call
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java signature help reads the "<call>" in the immutable overlay
    Then Java signature help reports "<outcome>" for argument "<active>"
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | call        | outcome                                | active |
      | first       | int score(int count, String text)       | 0      |
      | second      | int score(int count, String text)       | 1      |
      | overload    | int score(String text, int count)       | 1      |
      | incomplete  | java.signatureHelp.bindingUnavailable  | none   |
      | ambiguous   | java.signatureHelp.bindingUnavailable  | none   |
      | stale       | java.overlay.versionStale              | none   |

  @partial @REQ-JAVA-EDITOR-OVERLAY-001#signature-help-refuses-an-open-call-with-distinct-overload-completions
  Scenario Outline: Signature help refuses an open call with distinct overload completions
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java signature help reads the "<call>" in the immutable overlay
    Then Java signature help reports "<outcome>" for argument "<active>"
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | call             | outcome                                | active |
      | ambiguous open   | java.signatureHelp.bindingUnavailable | none   |
      | string complete  | int score(int count, String text)       | 1      |
      | integer complete | int score(int count, Integer value)      | 1      |

  @partial @REQ-JAVA-EDITOR-OVERLAY-001#signature-help-proves-a-unique-open-static-java-call
  Scenario Outline: Signature help proves a unique open static Java call
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java signature help reads the "<call>" in the immutable overlay
    Then Java signature help reports "<outcome>" for argument "<active>"
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | call                  | outcome                                | active |
      | unique open           | int score(int count, String text)       | 1      |
      | unique open legacy    | java.signatureHelp.bindingUnavailable | none   |
      | invalid open          | java.signatureHelp.bindingUnavailable | none   |
      | overloaded open       | java.signatureHelp.bindingUnavailable | none   |
      | unique unclosed       | java.signatureHelp.bindingUnavailable | none   |
      | unique complete       | int score(int count, String text)       | 1      |

  @partial @REQ-JAVA-EDITOR-OVERLAY-001#open-signature-refuses-incomplete-peer-evidence
  Scenario: Open signature refuses incomplete peer evidence
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java signature help reads the "broken peer" in the immutable overlay
    Then Java signature help reports "java.signatureHelp.bindingUnavailable" for argument "none"
    And Java overlay analysis leaves saved sources and transaction state unchanged

  @partial @REQ-JAVA-EDITOR-OVERLAY-001#open-signature-refuses-an-unattested-generated-source
  Scenario: Open signature refuses an unattested generated source
    Given saved Java sources with a generated source and an explicit SDK context
    When Java signature help reads the "unique open" in the immutable overlay
    Then Java signature help reports "java.signatureHelp.bindingUnavailable" for argument "none"
    And Java overlay analysis leaves saved sources and transaction state unchanged

  @partial @REQ-JAVA-EDITOR-OVERLAY-001#signature-help-preserves-refusal-on-a-malformed-legacy-caller
  Scenario: Signature help preserves refusal on a malformed legacy caller
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java signature help reads the "legacy broken caller" in the immutable overlay
    Then Java signature help reports "java.signatureHelp.bindingUnavailable" for argument "none"
    And Java overlay analysis leaves saved sources and transaction state unchanged

  @partial @REQ-JAVA-EDITOR-OVERLAY-001#open-signature-opt-in-preserves-complete-test-calls
  Scenario: Open signature opt in preserves complete TEST calls
    Given a saved Java TEST source and an explicit SDK context
    When Java TEST signature help queries complete and open calls with and without opt in
    Then complete TEST signatures agree and open TEST calls remain refused
    And Java overlay analysis leaves saved sources and transaction state unchanged

  @REQ-JAVA-EDITOR-OVERLAY-001#signature-help-revalidates-saved-authority-across-editor-reads
  Scenario Outline: Signature help revalidates saved authority across editor reads
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java signature help repeats a proven call after "<change>"
    Then the repeated Java signature query reports "<outcome>" with revalidated authority
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | change                  | outcome                         |
      | no change               | same signature                  |
      | a newer draft           | different overload              |
      | a changed saved source  | java.context.snapshotStale      |

  @partial @slice-java-member-completion-r001 @REQ-JAVA-EDITOR-OVERLAY-001#compiler-bound-java-static-member-completion-uses-dirty-peer-and-utf-16-range
  Scenario: Compiler-bound Java static member completion uses dirty peer and UTF-16 range
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java "completion" reads the immutable overlay after "member prefix"
    Then Java completion returns the uniquely bound dirty static member with an exact UTF-16 replacement range
    And Java overlay analysis leaves saved sources and transaction state unchanged

  @REQ-JAVA-EDITOR-OVERLAY-001#java-navigation-rechecks-the-saved-capture-after-the-query
  Scenario Outline: Java navigation rechecks the saved capture after the query
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When Java overlay "<kind>" repeats after a saved source changes during navigation
    Then Java overlay navigation refuses the changed capture without publishing results or writing files

    Examples:
      | kind            |
      | typeDefinition  |
      | typeHierarchy   |
      | callHierarchy   |
      | implementations |

  @REQ-JAVA-EDITOR-OVERLAY-001#java-definition-can-cancel-during-sdk-evidence-reading
  Scenario Outline: Java definition can cancel during SDK evidence reading
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When I cancel a Java draft definition during SDK evidence reading for "<phase>"
    Then the definition refuses cancellation without a target and the same overlay can be retried
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | phase               |
      | context acquisition |
      | overlay analysis    |

  @REQ-JAVA-EDITOR-OVERLAY-001#ordinary-java-definition-reuses-only-exact-compiler-captures
  Scenario Outline: Ordinary Java definition reuses only exact compiler captures
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When I repeat an ordinary Java definition after "<change>"
    Then the repeated definition and the compiler work reflect "<change>"
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | change                  |
      | the same closed overlay |
      | a newer draft           |
      | a changed saved source  |

  @REQ-JAVA-EDITOR-OVERLAY-001#first-java-definition-consumes-the-synchronized-saved-context
  Scenario Outline: First Java definition consumes the synchronized saved context
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When I request the first ordinary Java definition "<condition>"
    Then the first definition applies the saved authority for "<condition>"
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | condition                        |
      | after project context acquisition |
      | after reopening the workspace     |
      | after changing a saved source     |

  @REQ-JAVA-EDITOR-OVERLAY-001#java-definition-cancels-during-compiler-sdk-verification
  Scenario Outline: Java definition cancels during compiler SDK verification
    Given saved Java sources and an explicit SDK context with two unsaved editor documents
    When I cancel a Java draft definition during the compiler SDK check "<phase>"
    Then the definition refuses cancellation without a target and the same overlay can be retried
    And Java overlay analysis leaves saved sources and transaction state unchanged

    Examples:
      | phase           |
      | before analysis |
      | after analysis  |

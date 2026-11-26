@functional-requirement @partial
Feature: Compiler-backed Kotlin assistance on an immutable unsaved document

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-mixed-context-qualifies-kotlin-draft-assistance
  Scenario Outline: Saved mixed context qualifies Kotlin draft assistance
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon completes and explains the unsaved Kotlin call
    Then draft assistance returns the exact ranges and refuses stale authority without writing the workspace

    Examples:
      | build  |
      | Gradle |
      | Maven  |

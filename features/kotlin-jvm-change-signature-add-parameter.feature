@functional-requirement @partial
Feature: Append an Int parameter to a saved private Kotlin function
  The daemon reads the existing declaration order from a compiler-bound
  cursor and appends an explicit Int argument to each proven direct call.
  Existing arguments preserve their bytes and unproven references refuse.

  @REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-add-int-parameter-preserves-existing-arguments
  Scenario Outline: Saved Kotlin add Int parameter preserves existing arguments
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon adds a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case      |
      | Maven        | minimum   |
      | Gradle multi | maximum   |
      | Maven        | collision |
      | Gradle multi | reference |
      | Maven        | drift     |
      | Gradle multi | drift     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-test-add-int-parameter-preserves-test-bindings
  Scenario Outline: Saved Kotlin TEST add Int parameter preserves TEST bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon adds a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                |
      | Maven        | test-add-cold       |
      | Gradle multi | test-add-cold       |
      | Maven        | test-add-warm       |
      | Gradle multi | test-add-warm       |
      | Maven        | test-add-collision  |
      | Gradle multi | test-add-reference  |

@functional-requirement @partial
Feature: Reorder two saved private Kotlin Int parameters with exact call bindings
  The daemon reports the declaration order from a compiler-proven Kotlin cursor.
  Managed reorder preserves named argument bytes and the binding of pure
  positional arguments. Unproven argument evaluation refuses before writing.

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-reorder-int-parameters-preserves-argument-bindings
  Scenario Outline: Saved Kotlin reorder Int parameters preserves argument bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope    |
      | Maven        | pure     |
      | Gradle multi | pure     |
      | Maven        | effects  |
      | Gradle multi | effects  |
      | Maven        | drift    |
      | Gradle multi | drift    |

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-test-reorder-int-parameters-preserves-test-bindings
  Scenario Outline: Saved Kotlin TEST reorder Int parameters preserves TEST bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope               |
      | Maven        | test-reorder-cold    |
      | Gradle multi | test-reorder-cold    |
      | Maven        | test-reorder-warm    |
      | Gradle multi | test-reorder-warm    |
      | Maven        | test-reorder-effects |
      | Gradle multi | test-reorder-effects |

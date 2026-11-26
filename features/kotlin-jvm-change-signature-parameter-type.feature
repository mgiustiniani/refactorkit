@functional-requirement @partial
Feature: Widen a saved private Kotlin parameter from Int to Long
  The daemon proves the changed JVM descriptor and preserves the numeric
  behavior of existing direct callers. An Int-returning body checks the
  range of new Long inputs. A Long body keeps its existing Long arithmetic.

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-int-to-long-preserves-existing-results
  Scenario Outline: Saved Kotlin widen Int to Long preserves existing results
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case      |
      | Maven        | int-body  |
      | Gradle multi | long-body |
      | Maven        | reference |
      | Gradle multi | effects   |
      | Maven        | body      |
      | Gradle multi | drift     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-int-to-long-preserves-test-bindings
  Scenario Outline: Saved Kotlin TEST widen Int to Long preserves TEST bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                       |
      | Maven        | test-widen-int-body-cold   |
      | Gradle multi | test-widen-long-body-cold  |
      | Maven        | test-widen-int-body-warm   |
      | Gradle multi | test-widen-long-body-warm  |
      | Maven        | test-widen-body            |
      | Gradle multi | test-widen-effects         |

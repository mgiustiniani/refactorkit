@functional-requirement @partial
Feature: Extract a private Kotlin function from a complete saved Int expression body
  K2 must prove an exact saved private function body, the new helper and the
  retained JVM bindings before managing Apply and rollback.

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-extract-method-verifies-a-private-integer-expression
  Scenario Outline: Saved Kotlin Extract Method verifies a private integer expression
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon extracts the saved private Kotlin integer body with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope     |
      | Maven        | eligible  |
      | Gradle multi | eligible  |
      | Maven        | selection |
      | Gradle multi | selection |
      | Maven        | drift     |
      | Gradle multi | drift     |
      | Maven        | inputs    |
      | Gradle multi | inputs    |
      | Maven        | unsafe-inputs |
      | Gradle multi | unsafe-inputs |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-extract-method-uses-the-owning-test-classpath
  Scenario Outline: Saved Kotlin TEST Extract Method uses the owning TEST classpath
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon extracts the saved private Kotlin integer body with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope                   |
      | Maven        | test-extract-method-cold |
      | Gradle multi | test-extract-method-cold |
      | Maven        | test-extract-method-warm |
      | Gradle multi | test-extract-method-warm |
      | Maven        | test-extract-method-refused |
      | Gradle multi | test-extract-method-refused |
      | Maven        | test-extract-method-inputs-cold |
      | Gradle multi | test-extract-method-inputs-cold |
      | Maven        | test-extract-method-inputs-warm |
      | Gradle multi | test-extract-method-inputs-warm |

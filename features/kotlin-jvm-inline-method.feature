@functional-requirement @partial
Feature: Inline a private Kotlin integer expression at all saved direct calls
  K2 must prove the selected private helper, all its same-file calls and the
  retained JVM bindings before managing Apply and rollback.

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-inline-method-verifies-a-private-integer-expression
  Scenario Outline: Saved Kotlin Inline Method verifies a private integer expression
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon inlines the saved private Kotlin integer helper with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope     |
      | Maven        | eligible  |
      | Gradle multi | eligible  |
      | Maven        | multiple       |
      | Gradle multi | multiple       |
      | Maven        | unused         |
      | Gradle multi | callable  |
      | Maven        | drift     |
      | Gradle multi | drift          |
      | Maven        | inputs         |
      | Gradle multi | inputs         |
      | Maven        | inputs-comment |
      | Gradle multi | inputs-comment |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-inline-method-uses-the-owning-test-classpath
  Scenario Outline: Saved Kotlin TEST Inline Method uses the owning TEST classpath
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon inlines the saved private Kotlin integer helper with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope                   |
      | Maven        | test-inline-method-cold |
      | Gradle multi | test-inline-method-cold |
      | Maven        | test-inline-method-warm |
      | Gradle multi | test-inline-method-warm |
      | Maven        | test-inline-method-refused |
      | Gradle multi | test-inline-method-refused     |
      | Maven        | test-inline-method-inputs-cold |
      | Gradle multi | test-inline-method-inputs-cold |
      | Maven        | test-inline-method-inputs-warm |
      | Gradle multi | test-inline-method-inputs-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-inline-method-preserves-other-callable-bindings
  Scenario Outline: Saved Kotlin Inline Method preserves other callable bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon inlines the saved private Kotlin integer helper with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope                             |
      | Maven        | same-file                         |
      | Gradle multi | other-file                        |
      | Maven        | test-inline-method-other-file     |
      | Gradle multi | test-inline-method-other-file     |
      | Maven        | unproven                          |
      | Gradle multi | unproven                          |

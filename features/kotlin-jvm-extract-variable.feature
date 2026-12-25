@functional-requirement @partial
Feature: Extract a Kotlin variable from a saved expression
  A compiler-proven Int expression can be extracted into a preceding local val
  when moving its evaluation preserves its surrounding bindings.

  @REQ-KOTLIN-EXTRACT-VARIABLE-001#saved-kotlin-extract-variable-verifies-a-local-initializer
  Scenario Outline: Saved Kotlin Extract Variable preserves evaluation and bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon extracts the saved Kotlin initializer expression with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope     |
      | Maven        | eligible  |
      | Gradle multi | eligible  |
      | Maven        | partial   |
      | Gradle multi | partial   |
      | Maven        | unproven  |
      | Gradle multi | unproven  |
      | Maven        | return expression |
      | Gradle multi | return expression |
      | Maven        | call argument |
      | Gradle multi | call argument |
      | Maven        | lambda argument |
      | Gradle multi | lambda argument |

  @REQ-KOTLIN-EXTRACT-VARIABLE-001#saved-kotlin-return-extraction-preserves-later-declarations
  Scenario Outline: Saved Kotlin return extraction preserves later declarations
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon extracts the saved Kotlin initializer expression with "return with trailing declarations" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-EXTRACT-VARIABLE-001#saved-kotlin-test-extract-variable-uses-the-owning-test-classpath
  Scenario Outline: Saved Kotlin TEST Extract Variable uses the owning TEST classpath
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon extracts the saved Kotlin initializer expression with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope |
      | Maven        | test-extract-cold    |
      | Gradle multi | test-extract-cold    |
      | Maven        | test-extract-warm    |
      | Gradle multi | test-extract-warm    |
      | Maven        | test-extract-refused |
      | Gradle multi | test-extract-refused |

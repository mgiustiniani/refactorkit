@functional-requirement @partial
Feature: Inline a saved Kotlin local variable
  A compiler-proven literal Int addition may replace one read in the next
  local initializer when primitive eager evaluation is preserved.

  @REQ-KOTLIN-INLINE-VARIABLE-001#saved-kotlin-inline-variable-verifies-one-local-read
  Scenario Outline: Saved Kotlin Inline Variable verifies one local read
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon inlines the saved Kotlin local initializer with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope          |
      | Maven        | declaration    |
      | Gradle multi | read           |
      | Maven        | multiple reads |
      | Gradle multi | multiple reads |
      | Maven        | effects        |
      | Gradle multi | effects        |

  @REQ-KOTLIN-INLINE-VARIABLE-001#saved-kotlin-test-inline-variable-uses-the-owning-test-classpath
  Scenario Outline: Saved Kotlin TEST Inline Variable uses the owning TEST classpath
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon inlines the saved Kotlin local initializer with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope |
      | Maven        | test-inline-cold    |
      | Gradle multi | test-inline-cold    |
      | Maven        | test-inline-warm    |
      | Gradle multi | test-inline-warm    |
      | Maven        | test-inline-refused |
      | Gradle multi | test-inline-refused |

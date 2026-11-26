@functional-requirement @partial
Feature: Extract a Kotlin variable from a saved local initializer
  A compiler-proven Int expression can be extracted into a preceding local val
  when moving its evaluation preserves the enclosing initializer.

  @REQ-KOTLIN-EXTRACT-VARIABLE-001#saved-kotlin-extract-variable-verifies-a-local-initializer
  Scenario Outline: Saved Kotlin Extract Variable verifies a local initializer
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

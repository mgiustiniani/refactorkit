@functional-requirement @partial
Feature: Remove an unused Int parameter from a saved private Kotlin function
  The daemon removes the selected unused parameter and its corresponding
  argument at each proven direct call. Retained arguments preserve their
  bindings and bytes, and discarded evaluation must be proven side-effect free.

  @REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-remove-int-parameter-preserves-retained-arguments
  Scenario Outline: Saved Kotlin remove Int parameter preserves retained arguments
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon removes a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case      |
      | Maven        | first     |
      | Gradle multi | second    |
      | Maven        | body-use  |
      | Gradle multi | effects   |
      | Maven        | reference |
      | Gradle multi | drift     |

@functional-requirement @partial
Feature: Safely delete a saved, unused file-private Kotlin top-level function
  The first scope is a plain, unannotated private function in a non-generated
  Kotlin main source. K2 must account for every occurrence of its exact name;
  a mixed compiler replay must preserve all surviving bindings. The managed
  plan edits only the saved declaration and can be rolled back byte for byte.

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-a-private-function-and-its-consumers
  Scenario Outline: Saved Kotlin Safe Delete verifies a private function and its consumers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon safely deletes the saved Kotlin private function with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer           |
      | Maven        | no use             |
      | Gradle multi | no use             |
      | Maven        | direct Kotlin call |
      | Gradle multi | direct Kotlin call |
      | Maven        | callable reference |
      | Gradle multi | callable reference |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-test-safe-delete-verifies-a-file-private-function
  Scenario Outline: Saved Kotlin TEST Safe Delete verifies a file private function
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon safely deletes the saved Kotlin private function with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer               |
      | Maven        | test-delete-cold       |
      | Gradle multi | test-delete-cold       |
      | Maven        | test-delete-warm       |
      | Gradle multi | test-delete-warm       |
      | Maven        | test-delete-referenced |
      | Gradle multi | test-delete-referenced |

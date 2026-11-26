@functional-requirement @partial
Feature: Managed rename for a saved Kotlin private top-level function

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-authorizes-only-a-closed-private-function-rename
  Scenario Outline: Saved Kotlin cursor authorizes only a closed private function rename
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<consumer>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  | consumer       |
      | Gradle | closed        |
      | Maven  | closed        |
      | Gradle | opaque Java   |
      | Maven  | opaque Java   |
      | Gradle | callable ref  |
      | Maven  | callable ref  |

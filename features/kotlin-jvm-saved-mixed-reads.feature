@functional-requirement @partial
Feature: Saved Kotlin reads use Java compiler evidence from the bound project

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-mixed-jvm-reads-bind-kotlin-to-java-compiler-evidence
  Scenario Outline: Saved mixed JVM reads bind Kotlin to Java compiler evidence
    Given a saved mixed JVM project with "<layout>"
    When the daemon reads Kotlin definition and diagnostics with the active lease and Java context
    Then mixed Kotlin reads report "<outcome>" and preserve the workspace sources and binaries

    Examples:
      | layout                  | outcome                      |
      | Gradle mixed module     | exact Java method            |
      | Gradle mixed multimodule| exact Java method            |
      | Maven mixed reactor     | exact Java method            |
      | Maven saved Kotlin error| compiler Kotlin type error   |

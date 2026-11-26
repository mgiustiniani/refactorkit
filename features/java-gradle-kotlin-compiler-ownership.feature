@functional-requirement @partial
Feature: Evaluated Kotlin compiler ownership in Gradle

  @REQ-JAVA-GRADLE-KOTLIN-OWNERSHIP-001#evaluated-gradle-identifies-the-kotlin-compiler-source-and-destination
  Scenario Outline: Evaluated Gradle identifies the Kotlin compiler source and destination
    Given an evaluated Gradle compiler fixture is "<project>"
    When the explicit Gradle model synchronizes the compiler fixture
    Then the Gradle source set reports "<outcome>" and keeps its Java source ownership

    Examples:
      | project      | outcome                      |
      | Java Kotlin  | owned Kotlin compiler inputs |
      | Java only    | Java compiler inputs only    |

  @REQ-JAVA-GRADLE-KOTLIN-OWNERSHIP-001#evaluated-gradle-context-attests-kotlin-debug-source-roots
  Scenario Outline: Evaluated Gradle context attests Kotlin debug source roots
    Given an evaluated Gradle compiler fixture is "<project>"
    When the daemon explicitly synchronizes the Gradle compiler fixture
    Then the opted-in Gradle context exposes "<outcome>" without changing Java source-set ownership

    Examples:
      | project                   | outcome                  |
      | custom Kotlin debug roots | MAIN and TEST ownership  |
      | Java only                 | no Kotlin ownership      |

  @REQ-JAVA-KOTLIN-DEFINITION-002#saved-java-definition-follows-the-exact-compiled-kotlin-declaration
  Scenario Outline: Saved Java definition follows the exact compiled Kotlin declaration
    Given the daemon advertises optional Kotlin definition tooling before opening a project
    And the saved Gradle JVM definition fixture is "<condition>"
    When the daemon resolves the selected Java token with its bound context
    Then the definition returns "<outcome>" and preserves the saved workspace and binaries

    Examples:
      | condition        | outcome                    |
      | Kotlin call      | exact Kotlin method        |
      | Kotlin type      | exact Kotlin object        |
      | stale bytecode   | compiled Kotlin drift      |
      | ambiguous binary | Kotlin binary ambiguity    |
      | missing compiler | Kotlin authority required  |
      | Java control     | exact Java method          |

  @REQ-JAVA-GRADLE-KOTLIN-OWNERSHIP-001#saved-kotlin-diagnostics-use-the-evaluated-gradle-kotlin-roots
  Scenario: Saved Kotlin diagnostics use the evaluated Gradle Kotlin roots
    Given the saved Gradle JVM definition fixture is "independent Kotlin body"
    When the daemon requests saved Kotlin diagnostics for the synchronized Gradle project
    Then the Kotlin compiler attests the saved Gradle sources and preserves workspace and binaries

  @REQ-JAVA-KOTLIN-DEFINITION-002#saved-java-definition-follows-the-owned-kotlin-gradle-project-artifact
  Scenario Outline: Saved Java definition follows the owned Kotlin Gradle project artifact
    Given the saved Gradle JVM definition fixture is "<condition>"
    When the daemon resolves the selected Java token with its bound context
    Then the definition returns "<outcome>" and preserves the saved workspace and binaries

    Examples:
      | condition                    | outcome                 |
      | multimodule Kotlin call      | exact Kotlin method     |
      | multimodule stale bytecode   | compiled Kotlin drift   |
      | multimodule ambiguous binary | Kotlin binary ambiguity |

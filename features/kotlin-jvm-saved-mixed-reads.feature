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

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#bound-kotlin-reads-select-compiler-evidence-without-java-sources
  Scenario Outline: Bound Kotlin reads select compiler evidence without Java sources
    Given a saved mixed JVM project with "<layout>"
    When the daemon reads Kotlin definition and diagnostics with the active lease and Java context
    Then mixed Kotlin reads report "<outcome>" and preserve the workspace sources and binaries

    Examples:
      | layout                      | outcome                          |
      | Gradle Kotlin only          | exact Kotlin method              |
      | Maven Kotlin only reactor   | exact Kotlin method              |
      | Gradle opaque Java classpath | mixed Java authority unavailable |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-reads-support-an-uncompiled-java-consumer
  Scenario Outline: Saved Kotlin reads support an uncompiled Java consumer
    Given a saved mixed JVM project with "<layout>"
    When the daemon reads Kotlin definition and diagnostics with the active lease and Java context
    Then mixed Kotlin reads report "<outcome>" and preserve the workspace sources and binaries

    Examples:
      | layout                        | outcome                              |
      | Gradle uncompiled Java caller | exact Kotlin method with Java caller |
      | Maven uncompiled Java caller  | exact Kotlin method with Java caller |
      | Gradle uncompiled JVM cycle   | mixed JVM compilation refused        |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#uncompiled-java-consumer-retains-proven-kotlin-errors
  Scenario Outline: Uncompiled Java consumer retains proven Kotlin errors
    Given a saved mixed JVM project with "<layout>"
    When the daemon reads Kotlin definition and diagnostics with the active lease and Java context
    Then mixed Kotlin reads report "<outcome>" and preserve the workspace sources and binaries

    Examples:
      | layout                               | outcome                       |
      | Gradle uncompiled Java caller error  | independent Kotlin type error  |
      | Maven uncompiled Java caller error   | independent Kotlin type error  |
      | Gradle uncompiled JVM cycle error    | mixed JVM compilation refused  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#uncompiled-java-consumer-retains-an-unresolved-kotlin-call
  Scenario Outline: Uncompiled Java consumer retains an unresolved Kotlin call
    Given a saved mixed JVM project with "<layout>"
    When the daemon reads Kotlin definition and diagnostics with the active lease and Java context
    Then mixed Kotlin reads report "<outcome>" and preserve the workspace sources and binaries

    Examples:
      | layout                             | outcome                                 |
      | Gradle uncompiled Java caller typo | independent Kotlin unresolved reference |
      | Maven uncompiled Java caller typo  | independent Kotlin unresolved reference |
      | Gradle uncompiled JVM cycle typo   | mixed JVM compilation refused            |

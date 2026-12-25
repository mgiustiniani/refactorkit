@functional-requirement @partial
Feature: Saved Kotlin reads use Java compiler evidence from the bound project

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-diagnostics-use-registered-compiler-authority
  Scenario Outline: Saved Kotlin diagnostics use registered compiler authority
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests saved Kotlin diagnostics with and without the bound Java build context
    Then saved Kotlin diagnostics retain compiler evidence and preserve the workspace
    And saved Kotlin diagnostics require the registered read capability

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-mixed-kotlin-outline-uses-registered-document-authority
  Scenario Outline: Saved mixed Kotlin outline uses registered document authority
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests the saved Kotlin outline with the bound Java build context
    Then the mixed outline retains its compiler evidence and exact document authority
    And the bound outline requires the registered document capability

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#evaluated-kotlin-symbols-and-launchers-use-distinct-registered-reads
  Scenario Outline: Evaluated Kotlin symbols and launchers use distinct registered reads
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests evaluated Kotlin symbols and a saved production launcher
    Then Kotlin search and launcher results retain their source-set evidence and refuse stale authority
    And each evaluated Kotlin read requires its own registered capability

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-outline-uses-the-registered-document-read
  Scenario: Saved Kotlin outline uses the registered document read
    Given a saved Kotlin Maven file with two overloads and a verified compiler
    When the daemon requests the outline of that saved Kotlin file
    Then the outline retains the compiler ranges and refuses cancelled or stale reads
    And the outline requires its own document capability before invoking the compiler

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-declarations-use-the-registered-compiler-read
  Scenario: Saved Kotlin declarations use the registered compiler read
    Given a saved Kotlin Maven file with two overloads and a verified compiler
    When the daemon and MCP search and resolve its saved Kotlin declarations
    Then both surfaces return compiler declarations at the same UTF-16 locations and refuse stale leases
    And an absent Kotlin declaration capability cannot run the compiler or modify saved sources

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

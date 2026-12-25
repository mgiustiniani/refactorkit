@functional-requirement @partial
Feature: Find compiler-backed references to a saved Kotlin declaration

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-cursor-navigation-uses-registered-compiler-authority
  Scenario Outline: Kotlin cursor navigation uses registered compiler authority
    The isolated compiler produces diagnostics and bytecode before source evidence is read.
    Successful signature, declaration, and usage extraction shares one resolved FIR environment per bridge invocation.
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests registered Kotlin cursor navigation for "<operation>"
    Then the extended assistance uses exact compiler evidence and preserves the workspace
    And each Kotlin cursor operation requires its declared read capability

    Examples:
      | build        | operation             |
      | Maven        | definition            |
      | Gradle multi | references            |
      | Maven        | implementations       |
      | Gradle multi | typeHierarchy         |
      | Maven        | callHierarchy         |
      | Gradle multi | draft implementations |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-cursor-reads-reuse-exact-java-context-analysis
  Scenario Outline: Kotlin cursor reads reuse exact Java context analysis
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests Kotlin cursor reads from a warmed Java project context
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-references-report-exact-qualified-java-and-kotlin-usages
  Scenario Outline: Saved Kotlin references report exact qualified Java and Kotlin usages
    Given a saved Kotlin reference reactor with "<layout>"
    When the daemon requests bounded references at the Kotlin declaration
    Then the references report "<coverage>" with exact UTF-16 ranges and no source changes

    Examples:
      | layout                 | coverage                   |
      | Gradle reactor         | Gradle Java and Kotlin     |
      | Maven reactor          | Maven Java and Kotlin      |
      | Gradle stale producer  | Kotlin source set only     |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#returned-kotlin-reference-paths-carry-saved-content-hashes
  Scenario: Returned Kotlin reference paths carry saved content hashes
    Given a saved Kotlin reference reactor with "Maven reactor"
    When the daemon requests bounded references at the Kotlin declaration
    Then the references report "Maven Java and Kotlin with content hashes" with exact UTF-16 ranges and no source changes

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-implementation-lookup-reports-bounded-coverage
  Scenario Outline: Saved Kotlin implementation lookup reports bounded coverage
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon looks up saved Kotlin implementations with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case        |
      | Maven        | exact       |
      | Gradle multi | exact       |
      | Maven        | empty       |
      | Gradle multi | empty       |
      | Maven        | unavailable |
      | Gradle multi | unavailable |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-implementation-lookup-works-before-a-first-mixed-build
  Scenario Outline: Saved Kotlin implementation lookup works before a first mixed build
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon looks up saved Kotlin implementations with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                |
      | Maven        | clean cycle         |
      | Gradle multi | clean cycle         |
      | Maven        | cycle Kotlin broken |
      | Gradle multi | cycle Kotlin broken |
      | Maven        | cycle Java broken   |
      | Gradle multi | cycle Java broken   |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-type-hierarchy-reports-bound-relations
  Scenario Outline: Saved Kotlin type hierarchy reports bound relations
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests the saved Kotlin type hierarchy with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case        |
      | Maven        | declaration |
      | Gradle multi | type use    |
      | Maven        | isolated    |
      | Gradle multi | isolated    |
      | Maven        | unavailable |
      | Gradle multi | unavailable |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-call-hierarchy-reports-exact-callers-and-sites
  Scenario Outline: Saved Kotlin call hierarchy reports exact callers and sites
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests the saved Kotlin call hierarchy with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case        |
      | Maven        | incoming    |
      | Gradle multi | outgoing    |
      | Maven        | isolated    |
      | Gradle multi | isolated    |
      | Maven        | unavailable |
      | Gradle multi | unavailable |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-definition-binds-a-declared-upstream-java-method
  Scenario Outline: Saved Kotlin definition binds a declared upstream Java method
    The upstream declaration carries its saved digest and JVM identity.
    The clean cases also bind a separate same-module Java call.
    The evaluated Gradle fixture reports local-java-saved, the local JVM callable identity, and its saved digest.
    The Maven fixture preserves its compiler-bound local location with no origin field.
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests an upstream Java definition with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case      |
      | Maven        | clean     |
      | Gradle multi | clean     |
      | Maven        | ambiguous |
      | Gradle multi | ambiguous |
      | Maven        | stale     |
      | Gradle multi | stale     |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-reads-preserve-the-main-classpath-boundary
  Scenario Outline: Saved Kotlin TEST reads preserve the MAIN classpath boundary
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case      |
      | Maven        | warm      |
      | Gradle multi | warm      |
      | Maven        | isolation |
      | Gradle multi | isolation |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-reads-bootstrap-main-without-project-outputs
  Scenario Outline: Saved Kotlin TEST reads bootstrap MAIN without project outputs
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case            |
      | Maven        | source-only     |
      | Gradle multi | source-only     |
      | Maven        | warm            |
      | Gradle multi | warm            |
      | Maven        | main-unproven   |
      | Gradle multi | main-unproven   |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-reports-persistent-errors-in-an-uncompiled-jvm-cycle
  Scenario Outline: Saved Kotlin MAIN reports persistent errors in an uncompiled JVM cycle
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                   |
      | Maven        | main-cyclic-error      |
      | Gradle multi | main-cyclic-error      |
      | Maven        | main-isolated-error    |
      | Gradle multi | main-isolated-error    |
      | Maven        | main-incoherent-java  |
      | Gradle multi | main-incoherent-java  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-checks-a-valid-jvm-cycle-before-build
  Scenario Outline: Saved Kotlin MAIN checks a valid JVM cycle before build
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "main-cycle-healthy" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-references-include-bound-same-module-kotlin-tests
  Scenario Outline: Saved Kotlin MAIN references include bound same module Kotlin tests
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                             |
      | Maven        | test-references-cold             |
      | Gradle multi | test-references-cold             |
      | Maven        | test-references-warm             |
      | Gradle multi | test-references-warm             |
      | Maven        | test-references-internal-cold    |
      | Gradle multi | test-references-internal-cold    |
      | Maven        | test-references-internal-unicode |
      | Gradle multi | test-references-internal-unicode |


  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-references-include-bound-same-module-kotlin-tests
  Scenario Outline: Kotlin TEST references open bound production and test uses on <build>
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                |
      | Maven        | test-references-internal-anchor-unicode             |
      | Gradle multi | test-references-internal-anchor-unicode             |
      | Maven        | test-references-internal-anchor-kotlin-only-unicode |
      | Gradle multi | test-references-internal-anchor-kotlin-only-unicode |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-references-include-bound-same-module-kotlin-tests
  Scenario Outline: Kotlin TEST references open bound production and test uses with a production dependency on <build>
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "test-references-internal-anchor-kotlin-only-production-dependency-unicode" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-references-include-bound-same-module-kotlin-tests
  Scenario Outline: Kotlin MAIN references find owning tests with a production dependency on <build>
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "test-references-internal-kotlin-only-production-dependency-unicode" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-function-references-stay-in-the-owning-test-source-set
  Scenario Outline: Saved Kotlin TEST function references stay in the owning test source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                        |
      | Maven        | test-owned-references-cold |
      | Gradle multi | test-owned-references-cold |
      | Maven        | test-owned-references-warm |
      | Gradle multi | test-owned-references-warm |
      | Maven        | test-owned-references-bad  |
      | Gradle multi | test-owned-references-bad  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-type-navigation-stays-in-the-owning-test-source-set
  Scenario Outline: Saved Kotlin TEST type navigation stays in the owning TEST source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                     |
      | Maven        | test-navigation-cold     |
      | Gradle multi | test-navigation-cold     |
      | Maven        | test-navigation-warm     |
      | Gradle multi | test-navigation-warm     |
      | Maven        | test-navigation-refused  |
      | Gradle multi | test-navigation-refused  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-resolves-a-jvm-report-identity
  Scenario Outline: Saved Kotlin TEST source resolves a JVM report identity
    Given a saved Kotlin JUnit source fixture for "<build>"
    When the daemon resolves reported JVM test identities with bound TEST authority
    Then the exact class and method locations are attested and unsafe lookups are refused

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-verifies-the-java-test-helper-image
  Scenario Outline: Saved Kotlin TEST source verifies the Java TEST helper image
    Given a saved Kotlin JUnit source fixture for "<build>"
    When the daemon resolves reported JVM test identities with bound TEST authority
    Then the exact class and method locations are attested and unsafe lookups are refused

    Examples:
      | build             |
      | Maven mixed TEST  |
      | Gradle mixed TEST |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-attests-a-java-test-caller
  Scenario Outline: Saved Kotlin TEST source attests a Java TEST caller
    Given a saved Kotlin JUnit source fixture for "<build>"
    When the daemon resolves reported JVM test identities with bound TEST authority
    Then the exact class and method locations are attested and unsafe lookups are refused

    Examples:
      | build                     |
      | Maven Java calls Kotlin   |
      | Gradle Java calls Kotlin  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-attests-a-reciprocal-test-cycle
  Scenario Outline: Saved Kotlin TEST source attests a reciprocal TEST cycle
    Given a saved Kotlin JUnit source fixture for "<build>"
    When the daemon resolves reported JVM test identities with bound TEST authority
    Then the exact class and method locations are attested and unsafe lookups are refused

    Examples:
      | build                 |
      | Maven reciprocal TEST |
      | Gradle reciprocal TEST |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-type-references-include-qualified-downstream-main-callers
  Scenario Outline: Saved Kotlin type references include qualified downstream MAIN callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests saved references across the declared MAIN dependency
    Then downstream references are attested and the saved workspace is preserved

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-construction-defines-the-upstream-kotlin-type
  Scenario Outline: Saved Kotlin construction defines the upstream Kotlin type
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests the definition of a saved downstream Kotlin constructor call
    Then the exact upstream Kotlin class is attested without project writes

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-type-tokens-define-the-upstream-kotlin-class
  Scenario Outline: Saved Kotlin type tokens define the upstream Kotlin class
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests upstream Kotlin definitions from type and constructor tokens
    Then the exact upstream Kotlin class is attested without project writes

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

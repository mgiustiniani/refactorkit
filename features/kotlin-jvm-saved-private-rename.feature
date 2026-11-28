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

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#managed-kotlin-apply-reports-the-transaction-compiler-attestation
  Scenario Outline: Managed Kotlin apply reports the transaction compiler attestation
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<compiler>"
    Then the live Kotlin compiler gate has preserved the expected workspace bytes

    Examples:
      | build  | compiler         |
      | Gradle | attested Apply   |
      | Maven  | attested Apply   |
      | Gradle | changed compiler |
      | Maven  | changed compiler |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-parameter-rename-updates-proven-named-labels
  Scenario Outline: Saved Kotlin parameter rename updates proven named labels
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "parameter"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Gradle |
      | Maven  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-local-rename-preserves-lexical-binding
  Scenario Outline: Saved Kotlin local rename preserves lexical binding
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "local variable"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Gradle |
      | Maven  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-cursor-authorizes-a-file-private-function-rename
  Scenario Outline: Saved Kotlin TEST cursor authorizes a file private function rename
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<consumer>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | consumer           |
      | Maven        | test-rename-cold   |
      | Gradle multi | test-rename-cold   |
      | Maven        | test-rename-warm   |
      | Gradle multi | test-rename-warm   |
      | Maven        | test-rename-opaque |
      | Gradle multi | test-rename-opaque |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-rename-rollback-reports-the-verified-restored-image
  Scenario Outline: Kotlin TEST rename rollback reports the verified restored image
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<consumer>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | consumer                  |
      | Maven        | test-rename-rollback-cold |
      | Gradle multi | test-rename-rollback-cold |
      | Maven        | test-rename-rollback-warm |
      | Gradle multi | test-rename-rollback-warm |
      | Maven        | test-rename-rollback-drift |
      | Gradle multi | test-rename-rollback-drift |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-cursor-renames-parameters-and-local-variables
  Scenario Outline: Saved Kotlin TEST cursor renames parameters and local variables
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<authority>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | authority               |
      | Maven        | test-rename-lexical-cold |
      | Gradle multi | test-rename-lexical-cold |
      | Maven        | test-rename-lexical-warm |
      | Gradle multi | test-rename-lexical-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-function-rename-updates-java-and-kotlin-callers
  Scenario Outline: Saved Kotlin public JVM function rename updates Java and Kotlin callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM function"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-updates-java-and-kotlin-constructors
  Scenario Outline: Saved Kotlin public JVM type rename updates Java and Kotlin constructors
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM type"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-preserves-int-constructor-bindings
  Scenario Outline: Saved Kotlin public JVM type rename preserves Int constructor bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM type with Int constructor"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-updates-explicit-imports-and-signatures
  Scenario Outline: Saved Kotlin public JVM type rename updates explicit imports and signatures
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM type with explicit imports"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-preserves-explicit-import-aliases
  Scenario Outline: Saved Kotlin public JVM type rename preserves explicit import aliases
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM type with an import alias"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-updates-declared-downstream-callers
  Scenario Outline: Saved Kotlin public JVM type rename updates declared downstream callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM type with downstream callers"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-private-top-level-properties
  Scenario Outline: Saved Kotlin cursor renames private top-level properties
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<authority>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | authority                      |
      | Maven        | private top-level property     |
      | Gradle multi | private top-level property     |
      | Maven        | test-rename-property-cold      |
      | Gradle multi | test-rename-property-cold      |
      | Maven        | test-rename-property-warm      |
      | Gradle multi | test-rename-property-warm      |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-top-level-property-with-primitive-updates
  Scenario Outline: Saved Kotlin cursor renames a private top-level property with primitive updates
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<authority>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | authority |
      | Maven        | private top-level compound property |
      | Gradle multi | private top-level compound property |
      | Maven        | test-rename-property-compound-cold |
      | Gradle multi | test-rename-property-compound-cold |
      | Maven        | test-rename-property-compound-warm |
      | Gradle multi | test-rename-property-compound-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-private-member-properties
  Scenario Outline: Saved Kotlin cursor renames private member properties
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<authority>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | authority |
      | Maven        | private member property |
      | Gradle multi | private member property |
      | Maven        | test-rename-property-member-cold |
      | Gradle multi | test-rename-property-member-cold |
      | Maven        | test-rename-property-member-warm |
      | Gradle multi | test-rename-property-member-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-member-property-with-primitive-updates
  Scenario Outline: Saved Kotlin cursor renames a private member property with primitive updates
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<authority>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | authority |
      | Maven        | private member compound property |
      | Gradle multi | private member compound property |
      | Maven        | test-rename-property-member-compound-cold |
      | Gradle multi | test-rename-property-member-compound-cold |
      | Maven        | test-rename-property-member-compound-warm |
      | Gradle multi | test-rename-property-member-compound-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-private-primary-constructor-properties
  Scenario Outline: Saved Kotlin cursor renames private primary constructor properties
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<authority>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | authority |
      | Maven        | private constructor property |
      | Gradle multi | private constructor property |
      | Maven        | test-rename-property-constructor-cold |
      | Gradle multi | test-rename-property-constructor-cold |
      | Maven        | test-rename-property-constructor-warm |
      | Gradle multi | test-rename-property-constructor-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-primary-constructor-property-with-primitive-updates
  Scenario Outline: Saved Kotlin cursor renames a primary constructor property with primitive updates
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<authority>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | authority                                  |
      | Maven        | private constructor compound property      |
      | Gradle multi | private constructor compound property      |
      | Maven        | test-rename-property-constructor-rmw-cold   |
      | Gradle multi | test-rename-property-constructor-rmw-cold   |
      | Maven        | test-rename-property-constructor-rmw-warm   |
      | Gradle multi | test-rename-property-constructor-rmw-warm   |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-property-rename-updates-exact-jvm-accessors
  Scenario Outline: Saved Kotlin public property rename updates exact JVM accessors
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM property"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-property-rename-updates-direct-downstream-callers
  Scenario Outline: Saved Kotlin public property rename updates direct downstream callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM property with downstream callers"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-property-navigates-the-direct-main-dependency
  Scenario Outline: Saved Kotlin public property navigates the direct MAIN dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves saved Kotlin properties and their exact downstream JVM usages
    Then the dependency draft definition preserves the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-java-accessors-define-the-upstream-kotlin-property
  Scenario Outline: Saved Java accessors define the upstream Kotlin property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves saved Java accessors to their upstream Kotlin property
    Then the dependency draft definition preserves the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-member-function
  Scenario Outline: Saved Kotlin cursor renames a private member function
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<case>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | case                                 |
      | Maven        | private member function              |
      | Gradle multi | private member function              |
      | Maven        | test-rename-member-function-cold     |
      | Gradle multi | test-rename-member-function-cold     |
      | Maven        | test-rename-member-function-warm     |
      | Gradle multi | test-rename-member-function-warm     |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-member-function-rename-preserves-overloads
  Scenario Outline: Saved Kotlin public member function rename preserves overloads
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM member function"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-extension
  Scenario Outline: Saved Kotlin cursor renames a private extension
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "private extension function"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-cursor-renames-a-private-extension
  Scenario Outline: Saved Kotlin TEST cursor renames a private extension
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "<case>"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        | case                            |
      | Maven        | test-rename-extension-cold      |
      | Gradle multi | test-rename-extension-cold      |
      | Maven        | test-rename-extension-warm      |
      | Gradle multi | test-rename-extension-warm      |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-public-jvm-extension
  Scenario Outline: Saved Kotlin cursor renames a public JVM extension
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When a saved Kotlin function rename is requested with "public JVM extension function"
    Then only the compiler-closed rename can apply and roll back exactly

    Examples:
      | build        |
      | Maven        |
      | Gradle       |

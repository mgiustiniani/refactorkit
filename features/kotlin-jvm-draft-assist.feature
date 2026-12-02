@functional-requirement @partial
Feature: Compiler-backed Kotlin assistance on an immutable unsaved document

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-mixed-context-qualifies-kotlin-draft-assistance
  Scenario Outline: Saved mixed context qualifies Kotlin draft assistance
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon completes and explains the unsaved Kotlin call
    Then draft assistance returns the exact ranges and refuses stale authority without writing the workspace

    Examples:
      | build  |
      | Gradle |
      | Maven  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-the-selected-class-method-overload
  Scenario Outline: Kotlin production drafts navigate with an evaluated production dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon navigates a Kotlin production draft with an evaluated production dependency
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-diagnostics-follow-captured-java
  Scenario Outline: Kotlin diagnostics follow captured Java production sources
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon checks the same Kotlin source with changed Java buffers
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-completion-proves-argument-labels
  Scenario Outline: Draft completion proves overloaded Kotlin argument labels
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon completes a partial and an empty Kotlin argument label
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-completion-proves-compiled-argument-labels
  Scenario Outline: Draft completion proves compiled Kotlin argument labels
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon completes argument labels from compiled Kotlin dependencies
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build  |
      | Maven  |
      | Gradle |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#incomplete-kotlin-calls-and-receiver-queries-use-bound-draft-evidence
  Scenario Outline: Incomplete Kotlin calls and receiver queries use bound draft evidence
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon inspects open calls, a receiver and JVM references in Kotlin drafts
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build  |
      | Gradle |
      | Maven  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-kotlin-adds-only-a-unique-compiler-proven-import
  Scenario Outline: Draft Kotlin adds only a unique compiler-proven import
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon checks the missing Kotlin import in an immutable draft
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-kotlin-imports-unique-types-from-the-selected-compile-scope
  Scenario Outline: Draft Kotlin imports unique types from the selected compile scope
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon checks JAR and source imports, collisions and classpath drift in the selected compile scope
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#versioned-kotlin-test-drafts-use-the-owning-test-classpath
  Scenario Outline: Versioned Kotlin TEST drafts use the owning TEST classpath
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case              |
      | Maven        | editor-test-cold  |
      | Gradle multi | editor-test-cold  |
      | Maven        | editor-test-warm  |
      | Gradle multi | editor-test-warm  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-draft-imports-a-unique-public-classpath-type
  Scenario Outline: Kotlin TEST draft imports a unique public classpath type
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                  |
      | Maven        | test-import-cold      |
      | Gradle multi | test-import-cold      |
      | Maven        | test-import-warm      |
      | Gradle multi | test-import-warm      |
      | Maven        | test-import-ambiguous |
      | Gradle multi | test-import-ambiguous |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-imports-count-only-exported-jdk-types
  Scenario Outline: Kotlin TEST imports count only exported JDK types
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                       |
      | Maven        | test-import-jdk-hidden     |
      | Gradle multi | test-import-jdk-hidden     |
      | Maven        | test-import-jdk-exported   |
      | Gradle multi | test-import-jdk-exported   |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#versioned-kotlin-draft-diagnostics-report-compiler-ranges
  Scenario Outline: Versioned Kotlin draft diagnostics report compiler ranges
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon diagnoses an immutable Kotlin draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case             |
      | Maven        | main             |
      | Gradle multi | main             |
      | Maven        | test-diagnostics |
      | Gradle multi | test-diagnostics |
      | Maven        | truncated        |
      | Gradle multi | stale            |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#versioned-kotlin-draft-diagnostics-report-compiler-ranges
  Scenario Outline: Kotlin test diagnostics respect the module friend path on <build>
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon diagnoses an immutable Kotlin draft with "test-diagnostics-friend" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#versioned-kotlin-draft-diagnostics-report-compiler-ranges
  Scenario Outline: Kotlin test definitions open internal declarations in saved production on <build>
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon diagnoses an immutable Kotlin draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                   |
      | Maven        | test-diagnostics-friend-definition                     |
      | Gradle multi | test-diagnostics-friend-definition                     |
      | Maven        | test-diagnostics-friend-definition-unicode             |
      | Gradle multi | test-diagnostics-friend-definition-unicode             |
      | Maven        | test-diagnostics-friend-definition-kotlin-only-unicode |
      | Gradle multi | test-diagnostics-friend-definition-kotlin-only-unicode |


  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-drafts-share-an-attested-source-set
  Scenario Outline: Kotlin drafts share an attested source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon evaluates two Kotlin drafts with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case            |
      | Maven        | multi-main      |
      | Gradle multi | multi-main      |
      | Maven        | multi-test      |
      | Gradle multi | multi-test      |
      | Maven        | multi-main-scope |
      | Gradle multi | multi-test-scope |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-signatures-and-imports-attest-companion-buffers
  Scenario Outline: Kotlin draft signatures and imports attest companion buffers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews a companion Kotlin draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case               |
      | Maven        | companion-main     |
      | Gradle multi | companion-main     |
      | Maven        | companion-test     |
      | Gradle multi | companion-test     |
      | Maven        | companion-stale    |
      | Gradle multi | companion-competes |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-open-calls-preserve-inferred-initializers
  Scenario Outline: Kotlin open calls preserve inferred initializers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon checks an inferred Kotlin initializer after a comma with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                   |
      | Maven        | inferred-open-main     |
      | Gradle multi | inferred-open-main     |
      | Maven        | inferred-open-test     |
      | Gradle multi | inferred-open-test     |
      | Maven        | inferred-open-overload |
      | Gradle multi | inferred-open-test-overload |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-imports-keep-binding-with-one-main-image
  Scenario Outline: Kotlin TEST imports keep binding with one MAIN image
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews a companion Kotlin draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                |
      | Maven        | companion-test      |
      | Gradle multi | companion-test      |
      | Maven        | companion-test-warm |
      | Gradle multi | companion-test-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-diagnostics-use-the-direct-main-dependency-overlay
  Scenario Outline: Kotlin draft diagnostics use the direct MAIN dependency overlay
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon diagnoses Kotlin drafts across the direct MAIN dependency
    Then the dependency draft diagnostics preserve the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-completion-resolves-a-receiver-from-the-direct-main-dependency
  Scenario Outline: Kotlin draft completion resolves a receiver from the direct MAIN dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon completes a Kotlin receiver from its direct MAIN dependency draft
    Then the dependency draft completion preserves the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-call-assistance-uses-the-direct-main-dependency
  Scenario Outline: Kotlin draft call assistance uses the direct MAIN dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads Kotlin call signatures from its direct MAIN dependency draft
    Then the dependency draft call assistance preserves the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-missing-import-uses-the-direct-main-dependency
  Scenario Outline: Kotlin draft missing import uses the direct MAIN dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon proves a missing import from its direct MAIN dependency draft
    Then the dependency draft import preserves the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-to-the-direct-main-dependency
  Scenario Outline: Kotlin draft definition navigates to the direct MAIN dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin draft call into its direct MAIN dependency draft
    Then the dependency draft definition preserves the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-within-the-main-source-set
  Scenario Outline: Kotlin draft definition navigates within the MAIN source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin draft call in the same MAIN source set
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-within-the-owning-test-source-set
  Scenario Outline: Kotlin draft definition navigates within the owning TEST source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                       |
      | Maven        | test-draft-definition-cold |
      | Gradle multi | test-draft-definition-cold |
      | Maven        | test-draft-definition-warm |
      | Gradle multi | test-draft-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-to-a-saved-source-in-the-owning-source-set
  Scenario Outline: Kotlin draft definition navigates to a saved source in the owning source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon validates Kotlin draft definitions against saved files with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                             |
      | Maven        | main                             |
      | Gradle multi | main                             |
      | Maven        | test-draft-saved-definition-cold |
      | Gradle multi | test-draft-saved-definition-cold |
      | Maven        | test-draft-saved-definition-warm |
      | Gradle multi | test-draft-saved-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-the-selected-class-method-overload
  Scenario Outline: Kotlin draft definition resolves the selected class method overload
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves overloaded Kotlin draft calls with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                             |
      | Maven        | main                             |
      | Gradle multi | main                             |
      | Maven        | test-draft-member-definition-cold |
      | Gradle multi | test-draft-member-definition-cold |
      | Maven        | test-draft-member-definition-warm |
      | Gradle multi | test-draft-member-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-distinguishes-class-and-primary-constructor
  Scenario Outline: Kotlin draft definition distinguishes class and primary constructor
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves Kotlin draft types and constructors with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                              |
      | Maven        | main                              |
      | Gradle multi | main                              |
      | Maven        | test-draft-type-definition-cold   |
      | Gradle multi | test-draft-type-definition-cold   |
      | Maven        | test-draft-type-definition-warm   |
      | Gradle multi | test-draft-type-definition-warm   |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-binds-a-saved-java-static-method
  Scenario Outline: Kotlin draft definition binds saved Java static and instance methods
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Java declaration from a Kotlin MAIN draft
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-draft-definition-binds-a-saved-main-java-static-method
  Scenario Outline: Kotlin TEST draft definition binds saved MAIN Java static and instance methods
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                  |
      | Maven        | test-draft-main-java-definition-cold |
      | Gradle multi | test-draft-main-java-definition-cold |
      | Maven        | test-draft-main-java-definition-warm |
      | Gradle multi | test-draft-main-java-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-to-the-saved-main-dependency
  Scenario Outline: Kotlin draft definition navigates to the saved MAIN dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin draft call into its saved MAIN dependency
    Then the dependency draft definition preserves the saved workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-binds-a-saved-upstream-java-method
  Scenario Outline: Kotlin draft definition binds a saved upstream Java method
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon requests an upstream Java definition with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case            |
      | Maven        | draft-clean     |
      | Gradle multi | draft-clean     |
      | Maven        | draft-stale     |
      | Gradle multi | draft-stale     |
      | Maven        | draft-ambiguous |
      | Gradle multi | draft-ambiguous |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-use-the-effective-main-source-set
  Scenario Outline: Kotlin draft references use the effective MAIN source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin MAIN references across draft and saved files
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-use-the-owning-test-source-set
  Scenario Outline: Kotlin draft references use the owning TEST source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                       |
      | Maven        | test-draft-references-cold |
      | Gradle multi | test-draft-references-cold |
      | Maven        | test-draft-references-warm |
      | Gradle multi | test-draft-references-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-member-overloads
  Scenario Outline: Kotlin draft references bind member overloads
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                              |
      | Maven        | main-draft-member-references       |
      | Gradle multi | main-draft-member-references       |
      | Maven        | test-draft-references-member-cold  |
      | Gradle multi | test-draft-references-member-cold  |
      | Maven        | test-draft-references-member-warm  |
      | Gradle multi | test-draft-references-member-warm  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-type-and-its-constructions
  Scenario Outline: Kotlin draft references bind a type and its constructions
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft type usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                            |
      | Maven        | main                            |
      | Gradle multi | main                            |
      | Maven        | test-draft-type-references-cold |
      | Gradle multi | test-draft-type-references-cold |
      | Maven        | test-draft-type-references-warm |
      | Gradle multi | test-draft-type-references-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-follow-the-direct-main-consumer
  Scenario Outline: Kotlin draft references follow the direct MAIN consumer
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft class usages across its direct MAIN consumer
    Then downstream references are attested and the saved workspace is preserved

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-implementations-use-the-owning-source-set
  Scenario Outline: Kotlin draft implementations use the owning source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft implementations with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                            |
      | Maven        | main                            |
      | Gradle multi | main                            |
      | Maven        | test-draft-implementations-cold |
      | Gradle multi | test-draft-implementations-cold |
      | Maven        | test-draft-implementations-warm |
      | Gradle multi | test-draft-implementations-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-type-hierarchy-uses-the-owning-source-set
  Scenario Outline: Kotlin draft type hierarchy uses the owning source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft type hierarchies with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                           |
      | Maven        | main                           |
      | Gradle multi | main                           |
      | Maven        | test-draft-type-hierarchy-cold |
      | Gradle multi | test-draft-type-hierarchy-cold |
      | Maven        | test-draft-type-hierarchy-warm |
      | Gradle multi | test-draft-type-hierarchy-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-call-hierarchy-uses-the-owning-source-set
  Scenario Outline: Kotlin draft call hierarchy uses the owning source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft call hierarchies with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                           |
      | Maven        | main                           |
      | Gradle multi | main                           |
      | Maven        | test-draft-call-hierarchy-cold |
      | Gradle multi | test-draft-call-hierarchy-cold |
      | Maven        | test-draft-call-hierarchy-warm |
      | Gradle multi | test-draft-call-hierarchy-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-top-level-property
  Scenario Outline: Kotlin draft definition resolves a top-level property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                |
      | Maven        | main                                |
      | Gradle multi | main                                |
      | Maven        | test-draft-property-definition-cold |
      | Gradle multi | test-draft-property-definition-cold |
      | Maven        | test-draft-property-definition-warm |
      | Gradle multi | test-draft-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-top-level-property
  Scenario Outline: Kotlin draft references bind a top-level property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                |
      | Maven        | main                                |
      | Gradle multi | main                                |
      | Maven        | test-draft-references-property-cold |
      | Gradle multi | test-draft-references-property-cold |
      | Maven        | test-draft-references-property-warm |
      | Gradle multi | test-draft-references-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-member-property
  Scenario Outline: Kotlin draft definition resolves a member property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                       |
      | Maven        | member-main                                |
      | Gradle multi | member-main                                |
      | Maven        | test-draft-member-property-definition-cold |
      | Gradle multi | test-draft-member-property-definition-cold |
      | Maven        | test-draft-member-property-definition-warm |
      | Gradle multi | test-draft-member-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-member-property
  Scenario Outline: Kotlin draft references bind a member property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                       |
      | Maven        | member-main                                |
      | Gradle multi | member-main                                |
      | Maven        | test-draft-references-member-property-cold |
      | Gradle multi | test-draft-references-member-property-cold |
      | Maven        | test-draft-references-member-property-warm |
      | Gradle multi | test-draft-references-member-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-constructor-property
  Scenario Outline: Kotlin draft definition resolves a constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                            |
      | Maven        | constructor-main                                |
      | Gradle multi | constructor-main                                |
      | Maven        | test-draft-constructor-property-definition-cold |
      | Gradle multi | test-draft-constructor-property-definition-cold |
      | Maven        | test-draft-constructor-property-definition-warm |
      | Gradle multi | test-draft-constructor-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-constructor-property
  Scenario Outline: Kotlin draft references bind a constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                            |
      | Maven        | constructor-main                                |
      | Gradle multi | constructor-main                                |
      | Maven        | test-draft-references-constructor-property-cold |
      | Gradle multi | test-draft-references-constructor-property-cold |
      | Maven        | test-draft-references-constructor-property-warm |
      | Gradle multi | test-draft-references-constructor-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-mutable-property
  Scenario Outline: Kotlin draft definition resolves a mutable property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                        |
      | Maven        | mutable-main                                |
      | Gradle multi | mutable-main                                |
      | Maven        | test-draft-mutable-property-definition-cold |
      | Gradle multi | test-draft-mutable-property-definition-cold |
      | Maven        | test-draft-mutable-property-definition-warm |
      | Gradle multi | test-draft-mutable-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-mutable-property
  Scenario Outline: Kotlin draft references bind a mutable property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                        |
      | Maven        | mutable-main                                |
      | Gradle multi | mutable-main                                |
      | Maven        | test-draft-references-mutable-property-cold |
      | Gradle multi | test-draft-references-mutable-property-cold |
      | Maven        | test-draft-references-mutable-property-warm |
      | Gradle multi | test-draft-references-mutable-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-read-write-property
  Scenario Outline: Kotlin draft definition resolves a read-write property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                           |
      | Maven        | read-write-main                                |
      | Gradle multi | read-write-main                                |
      | Maven        | test-draft-read-write-property-definition-cold |
      | Gradle multi | test-draft-read-write-property-definition-cold |
      | Maven        | test-draft-read-write-property-definition-warm |
      | Gradle multi | test-draft-read-write-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-read-write-property
  Scenario Outline: Kotlin draft references bind a read-write property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                           |
      | Maven        | read-write-main                                |
      | Gradle multi | read-write-main                                |
      | Maven        | test-draft-references-read-write-property-cold |
      | Gradle multi | test-draft-references-read-write-property-cold |
      | Maven        | test-draft-references-read-write-property-warm |
      | Gradle multi | test-draft-references-read-write-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-mutable-constructor-property
  Scenario Outline: Kotlin draft definition resolves a mutable constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                |
      | Maven        | mutable-constructor-main                            |
      | Gradle multi | mutable-constructor-main                            |
      | Maven        | test-draft-mutable-constructor-property-definition-cold |
      | Gradle multi | test-draft-mutable-constructor-property-definition-cold |
      | Maven        | test-draft-mutable-constructor-property-definition-warm |
      | Gradle multi | test-draft-mutable-constructor-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-mutable-constructor-property
  Scenario Outline: Kotlin draft references bind a mutable constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                |
      | Maven        | mutable-constructor-main                            |
      | Gradle multi | mutable-constructor-main                            |
      | Maven        | test-draft-references-mutable-constructor-property-cold |
      | Gradle multi | test-draft-references-mutable-constructor-property-cold |
      | Maven        | test-draft-references-mutable-constructor-property-warm |
      | Gradle multi | test-draft-references-mutable-constructor-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-read-write-constructor-property
  Scenario Outline: Kotlin draft definition resolves a read-write constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                     |
      | Maven        | read-write-constructor-main                              |
      | Gradle multi | read-write-constructor-main                              |
      | Maven        | test-draft-read-write-constructor-property-definition-cold |
      | Gradle multi | test-draft-read-write-constructor-property-definition-cold |
      | Maven        | test-draft-read-write-constructor-property-definition-warm |
      | Gradle multi | test-draft-read-write-constructor-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-read-write-constructor-property
  Scenario Outline: Kotlin draft references bind a read-write constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                     |
      | Maven        | read-write-constructor-main                              |
      | Gradle multi | read-write-constructor-main                              |
      | Maven        | test-draft-references-read-write-constructor-property-cold |
      | Gradle multi | test-draft-references-read-write-constructor-property-cold |
      | Maven        | test-draft-references-read-write-constructor-property-warm |
      | Gradle multi | test-draft-references-read-write-constructor-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-mutable-top-level-property
  Scenario Outline: Kotlin draft definition resolves a mutable top-level property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves a Kotlin property from a draft with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                          |
      | Maven        | mutable-top-level-main                        |
      | Gradle multi | mutable-top-level-main                        |
      | Maven        | test-draft-mutable-top-level-property-definition-cold |
      | Gradle multi | test-draft-mutable-top-level-property-definition-cold |
      | Maven        | test-draft-mutable-top-level-property-definition-warm |
      | Gradle multi | test-draft-mutable-top-level-property-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-mutable-top-level-property
  Scenario Outline: Kotlin draft references bind a mutable top-level property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon finds Kotlin draft property usages with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                          |
      | Maven        | mutable-top-level-main                        |
      | Gradle multi | mutable-top-level-main                        |
      | Maven        | test-draft-references-mutable-top-level-property-cold |
      | Gradle multi | test-draft-references-mutable-top-level-property-cold |
      | Maven        | test-draft-references-mutable-top-level-property-warm |
      | Gradle multi | test-draft-references-mutable-top-level-property-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-companion-overload
  Scenario Outline: Kotlin draft definition resolves a companion overload
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon resolves overloaded Kotlin draft calls with "companion-main" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-companion-overloads
  Scenario Outline: Kotlin draft references bind companion overloads
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "main-draft-companion-references" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-companion-navigation-uses-the-owning-test-source-set
  Scenario Outline: Kotlin draft companion navigation uses the owning TEST source set
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                 |
      | Maven        | test-draft-references-companion-cold |
      | Gradle multi | test-draft-references-companion-cold |
      | Maven        | test-draft-references-companion-warm |
      | Gradle multi | test-draft-references-companion-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-navigation-proves-a-jvmstatic-companion-bridge
  Scenario Outline: Kotlin draft navigation proves a JvmStatic companion bridge
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "main-draft-jvm-static-companion-references" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-java-definition-resolves-a-local-jvmstatic-companion
  Scenario Outline: Saved Java definition resolves a local JvmStatic companion
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "main-saved-java-jvmstatic-definition" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-draft-definition-resolves-a-saved-jvmstatic-companion
  Scenario Outline: Java draft definition resolves a saved JvmStatic companion
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "main-java-draft-jvmstatic-definition" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-jvmstatic-companion-references-cross-java-and-kotlin
  Scenario Outline: Saved JvmStatic companion references cross Java and Kotlin
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                   |
      | Maven        | main-saved-static-references-cold      |
      | Maven        | main-saved-static-references-warm      |
      | Gradle multi | main-saved-static-references-cold      |
      | Gradle multi | main-saved-static-references-warm      |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-jvmstatic-companion-references-include-saved-java
  Scenario Outline: Draft JvmStatic companion references include saved Java
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                   |
      | Maven        | main-draft-static-references-cold      |
      | Maven        | main-draft-static-references-warm      |
      | Gradle multi | main-draft-static-references-cold      |
      | Gradle multi | main-draft-static-references-warm      |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-draft-jvmstatic-companion-references-include-saved-kotlin
  Scenario Outline: Java draft JvmStatic companion references include saved Kotlin
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                   |
      | Maven        | java-draft-static-references-cold      |
      | Maven        | java-draft-static-references-warm      |
      | Gradle multi | java-draft-static-references-cold      |
      | Gradle multi | java-draft-static-references-warm      |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-companion-references-include-java-drafts
  Scenario Outline: Saved Kotlin companion references include Java drafts
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                    |
      | Maven        | kotlin-saved-java-draft-refs-cold        |
      | Maven        | kotlin-saved-java-draft-refs-warm        |
      | Gradle multi | kotlin-saved-java-draft-refs-cold        |
      | Gradle multi | kotlin-saved-java-draft-refs-warm        |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-companion-references-include-kotlin-and-java-drafts
  Scenario Outline: Kotlin companion references include Kotlin and Java drafts
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                    |
      | Maven        | kotlin-java-draft-refs-cold             |
      | Maven        | kotlin-java-draft-refs-warm             |
      | Gradle multi | kotlin-java-draft-refs-cold             |
      | Gradle multi | kotlin-java-draft-refs-warm             |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-companion-references-include-kotlin-and-java-drafts
  Scenario Outline: Java companion references include Kotlin and Java drafts
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                  |
      | Maven        | java-kotlin-mixed-refs-cold            |
      | Maven        | java-kotlin-mixed-refs-warm            |
      | Gradle multi | java-kotlin-mixed-refs-cold            |
      | Gradle multi | java-kotlin-mixed-refs-warm            |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-companion-definition-includes-kotlin-and-java-drafts
  Scenario Outline: Java companion definition includes Kotlin and Java drafts
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                      |
      | Maven        | java-kotlin-mixed-definition-cold          |
      | Maven        | java-kotlin-mixed-definition-warm          |
      | Gradle multi | java-kotlin-mixed-definition-cold          |
      | Gradle multi | java-kotlin-mixed-definition-warm          |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-java-definition-includes-editor-drafts
  Scenario Outline: Kotlin Java definition includes editor drafts
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                |
      | Maven        | kotlin-java-overlay-definition-cold |
      | Maven        | kotlin-java-overlay-definition-warm |
      | Gradle multi | kotlin-java-overlay-definition-cold |
      | Gradle multi | kotlin-java-overlay-definition-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-java-references-include-editor-drafts
  Scenario Outline: Kotlin Java references include editor drafts
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                |
      | Maven        | kotlin-java-overlay-references-cold |
      | Maven        | kotlin-java-overlay-references-warm |
      | Gradle multi | kotlin-java-overlay-references-cold |
      | Gradle multi | kotlin-java-overlay-references-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-java-navigation-with-production-dependency
  Scenario Outline: Kotlin navigation resolves Java drafts with a production dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                    |
      | Maven        | kotlin-java-navigation-dependency-cold  |
      | Maven        | kotlin-java-navigation-dependency-warm  |
      | Gradle multi | kotlin-java-navigation-dependency-cold  |
      | Gradle multi | kotlin-java-navigation-dependency-warm  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-local-method-references-include-kotlin-callers
  Scenario Outline: Java local method references include Kotlin callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                               |
      | Maven        | java-local-method-references-cold  |
      | Maven        | java-local-method-references-warm  |
      | Gradle multi | java-local-method-references-cold  |
      | Gradle multi | java-local-method-references-warm  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-java-local-method-references-include-kotlin-callers
  Scenario Outline: Saved Java local method references include Kotlin callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                     |
      | Maven        | saved-java-local-method-references-cold  |
      | Maven        | saved-java-local-method-references-warm  |
      | Gradle multi | saved-java-local-method-references-cold  |
      | Gradle multi | saved-java-local-method-references-warm  |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-local-method-references-with-production-dependency
  Scenario Outline: Java draft method references include Kotlin with a production dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                    |
      | Maven        | java-local-method-dependency-cold       |
      | Maven        | java-local-method-dependency-warm       |
      | Gradle multi | java-local-method-dependency-cold       |
      | Gradle multi | java-local-method-dependency-warm       |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-local-method-references-with-production-dependency
  Scenario Outline: Saved Java local method references with a production dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                    |
      | Maven        | saved-java-local-method-dependency-cold |
      | Maven        | saved-java-local-method-dependency-warm |
      | Gradle multi | saved-java-local-method-dependency-cold |
      | Gradle multi | saved-java-local-method-dependency-warm |

  @REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-local-java-navigation-with-production-dependency
  Scenario Outline: Saved Kotlin opens and finds calls to a local Java method with a production dependency
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon qualifies saved Kotlin TEST reads with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                          |
      | Maven        | kotlin-saved-java-navigation-dependency-cold  |
      | Maven        | kotlin-saved-java-navigation-dependency-warm  |
      | Gradle multi | kotlin-saved-java-navigation-dependency-cold  |
      | Gradle multi | kotlin-saved-java-navigation-dependency-warm  |

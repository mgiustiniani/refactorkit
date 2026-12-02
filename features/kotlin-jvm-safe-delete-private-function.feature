@functional-requirement @partial
Feature: Safely delete saved file-private Kotlin declarations
  The first scope is a plain, unannotated private function in a non-generated
  Kotlin main source. K2 must account for every occurrence of its exact name;
  a mixed compiler replay must preserve all surviving bindings. The managed
  plan edits only the saved declaration and can be rolled back byte for byte.

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-a-private-function-and-its-consumers
  Scenario Outline: Saved Kotlin Safe Delete verifies a private function and its consumers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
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
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer               |
      | Maven        | test-delete-cold       |
      | Gradle multi | test-delete-cold       |
      | Maven        | test-delete-warm       |
      | Gradle multi | test-delete-warm       |
      | Maven        | test-delete-referenced |
      | Gradle multi | test-delete-referenced |


  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-a-private-property
  Scenario Outline: Saved Kotlin Safe Delete verifies an unused private property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                  |
      | Maven        | property-no-use           |
      | Gradle multi | property-no-use           |
      | Maven        | test-delete-property-cold |
      | Gradle multi | test-delete-property-cold |
      | Maven        | test-delete-property-warm |
      | Gradle multi | test-delete-property-warm |
      | Maven        | property-division         |
      | Gradle multi | property-division         |
      | Maven        | property-zero-divisor     |
      | Gradle multi | property-zero-divisor     |
      | Maven        | property-comment          |
      | Gradle multi | property-comment          |
      | Maven        | property-string           |
      | Gradle multi | property-string           |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-recursive-calls
  Scenario Outline: Saved Kotlin Safe Delete verifies recursive calls
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                   |
      | Maven        | recursive                  |
      | Gradle multi | recursive                  |
      | Maven        | recursive with caller      |
      | Gradle multi | recursive with caller      |
      | Maven        | test-delete-recursive-cold |
      | Gradle multi | test-delete-recursive-cold |
      | Maven        | test-delete-recursive-warm |
      | Gradle multi | test-delete-recursive-warm |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-preserves-leading-comments
  Scenario Outline: Saved Kotlin Safe Delete handles leading comments and KDoc
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                 |
      | Maven        | leading comment          |
      | Gradle multi | leading comment          |
      | Maven        | leading KDoc             |
      | Gradle multi | leading KDoc             |
      | Maven        | external KDoc             |
      | Gradle multi | external KDoc             |
      | Maven        | annotated KDoc            |
      | Gradle multi | annotated KDoc            |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-extensions
  Scenario Outline: Saved Kotlin Safe Delete verifies private extensions
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer         |
      | Maven        | unused extension |
      | Gradle multi | unused extension |
      | Maven        | used extension   |
      | Gradle multi | used extension   |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-preserves-other-callable-references
  Scenario Outline: Saved Kotlin Safe Delete preserves other callable references
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                   |
      | Maven        | callable other overload    |
      | Gradle multi | callable other overload    |
      | Maven        | callable selected overload |
      | Gradle multi | callable selected overload |
      | Maven        | callable inside declaration |
      | Gradle multi | callable inside declaration |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-class-members
  Scenario Outline: Saved Kotlin Safe Delete verifies private class members
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer      |
      | Maven        | unused member |
      | Gradle multi | unused member |
      | Maven        | used member   |
      | Gradle multi | used member   |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-member-properties
  Scenario Outline: Saved Kotlin Safe Delete verifies private member properties
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer               |
      | Maven        | property-member         |
      | Gradle multi | property-member         |
      | Maven        | property-member-effect  |
      | Gradle multi | property-member-effect  |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-local-owner-neighbors
  Scenario Outline: Saved Kotlin Safe Delete verifies local owner neighbors
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer           |
      | Maven        | anonymous neighbor   |
      | Gradle multi | anonymous neighbor   |
      | Maven        | local class caller |
      | Gradle multi | local class caller |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-inner-members
  Scenario Outline: Saved Kotlin Safe Delete verifies private inner members
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer           |
      | Maven        | inner method   |
      | Gradle multi | inner method   |
      | Maven        | property-nested-companion |
      | Gradle multi | property-nested-companion |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-nested-members
  Scenario Outline: Saved Kotlin Safe Delete verifies private nested members
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer           |
      | Maven        | nested method   |
      | Gradle multi | nested method   |
      | Maven        | property-nested-object |
      | Gradle multi | property-nested-object |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-companion-members
  Scenario Outline: Saved Kotlin Safe Delete verifies private companion members
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer           |
      | Maven        | companion method   |
      | Gradle multi | companion method   |
      | Maven        | property-companion |
      | Gradle multi | property-companion |

  @REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-object-members
  Scenario Outline: Saved Kotlin Safe Delete verifies private object members
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reviews Safe Delete for a saved Kotlin private declaration with "<consumer>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer        |
      | Maven        | object method   |
      | Gradle multi | object method   |
      | Maven        | property-object |
      | Gradle multi | property-object |

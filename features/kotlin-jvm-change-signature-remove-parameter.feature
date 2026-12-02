@functional-requirement @partial
Feature: Remove an unused parameter from a saved private Kotlin function
  The daemon removes the selected unused parameter and its corresponding
  argument at each proven direct call. Retained arguments preserve their
  bindings and bytes, and discarded evaluation must be proven side-effect free.

  @REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-remove-int-parameter-preserves-retained-arguments
  Scenario Outline: Saved Kotlin remove Int parameter preserves retained arguments
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon removes a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case      |
      | Maven        | first     |
      | Gradle multi | second    |
      | Maven        | body-use  |
      | Gradle multi | effects   |
      | Maven        | reference |
      | Gradle multi | drift     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-test-remove-int-parameter-preserves-test-bindings
  Scenario Outline: Saved Kotlin TEST remove Int parameter preserves TEST bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon removes a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                 |
      | Maven        | test-remove-cold     |
      | Gradle multi | test-remove-cold     |
      | Maven        | test-remove-warm     |
      | Gradle multi | test-remove-warm     |
      | Maven        | test-remove-body-use |
      | Gradle multi | test-remove-effects  |

  @REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-remove-int-parameter-preserves-defaults
  Scenario Outline: Saved Kotlin remove Int parameter preserves defaults and nested calls
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon removes a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case          |
      | Maven        | expanded-main |
      | Gradle multi | expanded-main |

  @REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-test-remove-int-parameter-preserves-defaults
  Scenario Outline: Saved Kotlin TEST remove Int parameter preserves defaults and nested calls
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon removes a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                      |
      | Maven        | test-remove-expanded-cold |
      | Gradle multi | test-remove-expanded-cold |
      | Maven        | test-remove-expanded-warm |
      | Gradle multi | test-remove-expanded-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-remove-parameter-preserves-mixed-signatures
  Scenario Outline: Saved Kotlin removes an unused parameter from a mixed signature
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon removes a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                         |
      | Maven        | expanded-mixed-main          |
      | Gradle multi | expanded-mixed-main          |

  @REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-test-remove-parameter-preserves-mixed-signatures
  Scenario Outline: Saved Kotlin TEST removes an unused parameter from a mixed signature
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon removes a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                         |
      | Maven        | test-remove-expanded-mixed-cold |
      | Gradle multi | test-remove-expanded-mixed-cold |
      | Maven        | test-remove-expanded-mixed-warm |
      | Gradle multi | test-remove-expanded-mixed-warm |

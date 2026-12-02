@functional-requirement @partial
Feature: Widen a saved private Kotlin parameter from Int to Long
  The daemon proves the changed JVM descriptor and preserves the numeric
  behavior of existing direct callers. An Int-returning body checks the
  range of new Long inputs. A Long body keeps its existing Long arithmetic.

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-int-to-long-preserves-existing-results
  Scenario Outline: Saved Kotlin widen Int to Long preserves existing results
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case      |
      | Maven        | int-body  |
      | Gradle multi | long-body |
      | Maven        | reference |
      | Gradle multi | effects   |
      | Maven        | body      |
      | Gradle multi | drift     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-int-to-long-preserves-test-bindings
  Scenario Outline: Saved Kotlin TEST widen Int to Long preserves TEST bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                       |
      | Maven        | test-widen-int-body-cold   |
      | Gradle multi | test-widen-long-body-cold  |
      | Maven        | test-widen-int-body-warm   |
      | Gradle multi | test-widen-long-body-warm  |
      | Maven        | test-widen-body            |
      | Gradle multi | test-widen-effects         |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-multiple-arguments
  Scenario Outline: Saved Kotlin widen Int to Long preserves multiple arguments and literal defaults
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case               |
      | Maven        | expanded-int-body  |
      | Gradle multi | expanded-long-body |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-multiple-arguments
  Scenario Outline: Saved Kotlin TEST widen Int to Long preserves multiple arguments and literal defaults
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                              |
      | Maven        | test-widen-expanded-int-body-cold  |
      | Gradle multi | test-widen-expanded-long-body-cold |
      | Maven        | test-widen-expanded-int-body-warm  |
      | Gradle multi | test-widen-expanded-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-mixed-signatures
  Scenario Outline: Saved Kotlin widens one Int parameter in a mixed signature
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                           |
      | Maven        | mixed-int-body                 |
      | Gradle multi | mixed-long-body                |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-mixed-signatures
  Scenario Outline: Saved Kotlin TEST widens one Int parameter in a mixed signature
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                           |
      | Maven        | test-widen-mixed-int-body-cold |
      | Gradle multi | test-widen-mixed-long-body-cold |
      | Maven        | test-widen-mixed-int-body-warm |
      | Gradle multi | test-widen-mixed-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-block-bindings
  Scenario Outline: Saved Kotlin widens an Int parameter in a block body
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                           |
      | Maven        | block-int-body                 |
      | Gradle multi | block-long-body                |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-block-bindings
  Scenario Outline: Saved Kotlin TEST widens an Int parameter in a block body
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                           |
      | Maven        | test-widen-block-int-body-cold |
      | Gradle multi | test-widen-block-long-body-cold |
      | Maven        | test-widen-block-int-body-warm |
      | Gradle multi | test-widen-block-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-recursive-bindings
  Scenario Outline: Saved Kotlin widens an Int parameter in a recursive function
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                 |
      | Maven        | recursive-int-body                   |
      | Gradle multi | recursive-long-body                  |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-recursive-bindings
  Scenario Outline: Saved Kotlin TEST widens an Int parameter in a recursive function
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                 |
      | Maven        | test-widen-recursive-int-body-cold   |
      | Gradle multi | test-widen-recursive-long-body-cold  |
      | Maven        | test-widen-recursive-int-body-warm   |
      | Gradle multi | test-widen-recursive-long-body-warm  |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-calls-in-defaults
  Scenario Outline: Saved Kotlin widens an Int parameter supplied by a call in a default
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                         |
      | Maven        | default-call-int-body        |
      | Gradle multi | default-call-long-body       |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-calls-in-defaults
  Scenario Outline: Saved Kotlin TEST widens an Int parameter supplied by a call in a default
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                  |
      | Maven        | test-widen-default-call-int-body-cold |
      | Gradle multi | test-widen-default-call-long-body-cold |
      | Maven        | test-widen-default-call-int-body-warm |
      | Gradle multi | test-widen-default-call-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-primary-constructor-parameter
  Scenario Outline: Saved Kotlin widens an Int parameter on a primary constructor
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                      |
      | Maven        | constructor-int-body      |
      | Gradle multi | constructor-long-body     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-primary-constructor-parameter
  Scenario Outline: Saved Kotlin TEST widens an Int parameter on a primary constructor
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                 |
      | Maven        | test-widen-constructor-int-body-cold  |
      | Gradle multi | test-widen-constructor-long-body-cold |
      | Maven        | test-widen-constructor-int-body-warm  |
      | Gradle multi | test-widen-constructor-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-constructor-property-parameter
  Scenario Outline: Saved Kotlin widens an Int parameter that declares a constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                               |
      | Maven        | constructor-property-int-body      |
      | Gradle multi | constructor-property-long-body     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-constructor-property-parameter
  Scenario Outline: Saved Kotlin TEST widens an Int parameter that declares a constructor property
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                          |
      | Maven        | test-widen-constructor-property-int-body-cold  |
      | Gradle multi | test-widen-constructor-property-long-body-cold |
      | Maven        | test-widen-constructor-property-int-body-warm  |
      | Gradle multi | test-widen-constructor-property-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-constructor-compound-assignment
  Scenario Outline: Saved Kotlin widens a constructor property used in a compound assignment
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                        |
      | Maven        | constructor-property-compound-int-body      |
      | Gradle multi | constructor-property-compound-long-body     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-constructor-compound-assignment
  Scenario Outline: Saved Kotlin TEST widens a constructor property used in a compound assignment
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                   |
      | Maven        | test-widen-constructor-property-compound-int-body-cold |
      | Gradle multi | test-widen-constructor-property-compound-long-body-cold |
      | Maven        | test-widen-constructor-property-compound-int-body-warm |
      | Gradle multi | test-widen-constructor-property-compound-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-constructor-increment
  Scenario Outline: Saved Kotlin widens a constructor property used in an increment or decrement
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                         |
      | Maven        | constructor-property-increment-int-body      |
      | Gradle multi | constructor-property-increment-long-body     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-constructor-increment
  Scenario Outline: Saved Kotlin TEST widens a constructor property used in an increment or decrement
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                                     |
      | Maven        | test-widen-constructor-property-increment-int-body-cold  |
      | Gradle multi | test-widen-constructor-property-increment-long-body-cold |
      | Maven        | test-widen-constructor-property-increment-int-body-warm  |
      | Gradle multi | test-widen-constructor-property-increment-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-secondary-constructor
  Scenario Outline: Saved Kotlin widens a secondary constructor parameter and updates delegations
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                               |
      | Maven        | constructor-secondary-int-body      |
      | Gradle multi | constructor-secondary-long-body     |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-secondary-constructor
  Scenario Outline: Saved Kotlin TEST widens a secondary constructor parameter and updates delegations
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                          |
      | Maven        | test-widen-constructor-secondary-int-body-cold  |
      | Gradle multi | test-widen-constructor-secondary-long-body-cold |
      | Maven        | test-widen-constructor-secondary-int-body-warm  |
      | Gradle multi | test-widen-constructor-secondary-long-body-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-immediate-constructor-reference
  Scenario Outline: Saved Kotlin widens an immediately invoked constructor reference
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                            |
      | Maven        | constructor-reference-int-body |
      | Gradle multi | constructor-reference-long-body |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-immediate-constructor-reference
  Scenario Outline: Saved Kotlin TEST widens an immediately invoked constructor reference
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                             |
      | Maven        | test-widen-constructor-reference-int-body-cold   |
      | Gradle multi | test-widen-constructor-reference-long-body-cold  |
      | Maven        | test-widen-constructor-reference-int-body-warm   |
      | Gradle multi | test-widen-constructor-reference-long-body-warm  |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-java-constructions
  Scenario Outline: Saved Kotlin widens a constructor with Java callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "constructor-java-calls" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-java-boxed-constructions
  Scenario Outline: Saved Kotlin widens a constructor with boxed Java arguments
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "constructor-java-boxed-calls" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-java-construction-references
  Scenario Outline: Saved Kotlin widens a constructor with Java constructor references
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon widens a saved Kotlin integer parameter with "constructor-java-references" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

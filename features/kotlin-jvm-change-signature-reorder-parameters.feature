@functional-requirement @partial
Feature: Reorder saved private Kotlin Int parameters with exact call bindings
  The daemon reports the declaration order from a compiler-proven Kotlin cursor.
  Managed reorder preserves named argument bytes and the binding of pure
  positional arguments, signed decimal Int defaults and source evaluation order.
  Effectful expressions keep their source positions and receive parameter names.

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-reorder-int-parameters-preserves-argument-bindings
  Scenario Outline: Saved Kotlin reorder Int parameters preserves argument bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope    |
      | Maven        | pure     |
      | Gradle multi | pure     |
      | Maven        | effects  |
      | Gradle multi | effects  |
      | Maven        | drift    |
      | Gradle multi | drift    |
      | Maven        | defaults |
      | Gradle multi | defaults |
      | Maven        | delegated effects |
      | Gradle multi | delegated effects |
      | Maven        | reference |
      | Gradle multi | reference |
      | Maven        | rotation |
      | Gradle multi | rotation |

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-test-reorder-int-parameters-preserves-test-bindings
  Scenario Outline: Saved Kotlin TEST reorder Int parameters preserves TEST bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<scope>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | scope               |
      | Maven        | test-reorder-cold    |
      | Gradle multi | test-reorder-cold    |
      | Maven        | test-reorder-warm    |
      | Gradle multi | test-reorder-warm    |
      | Maven        | test-reorder-effects |
      | Gradle multi | test-reorder-effects |
      | Maven        | test-reorder-defaults-cold |
      | Gradle multi | test-reorder-defaults-cold |
      | Maven        | test-reorder-defaults-warm |
      | Gradle multi | test-reorder-defaults-warm |
      | Maven        | test-reorder-effects-warm |
      | Gradle multi | test-reorder-effects-warm |
      | Maven        | test-reorder-rotation-cold |
      | Gradle multi | test-reorder-rotation-cold |
      | Maven        | test-reorder-rotation-warm |
      | Gradle multi | test-reorder-rotation-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-reorder-with-default-expressions
  Scenario Outline: Saved Kotlin reorder preserves expression defaults
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                     |
      | Maven        | expression-defaults-main |
      | Gradle multi | expression-defaults-main |

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-test-reorder-with-default-expressions
  Scenario Outline: Saved Kotlin TEST reorder preserves expression defaults
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                                 |
      | Maven        | test-reorder-expression-defaults-cold |
      | Gradle multi | test-reorder-expression-defaults-cold |
      | Maven        | test-reorder-expression-defaults-warm |
      | Gradle multi | test-reorder-expression-defaults-warm |

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-reorder-mixed-parameter-types
  Scenario Outline: Saved Kotlin reorder preserves mixed parameter types
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case             |
      | Maven        | mixed-types-main |
      | Gradle multi | mixed-types-main |

  @REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-test-reorder-mixed-parameter-types
  Scenario Outline: Saved Kotlin TEST reorder preserves mixed parameter types
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon reads and reorders the saved Kotlin integer parameters with "<case>" evidence
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | case                         |
      | Maven        | test-reorder-mixed-types-cold |
      | Gradle multi | test-reorder-mixed-types-cold |
      | Maven        | test-reorder-mixed-types-warm |
      | Gradle multi | test-reorder-mixed-types-warm |

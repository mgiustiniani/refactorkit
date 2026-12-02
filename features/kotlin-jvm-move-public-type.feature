# language: en
Feature: Move a saved public Kotlin type

  @daemon-saved-type-move
  Scenario Outline: Saved daemon move verifies a public Kotlin type and its consumers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves a saved Kotlin class with "<references>" consumers
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | references                     |
      | Maven        | imported                       |
      | Gradle multi | imported                       |
      | Maven        | imported and package-qualified |
      | Gradle multi | imported and package-qualified |
      | Maven        | including the moved file and unused imports |
      | Gradle multi | including the moved file and unused imports |

  @daemon-saved-type-move
  Scenario Outline: Saved daemon move preserves bindings of Java static imports
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves a saved Kotlin class with "static Java imports" consumers
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @daemon-saved-type-move
  Scenario Outline: Saved daemon move verifies production dependency consumers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves a saved Kotlin class with "production dependency" consumers
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @daemon-saved-type-move
  Scenario Outline: Saved daemon move verifies upstream and downstream production bindings
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves a saved Kotlin class with "upstream and downstream production dependency" consumers
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @daemon-saved-type-move
  Scenario Outline: Saved daemon move verifies production and test bindings separately on <build>
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves a saved Kotlin class with "production and test dependency" consumers
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

  @daemon-saved-type-move
  Scenario Outline: Saved daemon move verifies production and test bindings with Kotlin friend access on <build>
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves a saved Kotlin class with "production and test dependency with Kotlin friend access" consumers
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

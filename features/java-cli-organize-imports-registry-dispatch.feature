@functional-requirement
Feature: Route Java organize imports through registered language authority

  @REQ-JAVA-CLI-ORGANIZE-IMPORTS-REGISTRY-DISPATCH-001#cli-single-file-organize-imports-preview-uses-the-registered-managed-capability
  @functional-requirement @implemented-and-validated
  Scenario: CLI single-file organize imports preview uses the registered managed capability
    Given the Java registry declares stable structural organize-imports authority
    And a temporary Maven project contains a Java source with an unused import
    When the public CLI previews organize-imports for that single source
    Then the organize-imports result previews the removal without writing source files

  @REQ-JAVA-CLI-ORGANIZE-IMPORTS-REGISTRY-DISPATCH-001#cli-organize-imports-keeps-multiple-selections-in-one-registered-plan
  @partial
  Scenario: CLI organize imports keeps multiple selections in one registered plan
    Given the Java registry declares stable structural organize-imports authority
    And a Maven project contains two Java sources with unused imports
    When the caller organizes both sources through the Java registry and public CLI
    Then one approved transaction changes both sources and rollback restores their original bytes

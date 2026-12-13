@functional-requirement
Feature: Route Java class rename through registered language authority

  @REQ-JAVA-CLI-REGISTRY-DISPATCH-001#cli-class-rename-preview-uses-the-registered-stable-managed-capability
  @functional-requirement @implemented-and-validated
  Scenario Outline: CLI class rename preview uses the registered stable managed capability
    Given the Java registry declares stable compiler-backed managed class rename authority
    And a temporary Maven project contains a class and same-package caller with "<binding>" binding quality
    When the public CLI previews that class rename
    Then the preview contains declaration caller and file path changes with "<expected evidence>" evidence without writing files

    Examples:
      | binding  | expected evidence |
      | clean    | JDT binding       |
      | missing  | lexical fallback  |

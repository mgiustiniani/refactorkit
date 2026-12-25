@functional-requirement
Feature: Route Java member rename through registered language authority

  @REQ-JAVA-CLI-MEMBER-REGISTRY-DISPATCH-001#cli-member-rename-preview-uses-the-registered-stable-managed-capability
  @functional-requirement @implemented-and-validated
  Scenario Outline: CLI member rename preview uses the registered stable managed capability
    Given the Java registry declares stable compiler-backed managed member rename authority
    And a temporary Maven project contains a "<target kind>" and caller with "<binding condition>" evidence
    When the public CLI previews member "<selector>" renamed to "<new name>"
    Then the preview includes member declaration and caller edits with "<expected evidence>" without writing source files

    Examples:
      | target kind  | binding condition | selector      | new name | expected evidence |
      | signed method | clean             | calculate(int)| compute  | JDT binding       |
      | field         | incomplete        | amount        | total    | lexical fallback  |

@functional-requirement
Feature: Route Java safe delete through registered language authority

  @REQ-JAVA-CLI-SAFE-DELETE-REGISTRY-DISPATCH-001#cli-safe-delete-preview-uses-the-registered-stable-managed-capability
  @functional-requirement @implemented-and-validated
  Scenario Outline: CLI safe delete preview uses the registered stable managed capability
    Given the Java registry declares stable compiler-backed managed safe delete authority
    And a temporary Maven project contains a "<reference state>" target type
    When the public CLI previews safe delete with force <force>
    Then the safe delete result is <status> with "<evidence>" evidence and no source writes

    Examples:
      | reference state | force | status   | evidence      |
      | unused          | false | PREVIEW  | JDT binding   |
      | referenced      | false | REFUSED  | structural   |
      | referenced      | true  | PREVIEW  | JDT binding   |

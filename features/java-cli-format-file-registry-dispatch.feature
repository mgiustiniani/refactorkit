@functional-requirement
Feature: Route Java format-file preview through registered language authority

  @REQ-JAVA-CLI-FORMAT-FILE-REGISTRY-DISPATCH-001#cli-format-file-preview-uses-the-registered-stable-managed-capability
  @functional-requirement @implemented-and-validated
  Scenario: CLI format-file preview uses the registered stable managed capability
    Given the Java registry declares stable structural format-file authority
    And a temporary Maven project contains a Java source selected for formatting
    When the public CLI previews format-file for that source
    Then the format-file result is a preview and leaves source bytes unchanged

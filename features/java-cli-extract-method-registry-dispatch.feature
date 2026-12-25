# language: en
@functional-requirement
Feature: Route Java extract method through registered language authority

  Integrated architecture and qualification status:
  docs/arc42/appendix-requirements.adoc#java-cli-extract-method-registry-dispatch-2026-12-13
  Authority boundary: this Story qualifies CLI preview dispatch and the review-only lexical result.

  @REQ-JAVA-CLI-EXTRACT-METHOD-REGISTRY-DISPATCH-001
  @REQ-JAVA-CLI-EXTRACT-METHOD-REGISTRY-DISPATCH-001#cli-extract-method-preview-uses-the-registered-stable-managed-capability
  @functional-requirement @implemented-and-validated
  Scenario: CLI extract method preview uses the registered stable managed capability
    Given the Java registry declares stable compiler-backed managed extract-method authority
    And a temporary Maven project contains a complete-line Java selection for extraction
    When the public CLI previews that extract method selection
    Then the preview contains the extracted helper and call without writing files
    And the registered lexical preview is computed once and cannot authorize managed Apply

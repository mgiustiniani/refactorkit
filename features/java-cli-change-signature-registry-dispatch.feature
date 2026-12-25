# language: en
@functional-requirement
Feature: Route Java CLI change-signature previews through registered language authority

  Integrated architecture and qualification status:
  docs/arc42/appendix-requirements.adoc#java-cli-change-signature-registry-dispatch-2026-12-13
  Authority boundary: this Story qualifies CLI preview dispatch and no-write behavior only.

  @REQ-JAVA-CLI-CHANGE-SIGNATURE-REGISTRY-DISPATCH-001
  @functional-requirement @implemented-and-validated
  Scenario Outline: CLI change-signature preview uses the matching registered stable managed capability
    Given the Java registry declares "<registryOperation>" as stable compiler-backed managed authority
    And a temporary Maven project contains binding-clean methods for change signature
    When the public CLI previews change-signature operation "<cliOperation>" with options "<options>" for "<symbol>"
    Then the preview for "<cliOperation>" contains "<expectedText>" without writing files

    Examples:
      | cliOperation          | registryOperation                  | symbol                    | options                                  | expectedText |
      | rename-parameter      | changeSignature.renameParameter    | com.acme.Calculator#sum    | --old-name first --new-name amount       | amount       |
      | change-parameter-type  | changeSignature.changeParameterType| com.acme.Calculator#sum    | --name first --type long                 | long first   |
      | add-parameter          | changeSignature.addParameter       | com.acme.Calculator#sum    | --type int --name offset --default 0     | int offset   |
      | reorder-parameters     | changeSignature.reorderParameters  | com.acme.Calculator#sum    | --order second,first                     | second, first|
      | remove-parameter       | changeSignature.removeParameter    | com.acme.Calculator#discard| --name unused                            | discard(int first) |

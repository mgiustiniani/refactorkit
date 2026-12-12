# language: en
@REQ-KOTLIN-JVM-JAVA-SIGNATURE-COMPAT-001
@REQ-KOTLIN-JVM-JAVA-SIGNATURE-COMPAT-001#legacy-java-symbol-add-parameter-requires-current-kotlin-authority
Feature: Preserve the qualified shared JVM add-parameter entry point

  Scenario: Legacy Java symbol add-parameter requires current Kotlin authority
    Given a saved Java and Kotlin workspace for shared signature review
    When legacy and cursor-only Kotlin signature requests are reviewed without current authority
    Then only the explicitly mixed Java-symbol request reaches the Kotlin authority guard and no files change
    And the default CLI regression selects this shared JVM compatibility scenario

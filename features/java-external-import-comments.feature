@functional-requirement @REQ-REFACTORKIT-JAVA-IMPORT-002
Feature: External Java imports preserve leading source comments
  Authority: this Story; architecture: docs/arc42/appendix-requirements.adoc.

  @partial @slice-java-import-comments-r001 @REQ-REFACTORKIT-JAVA-IMPORT-002#target-directory-import-preserves-leading-comments-through-managed-apply-and-rollback
  Scenario Outline: Target-directory import preserves leading comments through managed Apply and rollback
    Given a Maven Java MAIN target and unchanged source image are captured
    When the "<sourceShape>" external source is previewed; managed Apply and rollback run only when eligible
    Then comment-preservation discovery is accurate, emitted types retain source comments, and workspace bytes are safe

    Examples:
      | sourceShape                |
      | line-license-package       |
      | type-javadoc-package       |
      | line-license-default-package |
      | multiple-public-types      |
      | public-type-with-helper    |
      | ambiguous-comment-refused |

  @partial @slice-java-import-source-url-r001 @REQ-REFACTORKIT-JAVA-IMPORT-002#clipboard-source-url-json-null-and-invalid-types
  Scenario: Clipboard source URL JSON null and invalid types
    Given a Maven Java MAIN target and unchanged source image are captured
    When the clipboard import sourceUrl is tested for null and invalid values
    Then null is retained in provenance and invalid sourceUrl values are refused without writes

@functional-requirement @RPK-PKG-003 @REQ-JAVA-PACKAGE-MIGRATION-003
Feature: Direct Java package migration provider
  The bounded package migration is exposed as a typed Java operation, not as execution of an arbitrary recipe.
  Requirement source: docs/requirements/java-package-migration.md, RPK-PKG-003 and its user-authorized provider/API follow-up.

  @REQ-JAVA-PACKAGE-MIGRATION-003#direct-java-package-migration-is-managed-through-daemon-and-mcp
  Scenario: Direct Java package migration is managed through daemon and MCP
    Given an isolated two-module Java reactor for managed package-route qualification
    When daemon and MCP each preview apply and roll back the registered package move
    Then both surfaces preserve preview, exact package scope, generated sources, and rollback bytes
    And daemon and MCP advertise movePackage as stable and withhold arbitrary recipe execution

  @REQ-JAVA-PACKAGE-MIGRATION-003#move-package-preserves-unrelated-java-source-text
  Scenario: Move package preserves unrelated Java source text
    Given a Maven workspace has package references and unrelated occurrences of the same text
    When the daemon previews and applies its package migration
    Then the Java package move changes the owned code and only exact package or source-path literals
    And the package migration rollback restores all original paths and bytes

  @REQ-JAVA-PACKAGE-MIGRATION-003#move-package-preserves-qualified-value-bindings
  Scenario: Move package preserves qualified value bindings
    Given a saved Java reactor has both moved types and equally spelled qualified values
    When the managed package move is reviewed and applied to the unshadowed destination
    Then the moved Java references and unchanged value accesses preserve the executable result through rollback
    And a second package move whose destination captures a qualified reference is refused before any write

  @REQ-JAVA-PACKAGE-MIGRATION-003#java-moves-validate-the-destination-package-before-retaining-a-plan
  Scenario Outline: Java moves validate the destination package before retaining a plan
    Given a saved Java "<release>" destination fixture with "<layout>" declarations
    When the registered Java moves review the destination package "<destination>"
    Then destination admission returns "<outcome>" for the selected Java moves
    And the destination reviews have preserved the saved tree and its journal boundary

    Examples:
      | release | layout    | destination  | outcome       |
      | 17      | single    | class        | invalid       |
      | 17      | single    | valid.true   | invalid       |
      | 17      | single    | _            | invalid       |
      | 8       | single    | _            | eligible      |
      | 17      | single    | record.yield | eligible      |
      | 17      | duplicate | target       | type-conflict |

  @REQ-JAVA-PACKAGE-MIGRATION-003#move-package-preserves-named-module-directives
  Scenario Outline: Move Package preserves named module directives
    Given a saved Java module with "<layout>" exports, opens and a service
    When the SDK-bound package move reviews that named module
    Then the named module package review is "<result>"
    And the named module review preserves source and transaction boundaries

    Examples:
      | layout               | result              |
      | exclusive            | migrated            |
      | destination-occupied | visibility-conflict |
      | commented-export     | commented-name      |

  @REQ-JAVA-PACKAGE-MIGRATION-003#move-package-refuses-new-compiler-errors-in-named-modules
  Scenario Outline: Move Package refuses new compiler errors in named modules
    Given a saved named module package fixture with "<layout>"
    When the SDK-bound package move reviews destination "<destination>" in the named module
    Then the named module compiler admission is "<result>"
    And the named module review preserves source and transaction boundaries

    Examples:
      | layout              | destination       | result                      |
      | uses logging type   | java.util.logging | new descriptor error refused |
      | exports only        | java.util.logging | new source error refused     |
      | uses logging type   | sample.relocated  | clean preview                |
      | unchanged error     | sample.relocated  | existing error preserved     |

  @REQ-JAVA-PACKAGE-MIGRATION-003#cli-recipe-binds-named-package-move-to-the-project-sdk
  Scenario Outline: CLI recipe binds named package move to the project SDK
    Given a saved Java module for a package recipe with "<layout>"
    When the CLI reviews the named module package recipe with "<authority>" for "<destination>"
    Then the CLI named module package recipe has "<outcome>"
    And the named module review preserves source and transaction boundaries

    Examples:
      | layout               | authority          | destination        | outcome                   |
      | exclusive            | explicit SDK       | sample.relocated   | compiled and rolled back  |
      | exclusive            | missing SDK        | sample.relocated   | authority required        |
      | exclusive            | additional change  | sample.relocated   | composition refused       |
      | destination-occupied | explicit SDK       | sample.relocated   | visibility refused        |
      | uses logging type    | explicit SDK       | java.util.logging  | compiler error refused    |

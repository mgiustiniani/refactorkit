@functional-requirement @partial
Feature: Semantic query dispatch requires the exact declared operation
  Requirement: docs/requirements/language-adapter-query-capability.md
  Architecture: docs/arc42/04-solution-strategy.adoc

  @REQ-LANGUAGE-QUERY-CAPABILITY-001#document-symbol-routing-requires-its-distinct-operation-declaration
  Scenario: Document-symbol routing requires its distinct operation declaration
    Given the TypeScript semantic descriptor omits documentSymbols
    When I request document-symbol dispatch through the language registry
    Then the registry refuses the undeclared document-symbol query
    And the exact documentSymbols declaration admits only document-symbol queries

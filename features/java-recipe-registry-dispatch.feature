@functional-requirement @REQ-JAVA-RECIPE-REGISTRY-001
Feature: Route Java recipe previews through the language registry
  Recipes plan each source transformation against its staged snapshot.
  The resulting transaction retains evidence, target paths and review eligibility.
  Authority: this Story; architecture: docs/arc42/04-solution-strategy.adoc.

  @REQ-JAVA-RECIPE-REGISTRY-001#registered-java-steps-preserve-recipe-authority-and-effects
  Scenario Outline: Registered Java steps preserve recipe authority and effects
    Given a saved Java project for recipe registry case "<case>"
    When the Java recipe registry case is previewed and run
    Then the recipe registry case preserves its staged effects and managed boundary

    Examples:
      | case                 |
      | rename and format    |
      | package and imports  |
      | change signature     |
      | safe delete          |
      | safe delete advisory |
      | empty import cleanup |

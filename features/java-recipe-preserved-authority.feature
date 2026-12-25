@functional-requirement @REQ-JAVA-RECIPE-AUTHORITY-001
Feature: Keep operation authority when a Java recipe transforms a Maven project
  A recipe with one Maven transformation and summaries retains the exact child plan.
  Additional mutations that cannot preserve that authority are refused before writes.
  Authority: this Story; architecture: docs/arc42/appendix-requirements.adoc.

  @REQ-JAVA-RECIPE-AUTHORITY-001#maven-recipe-retains-the-child-plan-and-refuses-competing-edits
  Scenario Outline: Maven recipe retains the child plan and refuses competing edits
    Given a disposable Maven recipe reactor with an existing Java child
    When the Java recipe requests "<operation>" with "<otherStep>"
    Then the recipe has "<outcome>" consistent with the Maven child authority
    And the recipe leaves the expected disk and journal state for "<outcome>"

    Examples:
      | operation         | otherStep     | outcome |
      | createMavenModule | summary       | applied |
      | renameMavenModule | summary       | applied |
      | createMavenModule | format before | refused |
      | createMavenModule | format after  | refused |
      | renameMavenModule | format before | refused |
      | renameMavenModule | format after  | refused |

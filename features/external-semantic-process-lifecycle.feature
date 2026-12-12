@REQ-EXTERNAL-SEMANTIC-PROCESS-001
Feature: Managed semantic process lifecycle
  The process manager owns the processes it admits.
  Architectural context: docs/arc42/08-crosscutting-concepts.adoc.

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#close-waits-for-admitted-launch
  Scenario: Close waits for admitted launch
    Given a semantic process launch paused after its child starts
    When the process manager is closed during that admitted launch
    Then close reaps the admitted child and rejects subsequent launches
    And the fixture inputs remain unchanged and no managed process survives

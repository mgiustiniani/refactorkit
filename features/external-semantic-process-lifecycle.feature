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

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#mutated-environment-is-revalidated-before-launch
  Scenario Outline: Mutated environment is revalidated before launch
    Given a process specification with a mutable environment
    When its environment is changed to "<mutation>" before launch
    Then the environment is refused before the provider starts
    And the process manager retains no active child

    Examples:
      | mutation          |
      | secret-shaped key |
      | invalid key       |
      | oversized value   |
      | too many entries  |

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#environment-capture-is-detached
  Scenario: Environment capture is detached
    Given a process launch paused while capturing its environment
    When its source environment changes during the launch
    Then the provider sees only the validated captured environment
    And the process manager retains no active child

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#argument-provenance-matches-launched-vector
  Scenario: Argument provenance matches launched vector
    Given a process specification whose caller-owned arguments may change
    When the process is launched while those arguments change
    Then the recorded argument digest matches the vector received by the provider
    And the argument fixture leaves no managed process

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#arguments-are-validated-after-capture
  Scenario: Arguments are validated after capture
    Given a launch paused while capturing caller-owned arguments
    When an argument exceeds the limit during capture
    Then the captured argument vector is refused before the provider starts
    And the argument fixture leaves no managed process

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

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#temporary-lease-cleanup-preserves-external-links
  Scenario Outline: Temporary lease cleanup preserves external links
    Given a "<lease>" semantic image lease containing a link to a separate owned fixture
    When the semantic image lease is closed
    Then its temporary directory is removed without changing the linked fixture

    Examples:
      | lease  |
      | Kotlin static     |
      | Java static       |
      | Kotlin concurrent |
      | Java concurrent   |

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

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#failed-post-start-admission-reaps-child
  Scenario: Failed post-start admission reaps child
    Given a real semantic provider with a failing post-start identity read
    When process admission encounters that post-start failure
    Then the original failure is preserved and the child is terminated
    And the failed admission leaves no active process and preserves its input

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#missing-executable-after-start-reaps-child
  Scenario: Missing executable after start reaps child
    Given a provider whose verified executable disappears after launch
    When process admission checks the missing executable
    Then the missing executable failure is preserved and the child is terminated
    And the failed admission leaves no active process and preserves its input

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#failed-process-handle-cleanup-falls-back
  Scenario: Failed process handle cleanup falls back
    Given a real semantic provider with failing identity and process-handle reads
    When process admission encounters that post-start failure
    Then the original failure is preserved and the child is terminated
    And the failed admission leaves no active process and preserves its input

  @REQ-EXTERNAL-SEMANTIC-PROCESS-001#failed-managed-handle-cleanup-falls-back
  Scenario: Failed managed handle cleanup falls back
    Given a provider whose verified executable and process handle fail after launch
    When process admission checks the missing executable
    Then the missing executable failure is preserved and the child is terminated
    And the failed admission leaves no active process and preserves its input

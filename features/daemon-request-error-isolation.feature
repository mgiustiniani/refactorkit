@functional-requirement @partial @REQ-DAEMON-REQUEST-ISOLATION-001
Feature: Daemon request failures preserve session liveness
  The daemon returns an internal error for a non-fatal handler failure and keeps
  its single request worker available for the next request.

  @REQ-DAEMON-REQUEST-ISOLATION-001#non-fatal-handler-errors-receive-a-response-and-do-not-kill-the-daemon-worker
  Scenario: Non-fatal handler errors receive a response and do not kill the daemon worker
    Given a daemon request dispatcher raises an assertion error once
    When the failing request and a valid follow-up are submitted to one daemon scheduler
    Then the failing request receives a JSON-RPC internal error response
    And the follow-up receives a success response from the same scheduler

  @REQ-DAEMON-REQUEST-ISOLATION-001#snapshot-reads-overlap-and-drain-before-control
  Scenario: Snapshot reads overlap and drain before control
    Given a daemon scheduler with two snapshot reads and a control barrier
    When overlapping reads are followed by a control request
    Then the interactive read completes while the background read is active
    And the control request waits for the reads to finish

  @REQ-DAEMON-REQUEST-ISOLATION-001#parallel-java-signature-help-preserves-editor-authority
  Scenario: Parallel Java signature help preserves editor authority
    Given a Maven Java 21 daemon session and two captured documents
    When two signature reads pin the confirmed Java capture
    Then the prepared reads bind each cursor with the same authority
    And a changed capture goes through serial admission

  @REQ-DAEMON-REQUEST-ISOLATION-001#parallel-java-open-call-signature-help-preserves-editor-authority
  Scenario: Parallel Java open-call signature help preserves editor authority
    Given a Maven Java 21 daemon session and two captured documents with one open call
    When a complete and an open-call signature read pin the confirmed Java capture
    Then the prepared open-call reads bind each cursor with the same authority
    And a malformed open-call selector is rejected before parallel dispatch
    And a changed capture goes through serial admission

  @REQ-DAEMON-REQUEST-ISOLATION-001#parallel-saved-c-reads-preserve-snapshot-and-mutation-order
  Scenario Outline: Parallel saved C reads preserve snapshot and mutation order
    Given a daemon with a pinned saved C11 and C17 workspace
    When the first parallel C cursor read is held while a peer and Apply arrive
    Then the peer resolves the selected C binding while Apply waits
    And the held C cursor read is "<outcome>" before Apply can run

    Examples:
      | outcome    |
      | completed  |
      | cancelled  |
      | stale      |

  @REQ-DAEMON-REQUEST-ISOLATION-001#cancellation-cannot-overtake-a-committed-lifecycle
  Scenario Outline: Cancellation cannot overtake a committed lifecycle
    Given a daemon scheduler with a staged lifecycle operation
    When cancellation arrives "<phase>" the lifecycle commit
    Then cancellation and the lifecycle result agree on the committed state

    Examples:
      | phase  |
      | before |
      | after  |

  @REQ-DAEMON-REQUEST-ISOLATION-001#cancelled-typescript-start-does-not-publish-a-lease
  Scenario: Cancelled TypeScript start does not publish a lease
    Given a TypeScript daemon startup paused during its index projection
    When the opted-in startup is cancelled before its index is committed
    Then no TypeScript lease or index is published and a later start succeeds
    And the TypeScript workspace inputs remain unchanged

  @REQ-DAEMON-REQUEST-ISOLATION-001#accepted-cancellation-wins-before-the-query-response
  Scenario Outline: Accepted cancellation wins before the query response
    Given a daemon query can fail during "<stage>"
    When the client chooses "<decision>" while the failing query is active
    Then the query receives the "<outcome>" response exactly once
    And the follow-up receives a success response from the same scheduler

    Examples:
      | stage                | decision | outcome      |
      | parallel preparation | cancel   | cancellation |
      | parallel preparation | wait     | refusal      |
      | parallel execution   | cancel   | cancellation |
      | parallel execution   | wait     | refusal      |
      | serial execution     | cancel   | cancellation |
      | serial execution     | wait     | refusal      |

  @partial
  @REQ-DAEMON-REQUEST-ISOLATION-001#dependency-cycle-inspection-cancels-during-saved-capture
  Scenario Outline: Dependency cycle inspection cancels during saved capture
    Given an opened Maven reactor with a controlled dependency inspection
    When the dependency inspection is cancelled "<phase>"
    Then the cancelled inspection publishes no graph or workspace state and the same capture can be inspected again

    Examples:
      | phase                          |
      | before reading classpath input |
      | during classpath fingerprint   |

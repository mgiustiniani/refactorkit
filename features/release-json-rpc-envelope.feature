@operational-requirement @partial @REQ-C-RELEASE-EVIDENCE-001
Feature: Release JSON RPC response envelope evidence
  The existing C16/C17 public API gate requires a response to publish its result
  or its error, never both, with the required protocol and correlation fields.
  A successful null result and a null error correlation id remain explicit.
  Legacy nullable envelopes remain readable; outgoing envelopes are canonical.
  Native parser refusals and unexpected internal failures do not leak the input
  or implementation exception messages.
  Frame size is checked before decoding a request. Batches and other request validation remain outside this feature.

  @REQ-C-RELEASE-EVIDENCE-001#packaged-stdio-stays-clean-when-jvm-perfdata-is-locked
  Scenario Outline: Packaged stdio stays clean when JVM perfdata is locked
    Given the packaged "<surface>" launcher and a controlled JVM perfdata lock
    When the launcher answers its standard request
    Then stdout contains exactly its expected response and stderr retains the JVM warning
    And the launcher and its owned fixture are cleaned up

    Examples:
      | surface |
      | cli     |
      | daemon  |
      | mcp     |
      | lsp     |

  @REQ-C-RELEASE-EVIDENCE-001#release-json-rpc-producers-publish-one-outcome-and-required-null
  Scenario Outline: Release JSON RPC producers publish one outcome and required null
    Given a JSON RPC envelope producer uses "<producer>"
    When its response envelopes cross the selected serialization boundary
    Then every response publishes one outcome with exact payload and correlation
    And envelope qualification preserves owned inputs and closes its native processes

    Examples:
      | producer            |
      | library compact     |
      | library defaults    |
      | library omit nulls  |
      | legacy decode       |
      | daemon stdio        |
      | MCP stdio           |

  @REQ-C-RELEASE-EVIDENCE-001#native-ndjson-enforces-the-request-byte-ceiling
  Scenario Outline: Native NDJSON enforces the request byte ceiling
    Given a JSON RPC envelope producer uses "<producer>"
    When its native process receives NDJSON frames around the request byte ceiling
    Then replies admit the exact UTF-8 limit, reject oversized frames and recover at the next line
    And envelope qualification preserves owned inputs and closes its native processes

    Examples:
      | producer    |
      | daemon stdio |
      | MCP stdio    |

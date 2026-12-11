@REQ-EXTERNAL-LSP-BIDIRECTIONAL-001
Feature: External LSP client distinguishes server requests from responses
  Authority: this Story; architecture: docs/arc42/08-crosscutting-concepts.adoc.

  Scenario Outline: Server requests cannot impersonate a pending client response
    Given a source-only external language server session with a saved document
    When the server sends an unsupported request with "<id>" before its response
    Then the client refuses the server request and receives both correlated responses
    And the external session preserves saved source bytes

    Examples:
      | id             |
      | matching number|
      | unicode string |

  Scenario Outline: Invalid server frames retire the external session
    Given a source-only external language server session with a saved document
    When the server sends "<frame>" for a pending request
    Then the external client reports a protocol failure and terminates the provider
    And the external session preserves saved source bytes

    Examples:
      | frame                          |
      | invalid server request ID      |
      | oversized server request ID    |
      | conflicting response fields    |

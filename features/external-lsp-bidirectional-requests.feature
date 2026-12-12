@REQ-EXTERNAL-LSP-BIDIRECTIONAL-001
Feature: External LSP client distinguishes server requests from responses
  Authority: this Story; architecture: docs/arc42/08-crosscutting-concepts.adoc.

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#definition-locationlink-selects-the-proven-target
  Scenario Outline: Definition LocationLink selects the proven target
    Given a source-only external language server session with a saved document
    When the server returns a definition link with "<shape>"
    Then the external definition result has "<outcome>"
    And the external session preserves saved source bytes

    Examples:
      | shape                    | outcome                |
      | contained selection      | exact symbol selection |
      | missing selection        | legacy target range    |
      | selection outside target | no symbol              |
      | reversed selection       | no symbol              |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#definition-reuses-only-a-unique-exact-indexed-symbol
  Scenario Outline: Definition reuses only a unique exact indexed symbol
    Given a source-only external language server session with a saved document
    When the server resolves a definition against "<index>"
    Then the indexed definition has "<outcome>"
    And the external session preserves saved source bytes

    Examples:
      | index                           | outcome                    |
      | one exact symbol                | selected indexed symbol    |
      | one enclosing symbol            | unclassified local target  |
      | two exact symbols               | unclassified local target  |
      | partially overlapping symbol    | unclassified local target  |
      | same filename outside workspace | unclassified foreign target |
      | target changed then restored    | unclassified then restored |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#definition-does-not-infer-uniqueness-from-a-truncated-index
  Scenario Outline: Definition does not infer uniqueness from a truncated index
    Given a source-only external language server session with a saved document
    When the server resolves a definition after "<projection>"
    Then the indexed definition has "<outcome>"
    And the external session preserves saved source bytes

    Examples:
      | projection            | outcome                   |
      | complete single match | selected indexed symbol   |
      | truncated two matches | unclassified local target |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#references-refuse-an-index-whose-open-documents-changed
  Scenario Outline: References refuse an index whose open documents changed
    Given a source-only external language server session with a saved document
    When references are requested after the indexed documents are "<state>"
    Then the indexed reference query is "<outcome>"
    And the external server session is closed without changing the saved document

    Examples:
      | state             | outcome          |
      | unchanged         | available        |
      | changed           | stale            |
      | changed and reset | available        |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#references-refuse-changes-to-other-open-documents
  Scenario Outline: References refuse changes to other open documents
    Given a source-only external language server session with a saved document
    When references are requested after the indexed documents are "<state>"
    Then the indexed reference query is "stale"
    And the external server session is closed without changing the saved document

    Examples:
      | state         |
      | peer added    |
      | peer changed  |
      | peer closed   |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-refuses-open-document-snapshot-mismatch
  Scenario Outline: Symbol index refuses open document snapshot mismatch
    Given a source-only external language server session with a saved document
    When the server indexes a saved snapshot after its document was changed using "<mode>"
    Then the mismatched snapshot index is refused without querying the server
    And the external server session is closed without changing the saved document

    Examples:
      | mode               |
      | legacy index       |
      | bounded projection |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-preflights-all-snapshot-documents
  Scenario Outline: Symbol index preflights all snapshot documents
    Given a source-only external language server session with a saved document
    When the server indexes two saved documents with the later document changed using "<mode>"
    Then the mismatched snapshot index is refused without querying the server
    And the external server session is closed without changing the saved document

    Examples:
      | mode               |
      | legacy index       |
      | bounded projection |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-requires-workspace-and-open-document-authority
  Scenario Outline: Symbol index requires workspace and open document authority
    Given a source-only external language server session with a saved document
    When the server indexes "<view>" using "<mode>"
    Then the index authority result is "<outcome>"
    And the external server session is closed without changing the saved document

    Examples:
      | view              | mode               | outcome            |
      | foreign workspace | legacy index       | workspace refused  |
      | foreign workspace | bounded projection | workspace refused  |
      | untracked peer    | legacy index       | document refused   |
      | untracked peer    | bounded projection | document refused   |
      | tracked peer      | legacy index       | available          |
      | tracked peer      | bounded projection | available          |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-handles-equivalent-open-document-paths
  Scenario Outline: Symbol index handles equivalent open document paths
    Given a source-only external language server session with a saved document
    When the server indexes "<paths>" using "<mode>"
    Then the equivalent path result is "<outcome>"
    And the external server session is closed without changing the saved document

    Examples:
      | paths             | mode               | outcome           |
      | one absolute path | legacy index       | one open          |
      | one absolute path | bounded projection | one open          |
      | duplicate paths   | legacy index       | duplicate refused |
      | duplicate paths   | bounded projection | duplicate refused |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-rejects-cross-language-drift-and-snapshot-aliases
  Scenario Outline: Symbol index rejects cross language drift and snapshot aliases
    Given a source-only external language server session with a saved document
    When the server indexes "<view>" using "<mode>"
    Then the index authority result is "document refused"
    And the external server session is closed without changing the saved document

    Examples:
      | view                 | mode               |
      | changed tracked peer | legacy index       |
      | changed tracked peer | bounded projection |
      | aliased snapshot     | legacy index       |
      | aliased snapshot     | bounded projection |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#direct-root-symbol-index-requires-workspace-and-open-document-authority
  Scenario Outline: Direct root symbol index requires workspace and open document authority
    Given a direct-root external language server session with a saved document
    When the server indexes "<view>" using "<mode>"
    Then the index authority result is "<outcome>"
    And the external server session is closed without changing the saved document

    Examples:
      | view              | mode               | outcome           |
      | foreign workspace | legacy index       | workspace refused |
      | foreign workspace | bounded projection | workspace refused |
      | untracked peer    | legacy index       | document refused  |
      | untracked peer    | bounded projection | document refused  |
      | tracked peer      | legacy index       | available         |
      | tracked peer      | bounded projection | available         |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-requires-the-session-snapshot
  Scenario Outline: Symbol index requires the session snapshot
    Given a source-only external language server session with a second unopened source
    When the server indexes "<view>" against its original session using "<mode>"
    Then the session snapshot result is "<outcome>"
    And the external server session is closed without changing the saved document

    Examples:
      | view              | mode               | outcome  |
      | unchanged         | legacy index       | available |
      | unchanged         | bounded projection | available |
      | changed unopened  | legacy index       | refused   |
      | changed unopened  | bounded projection | refused   |
      | added unopened    | legacy index       | refused   |
      | added unopened    | bounded projection | refused   |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-rejects-stale-mutable-and-model-snapshots
  Scenario Outline: Symbol index rejects stale mutable and model snapshots
    Given a source-only external language server session with a second unopened source
    When the server indexes "<view>" against its original session using "<mode>"
    Then the session snapshot result is "refused"
    And the external server session is closed without changing the saved document

    Examples:
      | view            | mode               |
      | mutated list    | legacy index       |
      | mutated list    | bounded projection |
      | changed model   | legacy index       |
      | changed model   | bounded projection |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#session-start-refuses-a-stale-snapshot-identity
  Scenario: Session start refuses a stale snapshot identity
    Given a source-only external language server session with a second unopened source
    When the session is stopped and the snapshot source list changes
    Then a new source-only session refuses stale snapshot identity
    And the external server session is closed without changing the saved document

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#typescript-index-reuses-the-session-model-evidence
  Scenario: TypeScript index reuses the session model evidence
    Given a real TypeScript semantic session with a saved symbol
    When the saved TypeScript symbol projection is requested after session start
    Then the provider returns the saved symbol using its original model evidence

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#typescript-index-refuses-mutated-snapshot-sources
  Scenario: TypeScript index refuses mutated snapshot sources
    Given a real TypeScript semantic session with a saved symbol
    When the saved TypeScript snapshot sources change without renewing their hash
    Then the TypeScript symbol projection refuses the stale session snapshot

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#symbol-index-rejects-a-temporarily-mutated-source-list
  Scenario Outline: Symbol index rejects a temporarily mutated source list
    Given a source-only external language server session with a second unopened source
    When the snapshot source list changes temporarily during indexing using "<mode>"
    Then the session snapshot result is "refused"
    And the external server session is closed without changing the saved document

    Examples:
      | mode               |
      | legacy index       |
      | bounded projection |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#session-start-rejects-a-temporarily-mutated-source-list
  Scenario: Session start rejects a temporarily mutated source list
    Given a source-only external language server session with a second unopened source
    When the session is stopped and the snapshot source list changes temporarily during startup
    Then a new source-only session refuses stale snapshot identity
    And the external server session is closed without changing the saved document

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

  Scenario: Concurrent TypeScript overlay reads keep captured document authority
    Given a real TypeScript language server and two distinct captured overlays
    When two callers repeatedly request hover for those overlays concurrently
    Then each hover reflects its own overlay and saved source bytes remain unchanged

  Scenario: Stopping an external session interrupts an active request
    Given a source-only external language server session with a saved document
    When the server stalls an active query and the session is stopped
    Then the query ends and the provider terminates within the bounded stop interval
    And the external session preserves saved source bytes

  Scenario: Cancelled overlay queries do not wait for an active overlay
    Given a source-only external language server session with a saved document
    When a second overlay query is cancelled while the first awaits the server
    Then the cancelled query returns without opening its document before the first finishes
    And the external session preserves saved source bytes

  Scenario: Overlay queue timeout does not open a stale document
    Given a source-only external language server session with a saved document
    When a second overlay query reaches its timeout while the first awaits the server
    Then the timed out query returns without opening its document before the first finishes
    And the external session preserves saved source bytes

  Scenario: Stopping an active overlay preserves the session closure reason
    Given a source-only external language server session with a saved document
    When the server stalls an overlay hover and the session is stopped
    Then the overlay query reports session closure and the provider terminates promptly
    And the external session preserves saved source bytes

  Scenario Outline: Overlay admission remains bounded behind a saved semantic query
    Given a source-only external language server session with a saved document
    When an overlay query is "<action>" behind a saved semantic query awaiting the server
    Then the overlay is refused before the saved query finishes without opening its document
    And the external session preserves saved source bytes

    Examples:
      | action    |
      | cancelled |
      | timed out |

  Scenario Outline: Overlay analysis shares its budget with session admission
    Given a source-only external language server session with a saved document
    When the "<query>" overlay spends part of its budget waiting for a saved query
    Then the remaining budget bounds the provider request and reports a timeout
    And the external session preserves saved source bytes

    Examples:
      | query            |
      | hover            |
      | completion       |
      | signature help   |
      | document symbols |

  Scenario Outline: Queued LSP requests return their own admission outcome
    Given a source-only external language server session with a saved document
    When an ordinary LSP query is "<action>" while an overlay query holds the session
    Then the queued query reports its own outcome without changing the active overlay
    And the external session preserves saved source bytes

    Examples:
      | action    |
      | cancelled |
      | timed out |
      | released  |

  Scenario Outline: Saved symbol projection includes session admission in its budget
    Given a source-only external language server session with a saved document
    When the saved symbol projection is "<action>" while an overlay query holds the session
    Then the saved projection respects its budget without changing the active overlay
    And the external session preserves saved source bytes

    Examples:
      | action    |
      | timed out |
      | released  |

  Scenario Outline: Saved symbol projection can be cancelled without publishing an index
    Given a source-only external language server session with a saved document
    When the saved symbol projection is cancelled "<phase>"
    Then cancellation refuses the projection with the correct session outcome
    And the external session preserves saved source bytes

    Examples:
      | phase        |
      | before queue |
      | in queue     |
      | in flight    |

  Scenario: TypeScript client propagates cancellation to saved symbol projection
    Given a real TypeScript semantic session with a saved symbol
    When cancellation is observed at the provider boundary
    Then TypeScript refuses the projection and the saved symbol remains available

  Scenario: TypeScript checks cancellation before publishing saved symbols
    Given a real TypeScript semantic session with a saved symbol
    When cancellation is observed after the provider result
    Then TypeScript refuses publication of the saved symbol index

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#blocked-request-write-respects-timeout-and-cancellation
  Scenario Outline: Blocked request write respects timeout and cancellation
    Given a source-only external language server session with a saved document
    When the server stops reading during a large request that is "<action>"
    Then the request reports "<refusal>" and the provider exits without publishing a response
    And the external session can restart after the interrupted write
    And the external session preserves saved source bytes

    Examples:
      | action    | refusal                   |
      | timed out | semantic.requestTimeout   |
      | cancelled | semantic.requestCancelled |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#blocked-document-notification-retires-session
  Scenario Outline: Blocked document notification retires session
    Given a source-only external language server session with a bounded document notification
    When the server stops reading during a large document "<operation>"
    Then the document notification is refused and the provider exits
    And the external session can restart after the interrupted write
    And the external session preserves saved source bytes

    Examples:
      | operation |
      | open      |
      | change    |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#overlay-synchronization-observes-query-budget-and-cancellation
  Scenario Outline: Overlay synchronization observes query budget and cancellation
    Given a source-only external language server session with a saved document
    When the "<query>" overlay is "<action>" while document synchronization is blocked
    Then the overlay promptly refuses with "<refusal>" and retires the provider
    And the external session can restart after the interrupted write
    And the external session preserves saved source bytes

    Examples:
      | query            | action    | refusal                   |
      | hover            | timed out | semantic.requestTimeout   |
      | completion       | cancelled | semantic.requestCancelled |
      | signature help   | timed out | semantic.requestTimeout   |
      | document symbols | cancelled | semantic.requestCancelled |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#cancellation-does-not-wait-for-a-blocked-server-reply
  Scenario: Cancellation does not wait for a blocked server reply
    Given a source-only external language server session with a saved document
    When cancellation arrives while a server reply blocks the output pipe
    Then the request reports "semantic.requestCancelled" and the provider exits without publishing a response
    And the external session can restart after the interrupted write
    And the external session preserves saved source bytes

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#blocked-generic-notification-retires-session
  Scenario Outline: Blocked generic notification retires session
    Given a source-only external language server session with a bounded document notification
    When a generic notification is blocked and the session is "<action>"
    Then the generic notification ends with "<failure>" and the provider exits
    And a restarted session completes the graceful shutdown request
    And the external session preserves saved source bytes

    Examples:
      | action    | failure                 |
      | timed out | semantic.requestTimeout |
      | stopped   | semantic.sessionClosed  |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#blocked-public-cancellation-retires-its-session
  Scenario Outline: Blocked public cancellation retires its session
    Given a source-only external language server session with a bounded document notification
    When a public cancellation notification is blocked with "<state>"
    Then the blocked public cancellation retires its provider without a result
    And a restarted session accepts a concurrent public cancellation
    And a delayed old cancellation cannot retire a restarted session
    And the external session preserves saved source bytes

    Examples:
      | state          |
      | no request     |
      | active request |

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#stop-does-not-release-an-incomplete-cancellation
  Scenario: Stop does not release an incomplete cancellation
    Given a source-only external language server session with a bounded document notification
    When stop invalidates a session while its public cancellation frame is blocked
    Then the old provider cannot receive that cancellation after its caller returns
    And a restarted session accepts a concurrent public cancellation
    And the external session preserves saved source bytes

  @REQ-EXTERNAL-LSP-BIDIRECTIONAL-001#concurrent-close-does-not-release-an-incomplete-cancellation
  Scenario: Concurrent close does not release an incomplete cancellation
    Given a source-only external language server session with a bounded document notification
    When a provider close is paused before termination during a blocked public cancellation
    Then the old provider cannot receive that cancellation after its caller returns
    And a restarted session accepts a concurrent public cancellation
    And the external session preserves saved source bytes

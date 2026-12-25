Feature: Saved snapshot symbol queries preserve language authority
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: Daemon and MCP preserve snapshot symbol query authority
    Given a saved Java project and an unstarted TypeScript provider
    When daemon and MCP search and navigate symbols by ID in their saved snapshots
    Then each protocol preserves its Java results and refuses the unstarted provider

  @partial @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#java-references-do-not-claim-completeness-without-a-source-target
  Scenario Outline: Java references do not claim completeness without a source target
    Given a saved Java file contains a local, an external method, and workspace methods
    When the daemon requests references at the "<selection>" Java cursor
    Then reference completeness is "<completeness>" and the bound workspace control remains exact

    Examples:
      | selection         | completeness |
      | local declaration | partial      |
      | local read        | partial      |
      | external method   | partial      |
      | whitespace        | partial      |
      | unused method     | semantic     |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: CLI and LSP navigate their own Java snapshot authority
    Given a Java method has one saved caller and one unsaved editor caller
    When CLI references and LSP navigation select the same signed Java method
    Then CLI reports saved references and LSP reports exact editor ranges without writing sources

  @partial @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#lsp-java-references-follow-the-selected-compiler-binding
  Scenario Outline: LSP Java references follow the selected compiler binding
    Given a Java editor type use shares its spelling with local variables and another type
    When LSP requests Java references with declaration "<declaration>"
    Then only the bound import and current editor type use are returned with the requested declaration

    Examples:
      | declaration |
      | excluded    |
      | included    |

  @partial @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#lsp-does-not-route-non-java-cursors-to-java-symbols
  Scenario Outline: LSP does not route non Java cursors to Java symbols
    Given a dirty "<language>" editor identifier and a Java class share the same spelling
    When LSP resolves and renames the editor identifier
    Then LSP refuses Java routing and preserves Java navigation and source bytes

    Examples:
      | language   |
      | typescript |
      | javascript |

  @partial @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#lsp-refuses-java-cursors-without-a-proven-binding
  Scenario Outline: LSP refuses Java cursors without a proven binding
    Given a Java cursor has an "<problem>" and a same-named class exists
    When LSP requests navigation and rename at the unproven Java cursor
    Then LSP refuses that cursor and preserves a separately bound Java control

    Examples:
      | problem           |
      | missing import    |
      | ambiguous imports |

  @partial @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#lsp-symbol-code-actions-require-compiler-bindings
  Scenario Outline: LSP symbol code actions require compiler bindings
    Given a Java cursor has an "<problem>" and a same-named class exists
    When LSP requests code actions at the unproven Java cursor
    Then only file-scoped actions remain while a bound control offers symbol actions

    Examples:
      | problem           |
      | missing import    |
      | ambiguous imports |

  @partial @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#strict-compiler-cursor-selection-rejects-recovered-or-ambiguous-bindings
  Scenario Outline: Strict compiler cursor selection rejects recovered or ambiguous bindings
    Given real JDT cursor evidence with the controlled "<case>" condition
    When the registry selects the strict compiler cursor provider
    Then strict selection admits only clean unique evidence and preserves the legacy query

    Examples:
      | case                  |
      | clean reference       |
      | recovered declaration |
      | recovered target      |
      | recovered reference   |
      | duplicate target      |
      | duplicate cursor      |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: Registry admits reads only when the adapter advertises the operation
    Given a registered Java adapter with independently declared read capabilities
    When the registry is asked for definition and reference providers
    Then each read is available only when its advertised capability permits it

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: Lexical snapshot indices retain their declared evidence
    Given a registered Java adapter with a saved lexical symbol index
    When a consumer requests the lexical index through the language registry
    Then the returned index preserves Java declarations and refuses unqualified capabilities

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: Daemon refresh retains lexical index authority across saved changes
    Given a saved Java declaration is indexed by the daemon
    When the saved declaration changes and the workspace is refreshed
    Then the index replaces its declaration and rejects the previous snapshot

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#snapshot-symbol-search-respects-provider-capability-and-evidence
  Scenario: Snapshot symbol search respects provider capability and evidence
    Given Java and TypeScript declare their snapshot symbol search capabilities
    When the registry selects the saved symbol search provider
    Then unavailable or unsupported search capabilities are refused

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: Admitted symbol providers cannot perform a different operation
    Given a Java snapshot and a registry with separately admitted symbol reads
    When each admitted provider receives a different symbol operation
    Then it refuses the mismatched call and its declared operation remains available

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#typescript-snapshot-queries-reject-stale-and-foreign-authority
  Scenario Outline: TypeScript snapshot queries reject stale and foreign authority
    Given a real "<language>" semantic session with a saved symbol and reference
    When snapshot queries use changed content or a different workspace with the same hash
    Then the provider refuses every query and continues to resolve the original snapshot

    Examples:
      | language   |
      | typescript |
      | javascript |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario Outline: TypeScript restart preserves workspace authority after a crash
    Given a real "<language>" semantic session with a saved symbol and reference
    When the provider crashes and restart receives a different workspace with the same hash
    Then restart refuses the foreign workspace and recovers the original session

    Examples:
      | language   |
      | typescript |
      | javascript |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario Outline: Registry proposal authority cannot authorize managed writes
    Given a real "<language>" semantic session with a saved symbol and reference
    When the registry previews and attempts to apply a proposal-only rename
    Then the proposal remains reviewable and managed apply refuses without writing

    Examples:
      | language   |
      | typescript |
      | javascript |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario Outline: Registry refuses mutation without declared authority
    Given a real "<language>" semantic session with a saved symbol and reference
    When the registry receives a rename with no declared mutation authority
    Then it refuses before invoking the provider and preserves saved bytes

    Examples:
      | language   |
      | typescript |
      | javascript |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  Scenario: Registry preserves a Java planner's typed refusal
    Given a saved Java source and its registered JDT adapter
    When inline variable is requested without a selected Java file
    Then the registry preserves the planner refusal and saved bytes

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#registry-refuses-unbound-refactoring-previews
  Scenario Outline: Registry refuses unbound refactoring previews
    Given a registered refactoring provider returns a "<result>" plan
    When the registry checks the provider plan against the request
    Then only the matching preview or original refusal is returned without workspace writes

    Examples:
      | result              |
      | matching managed    |
      | stale managed       |
      | different operation |
      | already applied     |
      | stale proposal      |
      | provider refusal    |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#registry-freezes-adapter-capability-declarations
  Scenario Outline: Registry freezes adapter capability declarations
    Given a registry is constructed from mutable adapter declarations
    When the caller mutates "<declaration>" after construction
    Then the registry retains its admitted capability and routing authority

    Examples:
      | declaration               |
      | input capabilities        |
      | exposed capabilities      |
      | input extensions          |
      | exposed extensions        |
      | capability extensions     |
      | diagnostic snapshot modes |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#ordinary-java-local-references-use-compiler-bindings
  Scenario Outline: Ordinary Java local references use compiler bindings
    Given an SDK-bound Java project with a local variable and same-named decoys
    When the client requests ordinary local references from the "<cursor>" in the "<authority>" view
    Then only the bound local occurrences are returned and inputs remain unchanged

    Examples:
      | cursor      | authority |
      | declaration | saved     |
      | read        | saved     |
      | write       | saved     |
      | declaration | overlay   |
      | read        | overlay   |
      | write       | overlay   |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#registry-scopes-typed-semantic-queries-to-declared-capabilities
  Scenario: Registry scopes typed semantic queries to declared capabilities
    Given a registry contains typed query providers with distinct declarations
    When a caller selects a semantic query route and attempts an unrelated operation
    Then the registry admits only declared evidence and preserves provider authority and workspace bytes

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#registry-does-not-publish-a-cancelled-semantic-result
  Scenario Outline: Registry does not publish a cancelled semantic result
    Given a registry contains typed query providers with distinct declarations
    When the typed semantic request is cancelled "<phase>"
    Then cancellation preserves the expected refusal and the provider session and workspace

    Examples:
      | phase                     |
      | before dispatch           |
      | after provider result     |
      | after provider refusal    |

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#mcp-context-and-symbol-resource-use-saved-snapshot
  Scenario: MCP context and symbol resource use saved snapshot
    Given an MCP snapshot with a Java class and a saved caller
    When the saved caller changes after that snapshot
    Then the symbol resource and context bundle retain the captured definition and reference
    And the bundle and build resources use the scanned descriptors and standalone Java SDK authority
    And MCP reports an unknown symbol while preserving the changed source

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#java-top-level-declarations-preserve-file-mutation-authority
  Scenario: Java top level declarations preserve file mutation authority
    Given a saved Java workspace has compact declarations and types sharing a source file
    When the Java registry supplies declaration symbols and previews the selected types
    Then the index keeps exact top level locations and file operations refuse the shared source
    And the compiler bound rename of the secondary type keeps its file and rolls back exactly

  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001
  @REQ-SEMANTIC-SNAPSHOT-SYMBOLS-001#java-package-tokens-anchor-declarations-and-class-moves
  Scenario: Java package tokens anchor declarations and class moves
    Given saved Java package headers include comment decoys and a comment within a qualified name
    When the Java registry indexes those declarations and previews a class move
    Then package symbols and replacement ranges follow the declared tokens and preserve comments
    And the managed class move compiles with preserved line endings and rolls back exactly

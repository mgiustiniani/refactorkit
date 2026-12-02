# language: en
Business Need: Move one compiler-proven public top-level Kotlin function as moveDeclaration
  As a maintainer of a Kotlin JVM workspace
  I need RefactorKit to extend moveDeclaration by one bounded whole-file top-level-function shape
  So that a compiler-proven public top-level function moves safely with preview, apply, and rollback

  This executable backlog covers REQ-KOTLIN-MOVE-FUNCTION-001 acceptance criteria AC-FUNCTION-001
  through AC-FUNCTION-006. The managed editor route also verifies direct Java calls, supported
  static method references, Kotlin callable references, fully qualified Kotlin calls, and imports
  inserted for same-package callers and wildcard consumers. The standalone planner does not qualify callable references. Neither path qualifies
  general function relocation, aliased callable imports, overload families, source-file facade
  renaming, multifile facades, JvmName facades, extension, suspend or default functions, member extraction, or
  arbitrary declaration splitting. Plugin-dependent and Xplugin shapes are out of scope: the production
  planner has no Xplugin path, so a plugin-dependent top-level function is refused with the stable
  typed code kotlin.moveFunctionShapeUnsupported.

  Declared status: production implementation exists on main, and a genuine executable tests-only RED
  exists: a compiler-proven package declaration carrying a trailing comment was refused with
  kotlin.movePackageDeclarationInvalid, REFUSED not PREVIEW, before the production fix. The fix
  preserves the trailing comment byte for byte. Local Linux source-built Cucumber GREEN now exists
  (38 scenarios and 144 expanded steps: AC-FUNCTION-001..006, the trailing-comment refinement, the
  approved-change-001..006 scenarios covering filename-casing independence, implicit-outbound-rebinding
  refusal, convention-call refusal, typealias-bound and Maven -Xplugin refusal, and nested and excessive
  typealias-depth refusal, plus the restored post-image attestation scenario). Promotion to @implemented-and-validated is now granted by the independent requirements-quality-reviewer PASS at candidate 141e6d1 under approved-change-007, so every scenario is now tagged @implemented-and-validated (feature-level inheritance). Packaged and four-platform qualification remains deferred to K5 band close per approved-change-007.

  Refusal codes in the scenarios are the actual production codes observed by the Cucumber glue, not
  invented granular codes. The source of truth matches executable reality (anti-fake).

  # AC-FUNCTION-001
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: A compiler-proven public top-level function moves as moveDeclaration
    Given the selected declaration is one compiler-proven public top-level Kotlin function "fixture.pricing.computeInvoiceTotal" with explicit or implicit PUBLIC visibility
    And the compiler-proven source file is present in the snapshot
    And the snapshot carries a hash attestation and the compiler-proven source file is present
    And the source file contains the selected function and only compiler-proven private top-level helper declarations
    And the destination package "fixture.accounting" has no same-name top-level function family
    And the caller explicitly accepts unknown external-consumer risk
    And an in-workspace consumer has exactly one compiler-proven unaliased explicit import of the source callable FQN "fixture.pricing.computeInvoiceTotal"
    When moveDeclaration previews the selection
    Then the result is a SEMANTIC_PREVIEW with exact new facade callable identity "fixture.accounting.computeInvoiceTotal"
    And the preview edits only the package declaration, the exact consumer import directive, and the source-file path
    And the moved file retains its exact source content beyond the package token
    And declarations carried in the same file resolve to their exact computed post-move identities
    And no source text other than the package and import tokens is rewritten or formatted
    And line endings and every private helper byte remain exact

  # AC-FUNCTION-001 refinement: a trailing package comment is preserved byte for byte
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: A compiler-proven public top-level function package declaration with a trailing comment preserves every other byte
    Given the selected declaration is a compiler-proven public top-level Kotlin function "fixture.pricing.computeInvoiceTotal" whose package declaration carries a trailing comment
    When moveDeclaration previews the selection
    Then the result is a SEMANTIC_PREVIEW that edits only the package token and preserves the trailing comment and every other byte exactly

  # AC-FUNCTION-002
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario Outline: An unsupported top-level function shape refuses with a stable typed code
    Given the selected declaration is one "<shape>" top-level Kotlin function
    When moveDeclaration previews the selection
    Then the selection is refused with stable typed code "<refusal code>" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation

    Examples:
      | shape                                  | refusal code                           |
      | extension                              | kotlin.moveFunctionShapeUnsupported    |
      | suspend                                | kotlin.moveFunctionShapeUnsupported    |
      | overloaded with a private same-name sibling | kotlin.moveFunctionShapeUnsupported |
      | default-argument                       | kotlin.moveFunctionShapeUnsupported    |
      | literal JvmName facade                 | kotlin.moveDeclarationUnsupported      |
      | local or member                        | kotlin.moveDeclarationUnsupported      |
      | script                                 | kotlin.scriptSemanticsUnsupported      |
      | generated                              | kotlin.moveSourceOwnershipUnavailable  |
      | plugin-dependent                       | kotlin.moveFunctionShapeUnsupported    |
      | delegated                              | kotlin.symbolDelegatedPropertyUnsupported |
      | annotation-evaluated                   | kotlin.moveFunctionShapeUnsupported    |
      | non-public selected                    | kotlin.moveDeclarationUnsupported      |

  # AC-FUNCTION-003
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario Outline: A co-located non-private top-level declaration refuses
    Given the source file contains the selected public top-level function and one "<declaration kind>" top-level declaration
    When moveDeclaration previews the selection
    Then the selection is refused with stable typed code "<refusal code>" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation

    Examples:
      | declaration kind | refusal code                    |
      | public           | kotlin.moveFileShapeUnsupported |
      | internal         | kotlin.moveFileShapeUnsupported |
      | protected        | kotlin.symbolCompilationFailed  |

  # AC-FUNCTION-004
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario Outline: A consumer form other than one unaliased explicit import refuses
    Given an in-workspace consumer uses "<consumer form>" of the source callable FQN "fixture.pricing.computeInvoiceTotal"
    When moveDeclaration previews the selection
    Then the consumer is refused with stable typed code "<refusal code>" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation

    Examples:
      | consumer form            | refusal code                              |
      | aliased import           | kotlin.moveFunctionConsumerShapeUnsupported |
      | same-package implicit    | kotlin.moveFunctionConsumerShapeUnsupported |
      | package-star import      | kotlin.moveFunctionConsumerShapeUnsupported |
      | fully-qualified use      | kotlin.moveFunctionConsumerShapeUnsupported |
      | callable-reference       | kotlin.moveFunctionCallableReferenceUnsupported |
      | Java consumer            | kotlin.moveFunctionJavaConsumerUnsupported |
      | generated consumer       | kotlin.moveGeneratedReference             |
      | mixed consumer forms     | kotlin.moveFunctionConsumerShapeUnsupported |
      | unresolved consumer      | kotlin.symbolCompilationFailed            |
      | recovered consumer       | kotlin.symbolCompilationFailed            |
      | truncated consumer       | kotlin.symbolCompilationFailed            |

  # AC-FUNCTION-005
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: Destination same-name top-level function family absence is enforced
    Given the selected declaration is one compiler-proven public top-level Kotlin function "fixture.pricing.computeInvoiceTotal"
    And the caller explicitly accepts unknown external-consumer risk
    And the destination package "fixture.accounting" already contains a same-name top-level function family
    When moveDeclaration previews the selection
    Then the selection is refused with stable typed code "kotlin.moveDestinationOverloadUnsupported" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation
    When the destination package "fixture.accounting" has no same-name top-level function family and every other precondition is clean
    Then moveDeclaration previews a SEMANTIC_PREVIEW with exact new facade callable identity "fixture.accounting.computeInvoiceTotal"

  # AC-FUNCTION-006
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: Apply uses PatchEngine with authorization, diagnostics, WAL, attestation, and exact rollback
    Given an approved SEMANTIC_PREVIEW moves "fixture.pricing.computeInvoiceTotal" to "fixture.accounting"
    And the preview edits only the package declaration, the exact consumer import directive, and the source-file path
    When the preview is applied under explicit authorization
    Then apply uses PatchEngine and writes a transaction rollback record
    And the committed post-image is written with the moved package and consumer import
    And line endings and every private helper byte remain exact
    When that transaction is rolled back
    Then every file byte, path, and snapshot hash equals the pre-apply image
    And authoritative rollback diagnostics attest the restored snapshot
    And no source text other than the package and import tokens is rewritten or formatted

  # AC-FUNCTION-006 restoration: the committed post-image carries post-image attestation (RQ-KMF-AC6-ATTEST-001)
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: The committed post-image carries post-image attestation
    Given an approved SEMANTIC_PREVIEW moves "fixture.pricing.computeInvoiceTotal" to "fixture.accounting"
    And the preview edits only the package declaration, the exact consumer import directive, and the source-file path
    When the preview is applied under explicit authorization
    Then apply uses PatchEngine and writes a transaction rollback record
    And the committed post-image is written with the moved package and consumer import
    And the committed post-image carries post-image attestation
    And line endings and every private helper byte remain exact

  # approved-change-001: the compiler-reported file-facade owner is authoritative independent of source-filename casing
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: A moved function whose source filename casing differs from the compiler-reported file-facade owner still succeeds
    Given the selected declaration is one compiler-proven public top-level Kotlin function "fixture.pricing.computeInvoiceTotal" whose source filename casing differs from the compiler-reported file-facade owner
    And the destination package "fixture.accounting" has no same-name top-level function family
    And the caller explicitly accepts unknown external-consumer risk
    And an in-workspace consumer has exactly one compiler-proven unaliased explicit import of the source callable FQN "fixture.pricing.computeInvoiceTotal"
    When moveDeclaration previews the selection
    Then the preview is a SEMANTIC_PREVIEW with exact new facade callable identity "fixture.accounting.computeInvoiceTotal"
    And the moved destination file path retains the source-filename casing

  # approved-change-002: no implicit outbound source binding may silently rebind to a different target-package declaration
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: An implicit outbound source binding that would rebind to a different target-package declaration refuses
    Given the selected declaration is one compiler-proven public top-level Kotlin function "fixture.pricing.computeInvoiceTotal" whose implicit outbound source binding would rebind to a different target-package declaration
    When moveDeclaration previews the selection
    Then the selection is refused with stable typed code "kotlin.moveOutboundBindingChanged" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation

  # approved-change-003: a convention-call consumer of the moved callable retains exact identity or refuses
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario: A convention-call consumer of the moved callable that would rebind identity refuses
    Given the selected declaration is one compiler-proven public top-level Kotlin function "fixture.pricing.computeInvoiceTotal" whose operator, component, or compareTo convention-call binding would rebind to a target-package declaration
    When moveDeclaration previews the selection
    Then the selection is refused with stable typed code "kotlin.moveOutboundBindingChanged" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation

  # approved-change-005: typealias-bound and Maven -Xplugin top-level functions refuse before any patch or transaction
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario Outline: A typealias-bound or Maven -Xplugin top-level function refuses before any patch or transaction
    Given the selected declaration is one "<alias plugin kind>" top-level Kotlin function with no compiler-plugin annotation stub
    When moveDeclaration previews the selection
    Then the selection is refused with stable typed code "<refusal code>" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation

    Examples:
      | alias plugin kind      | refusal code                          |
      | typealias-bound        | kotlin.usageTypeAliasUnsupported      |
      | Maven -Xplugin         | kotlin.compilerPluginsUnsupported     |

  # approved-change-006: a function whose callable identity depends on nested typealias depth refuses
  @REQ-KOTLIN-MOVE-FUNCTION-001 @functional-requirement @implemented-and-validated
  Scenario Outline: A top-level function whose callable identity depends on nested typealias depth refuses before any patch or transaction
    Given the selected declaration is one compiler-proven public top-level Kotlin function "fixture.pricing.computeInvoiceTotal" whose callable identity depends on a "<typealias depth>" typealias
    When moveDeclaration previews the selection
    Then the selection is refused with stable typed code "<refusal code>" and no WorkspaceEdit, affected file, pending managed plan, lock, WAL, transaction, or filesystem mutation

    Examples:
      | typealias depth | refusal code                          |
      | nested          | kotlin.usageTypeAliasUnsupported      |
      | excessive       | kotlin.usageTypeDepthLimitExceeded    |

  @REQ-KOTLIN-MOVE-FUNCTION-001#saved-daemon-move-verifies-a-top-level-function-and-its-consumers @daemon-saved-move
  Scenario Outline: Saved daemon move verifies a top-level function and its consumers
    A saved Kotlin file in the selected module resolves a call to local Java source throughout the move.
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves the saved top-level function with a "<consumer>" consumer
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                             |
      | Maven        | direct Kotlin call                   |
      | Gradle multi | direct Kotlin call                   |
      | Maven        | callable reference                   |
      | Maven        | unverified Kotlin callable reference |
      | Gradle multi | callable reference                   |
      | Gradle multi | unverified Kotlin callable reference |
      | Maven        | Java call                            |
      | Gradle multi | Java call                            |
      | Maven        | Java method reference                |
      | Gradle multi | Java method reference                |
      | Maven        | serializable Java method reference   |
      | Gradle multi | serializable Java method reference   |
      | Maven        | same-package Kotlin caller           |
      | Gradle multi | same-package Kotlin caller           |
      | Maven        | qualified Kotlin call                   |
      | Gradle multi | qualified Kotlin call                   |
      | Maven        | qualified and imported Kotlin calls     |
      | Gradle multi | qualified and imported Kotlin calls     |
      | Maven        | qualified and same-package Kotlin calls |
      | Gradle multi | qualified and same-package Kotlin calls |
      | Maven        | unproven qualified Kotlin spelling      |
      | Gradle multi | unproven qualified Kotlin spelling      |

  @REQ-KOTLIN-MOVE-FUNCTION-001#saved-daemon-move-verifies-a-top-level-function-and-its-consumers @daemon-saved-move
  Scenario Outline: Saved daemon move verifies Kotlin wildcard consumers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves the saved top-level function with a "<consumer>" consumer
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                              |
      | Maven        | same-package wildcard                 |
      | Gradle multi | same-package wildcard                 |
      | Maven        | wildcard retains other imports        |
      | Gradle multi | wildcard retains other imports        |
      | Maven        | obsolete wildcard                     |
      | Gradle multi | obsolete wildcard                     |
      | Maven        | obsolete wildcard with explicit import |
      | Gradle multi | obsolete wildcard with explicit import |
      | Maven        | wildcard string decoy                 |
      | Gradle multi | wildcard string decoy                 |

  @REQ-KOTLIN-MOVE-FUNCTION-001#saved-daemon-move-verifies-a-top-level-function-and-its-consumers @daemon-saved-move
  Scenario Outline: Saved daemon move updates imports in files without callers
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves the saved top-level function with a "<consumer>" consumer
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                              |
      | Maven        | sibling imports with obsolete package  |
      | Gradle multi | sibling imports with obsolete package  |
      | Maven        | sibling imports with surviving package |
      | Gradle multi | sibling imports with surviving package |
      | Maven        | sibling imports only                   |
      | Gradle multi | sibling imports only                   |

  @REQ-KOTLIN-MOVE-FUNCTION-001#saved-daemon-move-verifies-a-top-level-function-and-its-consumers @daemon-saved-move
  Scenario Outline: Saved daemon move updates imports and references in the moved source
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves the saved top-level function with a "<consumer>" consumer
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                              |
      | Maven        | moved source with obsolete wildcard    |
      | Gradle multi | moved source with obsolete wildcard    |
      | Maven        | moved source with surviving wildcard   |
      | Gradle multi | moved source with surviving wildcard   |
      | Maven        | moved source with aliased helper       |
      | Gradle multi | moved source with aliased helper       |

  @REQ-KOTLIN-MOVE-FUNCTION-001#saved-daemon-move-verifies-a-top-level-function-and-its-consumers @daemon-saved-move
  Scenario Outline: Saved daemon move preserves bindings to the original package
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves the saved top-level function with a "<consumer>" consumer
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        | consumer                                    |
      | Maven        | moved source with implicit package bindings |
      | Gradle multi | moved source with implicit package bindings |
      | Maven        | moved source with explicit package import   |
      | Gradle multi | moved source with explicit package import   |
      | Maven        | moved source with qualified package call    |
      | Gradle multi | moved source with qualified package call    |

  @REQ-KOTLIN-MOVE-FUNCTION-001#saved-daemon-move-verifies-a-top-level-function-and-its-consumers @daemon-saved-move
  Scenario Outline: Saved daemon move refuses an original package import that rebinds another call
    Given a Kotlin draft assistance fixture on evaluated "<build>"
    When the daemon moves the saved top-level function with a "moved source with conflicting package overload" consumer
    Then the extended assistance uses exact compiler evidence and preserves the workspace

    Examples:
      | build        |
      | Maven        |
      | Gradle multi |

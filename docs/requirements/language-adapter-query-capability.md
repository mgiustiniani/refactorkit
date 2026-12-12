# Language Adapter Semantic Query Capability Admission

**Requirement:** `REQ-LANGUAGE-QUERY-CAPABILITY-001`

**Status:** registry implementation validated; actual TypeScript language-server integration blocked

**Architecture:** [ARC42 Solution Strategy](../arc42/04-solution-strategy.adoc)

**Executable acceptance:** [language-adapter-query-capability.feature](../../features/language-adapter-query-capability.feature)

## Requirement

`LanguageAdapterRegistry` must admit a typed semantic query only when the
adapter descriptor declares the operation corresponding to that exact query
kind, and the provider independently declares that same query kind with the
same evidence level. `documentSymbols` and `workspaceSymbols` are distinct
operations; neither declaration grants the other operation.

The TypeScript/JavaScript external-LSP adapter must declare its document-symbol
capability explicitly. Its current typed overlay provider continues to support
document symbols only; workspace-symbol behavior remains governed by its own
provider capability.

## Acceptance Scope

The executable Story verifies that a TypeScript provider supporting only
`DOCUMENT_SYMBOLS` is refused when its descriptor omits `documentSymbols`, and
that the exact declaration admits document symbols while not admitting
`WORKSPACE_SYMBOLS`. Existing adapter lifecycle, semantic authority,
workspace bytes, mutation authority and public request/response shapes remain
unchanged.

This requirement corrects capability admission metadata and routing only. It
adds the existing TypeScript document-symbol operation to capability discovery,
but it does not add a semantic provider, claim Java completion, broaden
TypeScript query behavior, or change daemon, LSP, MCP, CLI or library schemas.

## Verification Boundaries

- Kotest verifies the language-neutral query-kind/operation mapping, and the
  exact Story verifies registry refusal and admission against the descriptor
  and provider contract.
- TypeScript descriptor and semantic-adapter regressions are run separately.
  The full TypeScript suite is not claimed green: this checkout lacks the
  configured external TypeScript language-server package root, so integration
  tests that require the external provider refuse during setup. The broader
  module run discovered 129 tests, with 63 failures and one skipped, so that
  run is not acceptance evidence. The expected root
  `qualification/typescript-toolchain/node_modules/typescript-language-server`
  is absent. No dependency was downloaded for this slice.
- Managed mutation, transaction recovery, native GUI and packaged-application
  behavior are N/A because this read-only registry admission change creates no
  mutation authority and changes no deployment path.
- The exact adapter/provider mismatch must remain fail-closed.

## Acceptance Evidence

- Pre-edit inventory bound to feature SHA-256
  `d2125e6296e96821c3b1cd4c9bfe04cb9a0075acb252e62938a10c5dfd66c404`:
  one selected scenario, four new steps, no ambiguous glue.
- Post-edit inventory for the same feature SHA: the four steps resolve to exact
  glue in the selected runner, with zero ambiguity and no new runner.
- The repository-wide analyzer still reports 104 duplicate-expression groups
  and 200 runner ambiguities. Those totals were unchanged before and after this
  slice; none belongs to the selected runner.
- OpenJDK 21 / Gradle 9.6.1 offline focused run: the Kotest specification and
  the exact Cucumber scenario passed; the Cucumber XML reports 1 executed,
  0 skipped, 0 failures and 0 errors.
- The TypeScript descriptor and semantic-adapter test classes passed in a
  separate focused run. No wire schema, toolchain authority, project bytes or
  mutation path changed.

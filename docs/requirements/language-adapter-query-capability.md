# Language Adapter Semantic Query Capability Admission

**Requirement:** `REQ-LANGUAGE-QUERY-CAPABILITY-001`

**Status:** registry admission validated. Live TypeScript and JavaScript query authority qualified on the bounded Linux candidate identified below.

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

This requirement exposes the existing TypeScript document-symbol operation
through capability discovery and routes the exact query to its declared
provider. The saved workspace-symbol index remains a separate route.

## Verification Boundaries

- Kotest verifies the language-neutral query-kind/operation mapping, and the
  exact Story verifies registry refusal and admission against the descriptor
  and provider contract.
- The packaged replay covers the two typed queries, exact saved and overlay
  authority, and lifecycle cleanup. The full TypeScript suite and IDE product
  qualification are separate gates.
- In the earlier environment, the broader module run discovered 129 tests,
  with 63 failures and one skip. Provider setup lacked
  `qualification/typescript-toolchain/node_modules/typescript-language-server`.
  This historical run supplies setup-failure evidence.
- Managed mutation and transaction recovery are outside this read-only
  requirement.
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
- The Linux x86-64 candidate
  `25ab44a4a213cd6d174ac76f52b3f1172edcb10167cf5ad43062537ce9ed2d08`
  passed real daemon replays for both TypeScript and JavaScript using Node
  22.18.0, TypeScript 5.9.3 and typescript-language-server 5.1.3. In each
  case, `documentSymbols` returned the draft declaration with
  `language-server` evidence. The overlay query for `workspaceSymbols`
  returned `intelligence.overlayKindUnsupported`. The saved
  `workspaceSymbols` query returned the saved declaration. Snapshot and
  provider authority were checked, saved bytes were preserved, and both
  daemon and semantic child exited.

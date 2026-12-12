# Kotlin CLI change-signature mode compatibility

Status: candidate compatibility correction bound to K5 completion qualification.

The pre-existing packaged Kotlin CLI accepted shared Java/Kotlin add-parameter
arguments `--symbol --type --name --default` without an explicit `--operation`.
The bounded parameter-rename slice adds `--old-name --new-name`; defaulting every
operation-less request to rename would break the already qualified add-parameter
surface.

The parser therefore selects mode without semantic guessing:

1. exact `--operation` wins and must be `rename-parameter` or `add-parameter`;
2. without it, the presence of any add-only argument (`--type`, `--name`,
   `--default`) selects add-parameter;
3. otherwise rename-parameter is selected and its exact required arguments are
   validated; and
4. mixed rename/add argument families without `--operation` are rejected.

This preserves old packaged add-parameter bytes while allowing the new bounded
rename form. It does not broaden either planner, infer symbols or types, weaken
external-risk approval, or authorize any additional signature operation.
`scripts/smoke-packaged-kotlin.py` remains the executable backward-compatibility
oracle; `scripts/smoke-packaged-k5-completion.py` is the rename surface oracle.

## Shared Java target dispatch compatibility

`REQ-KOTLIN-JVM-JAVA-SIGNATURE-COMPAT-001` preserves the previously qualified
symbol-based shared JVM add-parameter entry point when `languageId` is Kotlin,
the Java method symbol is nonempty and `includeKotlinCallers` is explicitly
true. The dispatcher checks the current Kotlin semantic lease, saved snapshot
and index generation before invoking the existing mixed JVM planner. Other
Kotlin add-parameter requests still require `kotlinChangeSignaturePosition`;
the existing saved-cursor and Java dispatch paths retain their own contracts.

This restores the existing planner's bounded public Java method, Kotlin caller,
explicit external-consumer consent, preview, managed Apply and rollback
behavior. It does not widen its supported overload, hierarchy, generated-source
or argument scopes. An absent or stale lease, stale snapshot/generation, missing
consent and an Apply after source drift are refused without modifying sources.

The focused Story was RED on the premature cursor requirement and GREEN after
the dispatch correction. The existing saved Kotlin cursor Story passed six
Maven/Gradle cases; 45 daemon session regressions passed. The full packaged
Kotlin smoke passed against Linux runtime SHA-256
`2a1e99d9ef67e0d4639681e035423182ecd36c3bdb188235493d6e60c5bc3855`,
including actual CLI, daemon and MCP preview/Apply/rollback using K2 and JDT.
All 200 extracted files matched the ZIP. A separate daemon replay checked
stale authority, missing consent, read-only preview and refusal after disk drift.
Receipts, exact commands and outputs are under
`.refactorkit/runs/strategic-realignment/integration/kotlin-shared-signature-compat-evidence/`.
These are local Linux tests on GraalVM 21.0.11, not a clean-source CI run or a
multi-platform release qualification. No new capability or wire field is added.

The focused Story also verifies its admission to the default CLI regression
filter. That assertion was RED before the filter change and GREEN without a
tag override; the CI partition Story remained GREEN. Its fresh receipt and
reports are under the evidence directory's `default-admission/` subdirectory.

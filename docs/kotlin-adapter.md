# Kotlin adapter

Status: initial compiler-backed Kotlin/JVM read capabilities implemented for
`0.7.0-SNAPSHOT`. Diagnostics plus bounded JVM declared-type and function symbol
navigation are experimental; references, property/member shapes outside the first
function row and every mutation remain explicitly refused.

## Capability boundary

`modules/refactorkit-kotlin` remains isolated from core and the JDT-backed Java
adapter. The descriptor still uses the fail-closed default backend identity:

```text
kotlin-analysis-unavailable-v1
```

The diagnostics capability overrides that default with:

```text
operation: diagnostics
stability: EXPERIMENTAL
evidence: COMPILER
backend: kotlin-compiler-diagnostics-k2-v1
mutationAuthority: NONE
executionMode: EXTERNAL_PROCESS
snapshotModes: saved-disk
```

The `workspaceSymbols`, `documentSymbols`, and ID-based `definition` capabilities
use:

```text
stability: EXPERIMENTAL
evidence: COMPILER
backend: kotlin-compiler-jvm-declarations-k2-v1
mutationAuthority: NONE
executionMode: EXTERNAL_PROCESS
snapshotMode: saved-disk
```

All remaining `.kt` operations and all `.kts` script semantics remain
`REFUSED/NONE/NONE`. Calls made without an explicitly configured compiler return
`kotlin.toolchainNotConfigured`; no lexical or structural fallback is fabricated.
Refactoring requests still return edit-free refused plans and cannot reach
`PatchEngine`.
The broader `.kts` qualification scope remains tracked under
[`REQ-KOTLIN-MATRIX-001`](requirements/kotlin-advanced-shapes-and-platform-matrices.md);
the current `scriptSemantics=refused` boundary remains in force until those cases
are independently qualified.

## Compiler diagnostics session

The first semantic capability is a one-shot external K2 compiler worker. A caller
must first configure the exact JDK 21 and `kotlin-compiler-embeddable` 2.0.21
runtime classpath through `kotlin.semantic.start`, the CLI, or MCP. The qualified
runtime includes matching `kotlin-stdlib` 2.0.21 and JetBrains annotations 13.0;
missing components refuse before compiler execution. Startup attaches
the exact `kotlin-jvm-projection-v1` build model and returns a new semantic lease
and snapshot hash.

The worker:

- revalidates every toolchain hash/size and project classpath/model fingerprint;
- requires one proven Kotlin/JVM source module, an `AVAILABLE` projection, one
  declared JVM target, and one compatible target JDK;
- refuses scripts, Android, Multiplatform, partial models, workspace classpath
  outputs, missing evidence, more than 96 source files, or more than 128 project
  classpath entries;
- materializes a source-only immutable `SemanticWorkspaceOverlay`;
- launches the explicit JDK with a cleared environment, overlay-confined temporary
  and user-home directories, 512 MiB compiler heap, 30-second timeout,
  one-process limit, 8 MiB stdout and 64 KiB stderr;
- invokes `K2JVMCompiler.execAndOutputXml` through a Java 8-compatible reflective
  bridge and never loads compiler classes into the RefactorKit process;
- accepts only an allowlist of compiler arguments and rejects compiler plugins,
  scripts, kapt/KSP, javac integration and arbitrary options;
- parses XML with DTD/entities/external access disabled;
- verifies snapshot attestation and that overlay sources were not modified;
- reports process executable/argument hashes and PID without exposing toolchain
  paths in protocol output.

For an evaluated Gradle source set with complete Kotlin compiler evidence,
`kotlin.semantic.start` takes its Kotlin roots from the evaluated Kotlin
compiler task. The standalone diagnostics worker recompiles those saved
`.kt` files in the immutable overlay and omits that task's own output from
its input classpath. Java source ownership stays with the Java compiler
model. Other workspace classpath outputs and unsupported Gradle Kotlin
compiler options still cause a typed refusal. The initial acceptance under
`REQ-JAVA-GRADLE-KOTLIN-OWNERSHIP-001` covers one Kotlin-bearing Gradle module
with Java sources present and an independent Kotlin body.

The IDE qualifies the opt-in Gradle ownership projection separately. See
[the requirement and AppImage acceptance in ARC42](arc42/appendix-requirements.adoc#gradle-kotlin-source-ownership).

Two-way Java/Kotlin navigation and diagnostics through project dependencies
need separate qualification. The next checks are Gradle producer ownership
across modules under `REQ-JAVA-KOTLIN-DEFINITION-002`, Maven source and output
ownership, and an exact K2-to-JDT declaration join for Kotlin callers. Saved
references retain their reported completeness. Draft assistance and managed
edits require their own compiler and transaction evidence. Script semantics
and Gradle Kotlin DSL input qualification remain under `REQ-KOTLIN-MATRIX-001`.

Kotlin compiler XML provides line/column starts but no trustworthy end offsets.
Diagnostics therefore report explicit `LINE_ONLY` precision instead of inventing
Monaco ranges. Project-level diagnostics report `NONE`.

## Compiler-proven JVM declaration symbols

After a successful K2 compilation, the same isolated worker creates a separate
compiler PSI environment over the exact overlay sources. The qualified catalogue
contains top-level and nested regular classes, interfaces, enum classes,
annotation classes, named/data objects and companion objects.
For every returned declaration the worker requires:

- an ASCII JVM-safe package and class-name shape;
- a non-local compiler `ClassId`;
- a matching generated `.class` file below the overlay output directory;
- an exact compiler PSI declaration selection (name identifier, or the `object`
  keyword for an implicit companion);
- a unique JVM binary identity; and
- no more than 500 symbols.

The public opaque ID is `kotlin-jvm-type-v1:<sha256>` derived from the durable JVM
binary name, never from a source offset, path, process ID, or compiler object.
Locations are exact zero-based UTF-16 declaration selections and are accepted
only when the reported compiler PSI selection text equals the source substring.
Except for implicit `Companion` selecting `object`, the selection equals the
symbol name. Worker paths are remapped from
the immutable overlay and must identify a source in the attested snapshot.

The worker also publishes descriptor-exact callable, constructor, property,
value-parameter and type-parameter rows. A K2 FIR pass computes the source
callable's JVM owner, binary name and descriptor; the worker then requires one
exact non-synthetic/non-bridge method in the bounded generated owner class.
`kotlin-jvm-callable-v1:<sha256>` therefore distinguishes overloads and honors a
compiler-accepted literal `@JvmName`. Extension receivers, suspend lowering,
erased generics, nested binary names and default-argument primary methods are
normalized before exact class-file comparison. Every source-declared primary or
secondary constructor uses `kotlin-jvm-constructor-v1:<sha256>` over owner and
exact `<init>` descriptor. Direct backing-field properties, function/constructor
parameters and function type parameters use their separate descriptor-bearing
ID families. A primary-constructor `val`/`var` has both parameter and property
identities at the same PSI name; FIR symbol kind selects resolved uses without
position-based guessing.

The whole symbol read refuses rather than returning a partial declaration index
when the snapshot does not compile, a JVM name/descriptor is unsupported,
identity collides, exact binary evidence is missing/ambiguous, provider evidence
is stale, or any result/location limit is exceeded. Enum entries, computed or
delegated properties without direct field evidence, type aliases, local
classes/functions, lambda/local parameters and anonymous object expressions are
outside the catalogue. Synthetic/default/bridge helpers are never published as
source declarations. Definition accepts only an opaque ID returned by this
backend and resolves it against the same attested saved snapshot. Named/data/
nested objects expose exact name ranges; implicit `Companion` selects its
`object` keyword.

The worker builds one atomic, bounded K2 FIR projection for direct function and
constructor calls plus source type, property, value-parameter and type-parameter
uses. Real-PSI resolved references/types/qualifiers/imports must map exactly to a
catalogued declaration. Fake sources, locals, operators, delegated shapes and
callable references remain excluded. API `0.2` daemon `intelligence.query`, CLI
and MCP expose saved-snapshot definition and bounded references under exact
lease/snapshot/generation authority. The shared JVM module can additionally join
descriptor-exact JDT and K2 type/method/constructor/field identities for proven
Java-to-Kotlin and Kotlin-to-Java references; it exposes no compiler handle and
confers no mutation authority by itself.

## Integration surfaces

Daemon API:

```text
kotlin.semantic.start
kotlin.semantic.stop
kotlin.diagnostics
kotlin.symbols
kotlin.definition
```

`kotlin.diagnostics` requires the exact lease and snapshot returned by startup and
returns structured `ready`, `refused`, or `error` status plus toolchain/build
projection hashes and process attestation. Legacy `diagnostics` accepts
`languageId=kotlin` after startup.

CLI:

```bash
refactorkit kotlin diagnostics <root> \
  --jdk-home <jdk-21> \
  --compiler-jar <kotlin-compiler-embeddable-2.0.21.jar> \
  --compiler-classpath <path-separated-runtime-jars>

refactorkit kotlin symbols <root> \
  --jdk-home <jdk-21> --compiler-jar <compiler.jar> \
  --compiler-classpath <runtime-jars> --query Greeting

refactorkit kotlin definition <root> \
  --symbol kotlin-jvm-callable-v1:<sha256> \
  --jdk-home <jdk-21> --compiler-jar <compiler.jar> \
  --compiler-classpath <runtime-jars>

refactorkit kotlin definition <root> --file src/main/kotlin/example/App.kt \
  --line 12 --character 8 --jdk-home <jdk-21> \
  --compiler-jar <compiler.jar> --compiler-classpath <runtime-jars>

refactorkit kotlin references <root> --file src/main/kotlin/example/App.kt \
  --line 12 --character 8 --jdk-home <jdk-21> \
  --compiler-jar <compiler.jar> --compiler-classpath <runtime-jars>

refactorkit kotlin rename <root> --symbol <kotlin-jvm-type-v1:id> \
  --to RenamedGreeting --accept-external-consumer-risk \
  --jdk-home <jdk-21> --compiler-jar <compiler.jar> \
  --compiler-classpath <runtime-jars>
```

MCP exposes `kotlin_semantic_start`, `kotlin_semantic_stop`,
`kotlin_diagnostics`, `kotlin_symbols`, `kotlin_definition`,
`kotlin_usage_definition`, and `kotlin_references`. Kotlin navigation uses these
correlated language-specific envelopes; legacy generic symbol routes are not
promoted to saved-snapshot authority. Declaration responses are constrained by
`docs/api-0.2-kotlin-symbols-schema.json`, while position navigation uses
`docs/api-0.2-intelligence-query-schema.json`. LSP and all capability surfaces
expose the same truthful experimental compiler capability metadata, but
editor-native publication remains the editor's responsibility in this slice.

## Current mutation boundary and remaining gates

K4 qualifies bounded private types, direct functions, field-backed properties,
function parameters and function type parameters through managed preview/apply,
WAL and rollback. The shared `refactorkit-jvm` composition module adds a first
library preview for a public top-level Kotlin type used by Java: class files from
the exact disposable K2 overlay let JDT bind exact Java tokens to the same JVM
binary name. Public preview requires explicit external-consumer-risk acceptance
and clean before/staged K2 plus JDT evidence.

Both public top-level type directions and bounded non-overloaded public member
rows with direct cross-language callers now have managed local and packaged
preview/apply/rollback evidence. The first public top-level Kotlin/JVM
`moveDeclaration` row moves one public target with optional compiler-proven
private helpers and public sibling types; any public sibling may lead while the
original filename is preserved. Consumers use exact
explicit/FIR-aliased imports or exact Kotlin/Java
package-star/same-package/fully-qualified consumers, updates imports while preserving
FIR-resolved Kotlin aliases, or inserts a
destination import for compiler-proven same-package or exact Kotlin/Java
package-star consumers, or rewrites exact
fully-qualified K2/JDT-bound identities, then moves the file within one
authoritative source set. Kotlin and Java consumer sets are independently
optional; zero-consumer public types rely on staged K2 declaration identity and
explicit external-consumer-risk acceptance. Both rename directions and the bounded package-move row passed the native matrix,
including CRLF-normalized Windows evidence.

A requirement-sealed K5 candidate adds one narrower top-level-function whole-file
shape: one plain compiler-PSI-proven top-level, compiler-public (explicit or
implicit) function using the exact compiler-reported file facade regardless of
source-filename casing; public members remain refused. It permits only private
helpers and unaliased explicit Kotlin callable imports. File completeness uses
compiler-PSI top-level membership/count evidence rather than declaration-format
regexes. It refuses exact Java callable consumers and same-name overload
families in both source and destination packages. Location-bound exact outbound
K2 identities must remain unchanged except for helpers moved with the file, so
a cleanly compiling destination shadow cannot silently rebind behavior. Because
source callable references are intentionally absent from bounded usage evidence,
compiler PSI exposes their presence on every admitted top-level declaration and
the move refuses a reference in either the selected function or any private
helper with `kotlin.moveFunctionCallableReferenceUnsupported` before planning.
Compiler-desugared FIR function calls without a literal same-name PSI token
(such as `iterator` behind a `for` expression) are separately projected at a
stable source range with exact source/external JVM callable identity; any
pre/post rebound returns `kotlin.moveOutboundBindingChanged` without edits.
Kotlin-only move
apply and daemon post-apply diagnostics use the operation-owned mixed K2/JDT
provider rather than the generic K2 fallback. It
returns `kotlin.moveCompanionStandaloneUnsupported` only for an approved
compiler-PSI-proven companion selection (not an ordinary nested object), without
creating an edit or transaction. This candidate is
not a promoted support claim until its dedicated four-host receipts and
independent review pass; aliases, user typealiases, stars, implicit/qualified consumer uses, callable
references, overloads, extensions, suspend/default/`@JvmName`/multifile forms,
and declaration splitting remain refused.

A subsequent unpromoted K5 candidate adds three narrowly bounded families:

- counterfactual-K2 callable/type import removal plus snapshot-bound
  `.editorconfig`/`gradle.properties` import grouping;
- exact parameter-name change across a compiler-proven source override family,
  named arguments, defaults and unchanged positional Java/JVM bindings; and
- extraction/inlining of only a top-level zero-input integer expression body,
  using exact compiler declaration/body/use ranges.

Counterfactual import removal treats a raw external Java field, external/source
enum entry, property alias, or FIR typealias at any bounded generic depth as
incomplete usage authority until exact JVM identity is modeled; type graphs over
64 levels refuse with `kotlin.usageTypeDepthLimitExceeded`; it never removes such a used import. Parameter rename
refuses a proposed identifier already present in an affected source rather than
attempting incomplete capture analysis. Extract requires the replacement call's
K2 target to be the newly created private helper, and both extract and inline
require one authoritative non-generated source root. Effective Maven build-helper
roots below `target`, `build/generated`, or `build/tmp/kapt3` are generated even
with custom terminal names. Maven compiler-plugin/plugin-option dependencies,
`-Xplugin` compiler arguments, and kapt/KSP declarations project into the
existing compiler-plugin refusal.

It also publishes read-only compiler facts for extension receivers, suspend
functions, companion/data/sealed/value classes and exact JVM-name effects.
Delegated properties return stable `kotlin.symbolDelegatedPropertyUnsupported`.
Android, Multiplatform/`expect`/`actual`, generated/plugin and framework-aware
semantics remain distinct typed refusal capabilities. None of these candidate
rows is promoted until its packaged native gate and independent review pass.
No partial read result inherits mutation authority.

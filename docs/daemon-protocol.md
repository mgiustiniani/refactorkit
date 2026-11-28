# Daemon JSON-RPC protocol

The official daemon is `bin/refactorkit-daemon` (`.bat` on Windows) in the
self-contained distribution. It uses the bundled runtime and complete packaged
classpath; clients do not construct a classpath or install Java.

Transport is JSON-RPC 2.0 as newline-delimited UTF-8 JSON over stdio. Standard
output is reserved for one response per line. Logs use standard error and must
never contain imported source. Close stdin for orderly shutdown; the session
clears pending plans and exits at EOF. After an abrupt managed-write termination,
the caller invokes explicit mutating `patch.recover` before read-only
`project.open`. Project open only inspects journal state and never creates
`.refactorkit` or `workspace.lock`.

## Lifecycle

```json
{"jsonrpc":"2.0","id":1,"method":"server.capabilities"}
{"jsonrpc":"2.0","id":2,"method":"patch.recover","params":{"root":"/workspace"}}
{"jsonrpc":"2.0","id":3,"method":"project.open","params":{"root":"/workspace"}}
{"jsonrpc":"2.0","id":4,"method":"java.importExternalClass","params":{"sourceKind":"clipboard","code":"public class Foo {}","targetDirectory":"module-a/src/main/java/com/example/util","licensePolicy":"warn"}}
{"jsonrpc":"2.0","id":5,"method":"refactor.apply","params":{"planId":"plan-..."}}
{"jsonrpc":"2.0","id":6,"method":"patch.rollback","params":{"transactionId":"transaction-..."}}
```

A successful preview is retained in the daemon session's language-neutral
`PendingPlanStore`, an access-ordered LRU with at most 128 exact payloads.
Successful lookup refreshes recency; eviction only releases the untouched least-
recently accessed in-memory reference. `project.open` clears the previous
workspace's plans before read-only recovery inspection and scan; successful
apply, rollback, and process shutdown clear all plans. Refused or diagnostics-
blocked plans are never retained. Any apply refusal removes that plan. These
lifecycle decisions remain daemon policy; the shared store performs no filesystem,
lock, WAL, transaction, authorization, or rollback action.

A caller can release a plan immediately without touching the workspace:

```json
{"jsonrpc":"2.0","id":10,"method":"refactor.discard","params":{"planId":"plan-..."}}
```

```json
{"planId":"plan-...","discarded":true}
```

Discard is idempotent: an unknown/already-discarded ID returns `discarded=false`.
No plan content is logged.

## Build-model summary

`project.summary` additively exposes the first internal Build Model SPI projection:
provider/status, discovery-policy outcomes, typed diagnostic codes, modules,
source sets, generated roots, outputs, and scoped reactor edges. External
classpath paths and diagnostic messages are intentionally omitted to avoid
leaking local repository layout or credential-adjacent data. Capability discovery
advertises `buildModelSummary`, `sourceSets`, and `credentialRedaction`.

The response is encoded from versioned typed DTOs and includes
`buildModelLimits`, `buildModelsTruncated`, per-model/module/source-set
`truncated`, and `modulesTruncated`. Ordering is deterministic. Limits are 16
models, 1,024 total model modules, 64 source sets per module, 256 roots per root
category, 1,024 module edges per source set, and 500 typed model diagnostics.
Module paths are workspace-relative (`.` for the root); outside-workspace module
roots are redacted. A checked-in schema-key snapshot prevents accidental shape
drift.

Gradle rows with provider-qualified identity include workspace-relative `buildRoot`
and Gradle `projectPath`, alongside their stable qualified `id`. This identity is
present both in `buildModels[].modules` and in the top-level `modules` list used by
project enumerators. A top-level row receives these fields only when exactly one
build-model module owns its root; ambiguous ownership leaves the identity fields
null. Consumers can identify included-build projects before requesting source-set
context. The ID uses the same
[Gradle composite identity](java-project-context-protocol.md#explicit-effective-gradle-synchronization)
as `project.context` v3. Capability discovery advertises
`gradleCompositeBuildIdentity` for this projection.

Provider identities include `maven-effective-v1`, `gradle-declarative-v1`,
`java-conventional-v1`, and `typescript-config-declarative-v1`. Project open and
all post-apply/rollback rescans preserve `.ts`, `.tsx`, `.js`, and `.jsx` beside
Java sources; when script sources exist the declarative TypeScript project graph
is attached without executing Node, package managers or project code. Providers
currently project API `0.2` compatibility `Module`
data while semantic consumers migrate source-set by source-set. Summaries include
`ecosystem`, `strategy`, and effective policy outcomes. Capability discovery
advertises offline-missing/execution-refused support; summary responses use the
canonical protocol statuses `available`, `partial`, `offline-missing`,
`unavailable`, and `execution-refused`. See
[Build Model SPI](build-model.md).

## Central workspace index and intelligence query

`project.open` now creates a session-owned, immutable `WorkspaceIndex` over every
recognized source in the exact project snapshot. The index stores normalized
workspace-relative paths, language IDs, UTF-8 sizes and content hashes, then adds
bounded provider symbol partitions. The initial Java partition is explicitly
lexical declaration evidence; it is not presented as JDT/compiler semantics.
Read-only indexing creates no workspace metadata.

```json
{"jsonrpc":"2.0","id":15,"method":"index.status"}
{"jsonrpc":"2.0","id":16,"method":"intelligence.query","params":{"requestId":"ide-42","expectedSnapshotHash":"<sha256>","expectedIndexGeneration":2,"kind":"workspaceSymbols","query":"User","languageId":"java","limit":50}}
```

`index.status` reports snapshot/generation, source/symbol counts, indexed
languages and provider evidence/completeness/truncation without source text or
local toolchain paths. `intelligence.query` currently implements typed,
zero-based UTF-16 `workspaceSymbols`, `documentSymbols`, TypeScript/JavaScript
`completion`, `hover`, `signatureHelp`, and saved-snapshot Java `definition`,
`references`, and `hover` results. Requests are bounded and correlated to the exact expected snapshot. Queries accept
`priority=interactive|normal|background` (default `interactive`). Priority can
reorder reads only inside the same FIFO stateful/control barrier, so project,
provider-lifecycle and mutation operations are never crossed.
Unsupported language/provider definition/reference rows remain refused until
their implementations qualify. They never fall back to
fabricated lexical semantics.

An unhandled request-handler failure is isolated to its request. The daemon
returns a JSON-RPC `INTERNAL_ERROR` response for ordinary exceptions and
non-fatal JVM errors, then keeps the session worker available for queued
requests. `VirtualMachineError` and `ThreadDeath` are rethrown because the JVM
may not be able to recover safely; process liveness is not guaranteed after
those fatal conditions.

Java `definition` requires `languageId=java`, a saved-snapshot source authority,
workspace-relative path and exact zero-based UTF-16 position. Eclipse JDT bindings
return zero or one exact source location and lazily publish the bounded
`java-jdt-bindings-v1` partition. Analysis is cached for two exact snapshots,
limited to 10,000 Java files and 256 MiB aggregate UTF-8 source, and cooperatively cancellable between compilation
units. A Java cursor on a resolved Kotlin JVM declaration without qualified
source mapping yields `status: "refused"` and
`error.code: "java.definitionKotlinSourceUnqualified"`. For an evaluated Gradle
source set, callers may supply `kotlinDefinitionToolchain` alongside `javaContext`
on a saved Java definition request. `server.capabilities` advertises support as
`features.kotlinDefinitionToolchain: true` on `intelligence.query`. Clients can
check this flag before sending the optional field with the absolute `jdkHome`,
`compilerJar` and `compilerClasspath` paths for the qualified Kotlin compiler.
The daemon uses a disposable compilation of the saved source set with the
evaluated module name. The bound class must come from the unique declared Kotlin
output and match the fresh class bytes before the exact JVM declaration can
supply a Kotlin source location. Ambiguous origins and changed binaries return
`java.definitionKotlinBinaryAmbiguous` and `java.definitionKotlinBinaryDrift`.
An aggregate context can also bind a Java caller to a Kotlin declaration in
another Gradle project. The caller's evaluated compile classpath must identify
a unique producer main JAR and the context must bind that producer's main source
set. The daemon recompiles the producer's saved sources and compares the exact
class bytes against the JAR entry. This scope covers ordinary project JARs.
Other archive layouts and ambiguous bytecode retain a typed refusal.
The response keeps the Java binding provider and includes the producer, compiler
and binary evidence in `provenanceHash`. The opt-in applies to this read-only
query.

Discover `javaSavedJvmStaticCompanionFunctionDefinition` for a direct
invocation of a Kotlin companion's `@JvmStatic` bridge from Java in the
same evaluated Maven or Gradle MAIN module. Send `kind: "definition"`,
`languageId: "java"`, `sourceAuthority.kind: "saved-snapshot"`, the Java
cursor, `javaContext`, and `kotlinDefinitionToolchain`. The daemon
compiles the saved mixed sources in temporary storage and requires JDT to
bind the invocation to the exact Kotlin-emitted static method. The
qualified descriptor is `(I)I`.

A ready result uses the Java JDT provider and adds
`definitionOrigin: "local-kotlin-source"`, `functionDeclarationKind: "companion"`,
`jvmIdentity` for the Kotlin companion method, and
`jvmStaticBridgeIdentity` for the outer static callable. The one UTF-16
location selects the saved Kotlin name. `definitionContentSha256` attests
that destination, and the regular Java `sourceAuthority` attests the saved
caller. Proven Java declarations continue to use their ordinary Java
locations. Ambiguous binary origins and stale context retain their typed
refusals.

Discover `mixedJvmSavedJvmStaticCompanionFunctionReferences` for Find Usages
across Kotlin and Java in the same evaluated Maven or Gradle MAIN module.
Send `kind: "references"`, `sourceAuthority.kind: "saved-snapshot"` and
`javaContext`. A Kotlin request uses its semantic lease. A Java request
includes `kotlinDefinitionToolchain` and uses the regular Java provider
metadata. The qualified bridge delegates the outer static `(I)I` callable
to the exact Kotlin companion method. K2 and JDT contribute the saved Kotlin
and Java call sites for that overload. Before the first build the daemon uses
temporary compiler output. When the class pair exists in project outputs,
both classes must match the temporary compilation under the evaluated module
name.

A ready mixed result reports `functionDeclarationKind: "companion"`,
`sourceSetKind: "main"`, `jvmIdentity` for the Kotlin declaration and
`jvmStaticBridgeIdentity` for the Java entry point. `references` holds exact
UTF-16 locations and `referenceContentSha256` attests the returned paths.
`includeDeclaration` includes the Kotlin declaration once. The daemon applies
`limit` after deduplicating and sorting by path and range, and reports
`total`, `returned` and `truncated`. Coverage is `completeness: "partial"`
and `complete: false`. Ordinary Java references retain their existing
metadata and coverage. `java.definitionKotlinBinaryAmbiguous` and
`java.definitionKotlinBinaryDrift` refuse ambiguous and stale pairs without
returning reference locations.

Discover `javaDraftJvmStaticCompanionFunctionDefinition` for the same
navigation from a closed Java editor overlay in the owning MAIN source
set. Send `kind: "definition"`, `languageId: "java"`, `javaContext`,
`kotlinDefinitionToolchain` and an `immutable-editor-overlay` containing
the selected Java document. Supply its `expectedDocumentVersion` and
`expectedDocumentSha256`. An optional `expectedOverlayHash` pins the
entire overlay. For the Kotlin fallback, every captured document must
be Java in the same evaluated MAIN source set. JDT analyzes those
buffers together against Kotlin classes compiled from saved sources.
Ordinary Java definitions use the existing editor route.

A ready Kotlin target has the same `local-kotlin-source` origin, UTF-16
range and saved destination digest as the saved Java route. The
`sourceAuthority` attests the base snapshot and every captured Java
document. A mismatched selected document returns
`java.overlay.documentStale`. An obsolete observed version returns
`java.overlay.versionStale`, and a mismatched overlay hash returns
`java.overlay.hashStale`. A Kotlin document fails the Java overlay
request validation. A Kotlin fallback with a Java document outside the
owning MAIN returns `java.overlay.jvmStaticScopeUnavailable`.

Discover `javaMixedDraftJvmStaticCompanionFunctionDefinition` for F12
from a Java cursor in an overlay with Java and Kotlin documents from the
same evaluated Maven or Gradle MAIN. Send the selected Java document even
when it matches the saved bytes. Use the same overlay pins, `javaContext`
and `kotlinDefinitionToolchain` as Java-only F12. The route uses Java's
index generation and works without a Kotlin semantic lease.

K2 compiles the effective Kotlin sources against the captured Java signatures
in temporary storage. JDT binds the selected Java call against that image,
and the generated static bridge must delegate to the exact companion
overload. The qualified bridge descriptors are `(I)I`, `(J)I`, and
`(Ljava/lang/String;)I`. The ready reply includes one UTF-16 location,
`jvmIdentity`,
`jvmStaticBridgeIdentity`, and `functionDeclarationKind: "companion"`.
The `sourceAuthority` attests the saved snapshot and every captured
document. If the Kotlin target is captured, `definitionOrigin` is
`local-kotlin-draft` and `definitionContentSha256` attests its captured
bytes. Otherwise the origin is `local-kotlin-source` and the digest attests
the saved bytes. JDT-proven Java source targets use the ordinary semantic
reply. Existing Java overlay stale refusals apply. An ambiguous binary
origin returns `java.definitionKotlinBinaryAmbiguous`. A document outside
the selected MAIN returns `java.overlay.jvmStaticScopeUnavailable`.
An unproven target returns `java.overlay.jvmStaticDefinitionUnavailable`
without a location.

Discover `javaDraftJvmStaticCompanionFunctionReferences` for Find Usages
from a Java buffer with saved Kotlin callers in the same evaluated MAIN
module. Send `kind: "references"`, `languageId: "java"`,
`kotlinDefinitionToolchain`, and the same Java overlay authority and
selected-document version and SHA-256 used by F12. An optional
`expectedOverlayHash` pins the entire capture. The qualified bridge
descriptors are `(I)I`, `(J)I`, and `(Ljava/lang/String;)I`.

The daemon compiles the saved Kotlin sources against the captured Java
signatures, then binds those Java buffers with JDT against the resulting
Kotlin class pair. The mixed response keeps the Java provider metadata and
adds `sourceSetKind: "main"`, `functionDeclarationKind: "companion"` and
both JVM identities. It reports partial coverage and a digest for each
returned path, based on the captured Java bytes or saved source bytes.
`includeDeclaration` and `limit` use the saved Find Usages semantics.
A stale document or overlay receives the existing Java overlay refusal.
When the mixed proof is unavailable, the response uses the ordinary
Java references contract.

Discover `javaMixedDraftJvmStaticCompanionFunctionReferences` to include
Kotlin documents in that Java references capture. Send the selected Java
anchor even if it matches the saved bytes. Bind it with the same version
and SHA-256. The mixed route uses the existing Java context, generation
and Kotlin toolchain parameters and requires no Kotlin semantic lease.
All captured Kotlin and Java documents must belong to the same evaluated
MAIN. The Kotlin bridge declaration file must retain its saved bytes.

A qualified bridge reply reports `sameModuleMixedDraftCallersAnalyzed: true`
with the Java provider, both JVM identities, partial coverage and hashes
from the effective capture. K2 and JDT use the same image, so a Kotlin peer
edit may change the overload selected at an unchanged Java call. A Java
source target proven in that image uses the ordinary semantic reply shape.
Out-of-scope documents, divergent declaration bytes and stale authority
receive typed refusals.

Discover `javaDraftLocalJavaOverlayReferences` for Find JVM Usages
from the declaration of an ordinary public static Java method or from
one of its Java calls. Send `kind: "references"`, `languageId: "java"`,
`includeSameModuleKotlinCallers: true`, and `kotlinDefinitionToolchain`.
Use the Java context and immutable overlay authority described above,
including the selected Java document and its expected version and
SHA-256. The Java anchor may match its saved bytes. The capture may
contain only Java documents or both Java and Kotlin documents. The
qualified sources belong to the same evaluated, non-generated MAIN
in Maven or Gradle. The request does not need a Kotlin semantic lease.

JDT proves the Java declaration and direct Java call sites. K2 proves
the direct Kotlin callers in the same effective sources. The result keeps
`java-jdt-bindings-v1` and the Java provider metadata and adds
`sameModuleJavaMethodReferencesAnalyzed: true`, `sourceSetKind: "main"`,
one callable `jvmIdentity`, `completeness: "partial"`, and `complete: false`.
Each returned path has an effective-byte digest in
`referenceContentSha256`. A Kotlin use through a proven import alias
has `sourceName` matching its UTF-16 range. `includeDeclaration` adds
the Java declaration at its effective range. The result is deduplicated
and sorted before applying `limit`.

An ordinary Java query with the opt-in absent or false keeps the semantic
Java response. A target outside the qualified public static method
shape uses the ordinary Java fallback when JDT can prove it. The existing
companion route retains its response and takes priority when proven.
The Java overlay stale and scope refusals still apply. A competing
binary origin on the opted-in path returns `kotlin.mixedJavaBinaryAmbiguous`.

Discover `javaSavedLocalJavaMethodReferences` for the same operation on
saved Java and Kotlin sources in the owning MAIN. Send
`kind: "references"`, `languageId: "java"`,
`sourceAuthority.kind: "saved-snapshot"`, `javaContext`,
`kotlinDefinitionToolchain` and `includeSameModuleKotlinCallers: true`.
The Java cursor can select the method declaration or a direct call.
The query binds the saved snapshot and accepts the usual index generation
pin. It uses the requested toolchain without a Kotlin semantic lease.

The partial result keeps the Java provider metadata and attests the
selected Java path and digest in `sourceAuthority`. The callable
identity, `sameModuleJavaMethodReferencesAnalyzed`, Kotlin alias
`sourceName`, and returned-path digests follow the same contract as
the draft operation, based on saved bytes. `includeDeclaration` and
`limit` apply after the compiler joins Java and Kotlin sites.
Ordinary Java fallback and companion priority are preserved. Stale
snapshot, generation, or context authority is refused. Competing Java
class origins return `kotlin.mixedJavaBinaryAmbiguous`.

A separate `javaSavedUpstreamKotlinPropertyDefinition` capability qualifies
a saved direct Java getter or setter invocation in the evaluated direct MAIN
consumer of a Kotlin-only Maven or Gradle MAIN library. Send
`kind: "definition"`, `languageId: "java"`, the saved Java cursor,
`javaContext`, and `kotlinDefinitionToolchain` on either build tool.
The compiler can prove the bindings before the first build. The query
uses the explicit toolchain from the request and does not need a Kotlin
semantic lease.

A ready property response keeps Java JDT provider and source authority
fields. Its provenance binds both compiler projections and the exact
invocation. It adds `definitionOrigin: "upstream-kotlin-source"`,
`definitionContentSha256`, `downstreamMainScope`,
`kotlinPropertyIdentity`, `propertyDeclarationKind: "top-level"`,
`propertyMutability`, and `accessKind: "read"` or `"write"`.
The single UTF-16 location points to the saved Kotlin property name.
The property descriptor is `I`. JDT verifies the getter `()I` and
setter `(I)V` against the Kotlin file facade, independently of
same-spelled Java methods and alternate JVM overloads.

Java declarations retain precedence and their existing response shape.
A visible property accessor ABI that disagrees with the saved sources
returns `java.definitionKotlinBinaryDrift`. Competing classpath origins
return `java.definitionKotlinBinaryAmbiguous`. The provider returns
`java.definitionKotlinPropertyUnqualified` when a property cannot be
resolved safely after the exact branch is selected. Read-only discovery
leaves source and output bytes unchanged. See
[ARC42 requirement evidence](arc42/appendix-requirements.adoc#java-saved-upstream-kotlin-property-definition).

For saved Kotlin sources that call Java, discover
`features.mixedJvmJavaContext: true` on both `intelligence.query` and
`kotlin.diagnostics`. Open the project, synchronize Gradle when applicable,
start `kotlin.semantic.start` with the explicit compiler toolchain and then
obtain `project.context.aggregate` for the returned snapshot hash. Send that
hash, the Kotlin `semanticLease`, the workspace-relative Kotlin `path`, and
`javaContext` with `sdkHome`, `expectedContextHash` and `contextSchemaVersion`
on either request. Definition additionally uses `kind: "definition"`,
`languageId: "kotlin"`, `sourceAuthority: {"kind":"saved-snapshot"}` and the
zero-based UTF-16 position.

For a qualified mixed source set, the read compiles its saved Java sources in
a disposable overlay with annotation processing disabled and passes that
evidence to K2. The definition response joins a compiler-resolved JVM identity
to one source declaration. A qualified Kotlin-only source set uses K2 directly
when it has no visible Java sources and no unqualified workspace classpath
entries. The same request works in both cases. Unknown Java or workspace inputs
retain the typed refusal `kotlin.mixedContextUnavailable`.

Context-bound diagnostics return `contextHash` and `providerSnapshotHash`.
The `javaEvidence` field describes how the compiler evidence was established.

- `saved-source-classes` means K2 used classes built from the saved Java
  sources. `ephemeralClasspathHash` attests those disposable classes.
- `no-java-sources` means the qualified source set used K2 directly.
- `checked-java-consumer` means K2 compiled the Kotlin source set independently
  and the Java compiler then checked the saved caller against those disposable
  Kotlin classes. This route supplies definitions inside Kotlin and omits
  `ephemeralClasspathHash`. It is available when Java-first compilation
  refuses and the reverse order succeeds without workspace classpath inputs.

- `kotlin-errors-before-java` means K2 proved a supported error in saved Kotlin
  before the Java consumer could be checked. The supported forms are named
  initializer type mismatches, unresolved imports and unresolved references that
  remain present after K2 reads the qualified Java sources in the protected overlay.
  Provisional errors resolved by Java source visibility are omitted. At least one
  error must persist, and every remaining error must match the first pass by code,
  message and location. Unknown or newly introduced errors keep the original
  refusal. This result carries diagnostics without Java binary bindings.

When saved Java and Kotlin MAIN depend on each other, K2 first resolves the saved
Java sources in a temporary overlay. If this pass is clean, RefactorKit checks
Java against the temporary Kotlin classes and replays K2 against the resulting
Java classes. A successful replay reports `javaEvidence: "saved-source-classes"`
and permits definitions with exact source bindings before the first build.
A failed Java check or a failed replay keeps the compiler refusal.

If neither order can build an independent first stage or produce a qualified
Kotlin error, the compiler refusal remains. A `ready`
response can include compiler errors from the saved Kotlin source. The selected main
source set may belong to one module of an evaluated Gradle or Maven reactor.
Generated sources, script hosts and editor drafts require separate qualification.

Saved Kotlin/JVM TEST diagnostic and definition reads

Discover `mixedJvmTestSourceSets` on both `kotlin.diagnostics` and
`intelligence.query`. Use the existing saved Kotlin path, semantic lease,
snapshot and evaluated Maven or synchronized Gradle `javaContext`. Use
`kind: "definition"` and a saved UTF-16 cursor for F12. The selected source
may belong to a Gradle TEST source set or an explicitly configured Maven
Kotlin test compilation with the same outputs as the standard Java TEST set.

The read worker takes dependencies from the evaluated TEST classpath.
An ordinary test-only dependency stays outside MAIN diagnostic analysis.
A ready TEST result contains `sourceSetKind: "test"` and `javaEvidence`.
Diagnostics also reports the temporary classpath hash. Definition returns `locations` and `definitionContentSha256` keyed
by the saved destination path. The Java MAIN declaration needs both an exact
JDT binding and a class owner present in the captured MAIN image.

Discover `mixedJvmTestSourceBootstrap` on both methods for TEST reads before
the first build. If the evaluated MAIN output paths have no class files, the
daemon compiles saved Kotlin and Java MAIN with their own evaluated classpaths
in temporary overlays. TEST sees both temporary MAIN class images and its
evaluated dependencies. A ready result from either method reports
`javaEvidence: "saved-main-source-classes"`. Compiled MAIN uses a fingerprint-checked
temporary class image and reports `javaEvidence: "attested-main-output"`. Both paths preserve project output
directories and source bytes.

If required MAIN output paths are missing from the evaluated model, the
methods refuse with `kotlin.testMainOutputsUnavailable`. If temporary MAIN
compilation cannot establish evidence, they refuse with
`kotlin.testMainBootstrapUnavailable` (`failure.code` on diagnostics and
`error.code` on definition). The source bootstrap covers Kotlin and
non-generated Java MAIN in the same source-owning module with regular external
dependencies and no unqualified upstream workspace binaries.

For `intelligence.query` references, discover `mixedJvmMainToTestReferences`.
On a saved public Kotlin MAIN function with exact JVM identity, the daemon can
add Kotlin callers from the same module's qualified TEST source set. It compiles
the test sources against disposable MAIN classes and the evaluated TEST
classpath, including before the first build. MAIN keeps its own classpath.
The coverage flag `sameModuleKotlinTestsAnalyzed` is true when this TEST phase
establishes evidence for the selected function. References remain partial and
each returned destination has its saved `referenceContentSha256`. Existing
qualified MAIN Kotlin and Java references remain in the response.

Discover `mixedJvmTestSourceReferences` on `intelligence.query` for
`kind: "references"` with a saved-snapshot cursor on a Kotlin TEST function
declaration or use. Results contain `sourceSetKind: "test"` and `javaEvidence`
with the same MAIN class authority as TEST diagnostics. They omit
`sameModuleKotlinTestsAnalyzed`, which describes the additional TEST scan for a
MAIN query. Results report `completeness: "partial"` and `complete: false`,
with exact UTF-16 locations and saved `referenceContentSha256`. This cell covers
Kotlin-to-Kotlin occurrences inside the selected module's owning TEST source set.
Use `includeDeclaration` to include the saved TEST declaration. An unqualified
TEST function or unproven TEST usages return `kotlin.testReferencesUnqualified`.
Project-context and MAIN compilation failures carry their existing refusal codes.

Discover saved Kotlin-to-upstream-Java method definitions through
`intelligence.query.features.kotlinSavedUpstreamJavaDefinition`. Send the
same Kotlin `kind: "definition"` query with the saved cursor and evaluated
`javaContext`. This path covers a public static method in one directly
declared Java-only workspace dependency. The provider qualifies its visible
main source roots and compares the FIR JVM callable identity with the saved
JDT declaration. The daemon can compile the relevant saved sources in
disposable overlays before the first Maven or Gradle build. The same clean
compile projection also supports exact definitions in the caller module,
including subsequent queries in the same semantic session.

The response keeps the single destination in `locations` and adds
`definitionOrigin: "upstream-java-source"`, `definitionContentSha256`
(path to saved digest), and `jvmIdentity` with owner, member and descriptor.
Compare the digest with the destination bytes before navigating. Competing
origins refuse with `kotlin.upstreamDefinitionAmbiguous`. If a visible owned
binary has different overload descriptors, access or generic signatures
for the selected method name, the request refuses with `kotlin.upstreamDefinitionStale`.
This comparison qualifies declaration identity and overload signatures.
Unavailable scope or compiler evidence yields a typed refusal.

Discover `intelligence.query.features.kotlinSavedUpstreamKotlinDefinition`
for a saved Kotlin constructor call in the direct evaluated MAIN consumer
of a Kotlin MAIN library. Use the same `kind: "definition"` request. The
ready response reports `definitionOrigin: "upstream-kotlin-source"`,
a single class declaration in `locations`, and a path-to-digest entry in
`definitionContentSha256`. Its `jvmIdentity` reports the bound callable
owner, member `<init>` and descriptor `(I)V`. The provider compiles the
library into temporary classes before the first build and verifies the
consumer's Kotlin binding with that image. A competing origin returns
`kotlin.upstreamKotlinDefinitionAmbiguous`. Visible upstream constructor
signatures that disagree with the saved definition return
`kotlin.upstreamKotlinDefinitionStale`. Local and upstream Java
definitions use their existing paths.

Discover `intelligence.query.features.kotlinSavedUpstreamKotlinTypeDefinition`
for the explicit import and the parameter and return type tokens of the
same Kotlin class. These lookups use the same origin, class declaration
range and digest, with `jvmIdentity.kind: "type"`, an empty `memberName`
and the class descriptor, for example `Lpkg/PublicAnswer;`. The constructor
lookup keeps the callable identity. Both paths verify the visible library
binary against the saved constructor signatures and refuse competing
classpath origins.

When `intelligence.query.features.mixedJvmReferences` is true, the same
saved Kotlin cursor and context can use `kind: "references"`. The target
must be one Kotlin declaration resolved by K2. Set `includeDeclaration`
to control whether the declaration is included and `limit` to bound the
sorted response. The result includes compiler-proven uses from the selected
Kotlin source set and exact Java bindings in saved main sources. A Java binding
is included only when its unique classpath origin is the owning Maven output
or evaluated Gradle output/project JAR, and its class bytes match a fresh
Kotlin compilation. Missing, stale and ambiguous origins omit Java ranges.

When `intelligence.query.features.mixedJvmReferenceContentHashes` is true,
a ready mixed references response includes `referenceContentSha256`. It is a
map from the exact workspace-relative protocol paths in `references` to
lowercase hexadecimal SHA-256 digests from the same saved snapshot.
There is one entry per returned path, including the optional declaration.
Results omitted by the limit do not add entries, and an empty result has
an empty map. Consumers compare the digest to the file bytes before opening
a returned range.

Discover `intelligence.query.features.mixedJvmDownstreamMainTypeReferences`
for saved references at a public Kotlin class declaration in a qualified
MAIN library. The same request can return exact imports, type signatures
and construction sites from one direct evaluated MAIN consumer with Kotlin
and Java callers. A ready response includes `downstreamMainScope` when that
proof succeeds. Its fields are `buildModelProviderId`, `ownerModuleId`,
`ownerSourceSetId`, `consumerModuleId`, `javaSourceSetId` and
`kotlinSourceSetId`. The scope describes the evaluated modules and remains
present when the reference limit truncates their results. The response
reports `complete: false` and `completeness: "partial"`. Local references
can still be returned when the downstream compilation cannot be proven,
with `downstreamMainScope` absent. The operation uses saved authority and
returns UTF-16 locations with saved content hashes. It requires no consent
or refactoring plan.

This response always reports `completeness: "partial"` and `complete: false`.
`total` counts the proven locations before the requested limit. Other Kotlin
source sets, Java imports, unqualified usages and external consumers are
outside this result. It supplies navigation ranges and cannot authorize rename.

Saved public Kotlin/JVM property navigation across one MAIN dependency

Discover `kotlinSavedUpstreamKotlinPropertyDefinition` for a saved Kotlin
read or simple assignment from the direct MAIN consumer to an ordinary
public top-level Kotlin `Int` property in its Kotlin-only library. Use
`kind: "definition"`, `languageId: "kotlin"`, and saved-snapshot authority.
The response returns `definitionOrigin: "upstream-kotlin-source"`, one
UTF-16 declaration in `locations`, and its path-to-digest entry in
`definitionContentSha256`. It supplies `accessKind: "read"` or `"write"`.
The property wire uses `kotlinPropertyIdentity` with `kind: "property"`,
`ownerBinaryName`, `propertyName`, `descriptor: "I"`, and `symbolId`.
It also returns `propertyDeclarationKind: "top-level"` and
`propertyMutability: "val"` or `"var"`.

Discover `mixedJvmDownstreamMainPropertyReferences` for a saved
`kind: "references"` query at the property's declaration in the library.
The same property identity and markers accompany `references`, including
when the result is truncated. Each location reports `accessKind: "read"`
or `"write"`. Direct Java getter and setter invocations use the same
classification. If `includeDeclaration` is true the declaration appears
once with `accessKind: "declaration"`. `referenceContentSha256` covers
exactly the returned paths. The response reports `complete: false`,
`completeness: "partial"`, and `sameModuleKotlinTestsAnalyzed: false`.

A scoped result adds the six-field `downstreamMainScope` for either query.
The evaluated direct MAIN edge qualifies the temporary library and the
reciprocal Java/Kotlin consumer compilation. K2 and JDT scope usages by
exact binding. Custom accessors, alias usages and compound assignments are
outside this cell. A visible library with changed accessor signatures
refuses with `kotlin.upstreamKotlinDefinitionStale`. Competing classpath
origins refuse with `kotlin.upstreamKotlinDefinitionAmbiguous`. A local
references response with no downstream proof omits the scope and property
markers. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-downstream-public-jvm-property-navigation).

Standalone Kotlin scripts

Discover `kotlin.script.query` with `standaloneSavedDiagnostics` or
`standaloneSavedDefinition`. Open the workspace with
`project.open.resolveDependencies: false`. The standalone query binds one
saved `.kts` file from the captured workspace inputs.

The request takes `requestId`, `kind: "diagnostics" | "definition"`,
workspace-relative `path`, `host: "standalone"`, `expectedSnapshotHash`,
and `sourceAuthority` with `kind: "saved-snapshot"`, the same `path`, and the
saved `contentSha256`. Set `toolchain` to the configured absolute
`jdkHome`, `compilerJar`, and `compilerClasspath`. Definition also takes
zero-based UTF-16 `position`. The route uses its own explicit toolchain
and saved authority, independent of Kotlin/JVM build context and semantic
leases.

A ready response echoes `schemaVersion: 1`, `requestId`, `kind`,
`snapshotHash`, `host`, and `sourceAuthority`. It reports
`analysisMode: "k2-psi-frontend-only"` and a `scriptContextHash` that binds
the script path and bytes, the standard host, the Kotlin compiler and
runtime classpath, and the JDK image. Diagnostics include `code`,
`severity`, `message`, and the compiler's `range` when available.
Definition gives one exact same-script function, property, or parameter
location with a `definitionContentSha256` map.

With `standaloneSavedTypeDefinition` or `standaloneDraftTypeDefinition`,
the same `kind: "definition"` also resolves a bound nominal type token,
a supertype token, or a direct constructor call to the exact name range
of a class or interface declared directly in the same script. The ready
response adds `definitionTargetKind: "class" | "interface"` for those
destinations. Function, property, and parameter definitions retain their
existing shape. Nested types, type aliases, and external types are
outside the qualified scope.

The worker stops after Kotlin FIR analysis. The sole semantic classpath
consists of qualified Kotlin stdlib and script runtime plus the selected
JDK. Script bodies stay unevaluated and the worker emits zero classes.
Gradle DSL, file-level script directives including `@file:DependsOn`,
and alternate hosts or receiver configurations return `status: "refused"`
with `error.code` and `error.message`. Common codes are
`kotlin.scriptGradleDslUnsupported`, `kotlin.scriptDirectiveUnsupported`,
`kotlin.scriptHostUnsupported`, `kotlin.scriptAuthorityStale`,
`kotlin.scriptToolchainUnavailable`, and `kotlin.scriptDefinitionUnavailable`.
A stale response can report the daemon's current snapshot hash, while a
ready response attests the requested snapshot. File edits remain outside
this read contract. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-standalone-script-query).

Discover `standaloneDraftDiagnostics` and `standaloneDraftDefinition` for
the same route and kinds on a single unsaved buffer. Keep the workspace
snapshot in `expectedSnapshotHash`, and send the base file digest in
`expectedBaseContentSha256`. Use this draft source authority in the request:

```json
{
  "kind": "immutable-editor-overlay",
  "documents": [{"path": "Demo.kts", "version": 12, "content": "val answer = 42\n"}]
}
```

Supply `expectedDocumentVersion`, `expectedDocumentSha256`, and
`expectedOverlayHash` as request fields. The canonical overlay hash is
SHA-256 of the UTF-8 workspace-relative path, decimal version, and UTF-8
content, with a NUL byte after each field. The sole document path equals
the query path. Coordinates and diagnostic ranges refer to the buffer text.

Ready draft authority contains `kind: "immutable-editor-overlay"`,
`baseSnapshotHash`, `baseContentSha256`, `overlayHash`, and
`documents: [{path, version, contentSha256}]`. The definition digest is the
digest of the buffer. The script context hash binds the overlay and base
snapshot. Snapshot or base drift returns `kotlin.scriptAuthorityStale`,
overlay digest or version mismatch returns `kotlin.scriptOverlayStale`,
and an overlay of the wrong path or size returns
`kotlin.scriptOverlayScopeUnsupported`. Clients compare the attested
version and digest against the current buffer before consuming the result.

For outline, discover `standaloneSavedOutline` or `standaloneDraftOutline`
and send `kind: "outline"` without a position. A ready response gives
`symbols: [{name, kind, range}]` and `truncated`. The records identify
direct script functions and properties in source order, use `function`
or `property` as the kind, and give the exact UTF-16 name range.
Up to 500 records are returned. An empty scope yields an empty list.
Frontend errors return `kotlin.scriptOutlineUnavailable`.

Discover `standaloneSavedTypeOutline` or `standaloneDraftTypeOutline`
before sending `includeTypes: true` with an outline request. This opt-in
adds directly declared classes and interfaces with kinds `class` and
`interface`, in the same source order and under the same limit. Omitting
`includeTypes` or passing false preserves the function/property outline.

For hover, discover `standaloneSavedHover` or `standaloneDraftHover`
and send `kind: "hover"` with a zero-based UTF-16 position. A ready
response gives `hover: {text, range}`, with plain text derived from
resolved Kotlin types and an exact range on the reference under the
cursor. The first scope covers ordinary function, property, and
parameter references bound within the same script. External symbols,
unqualified callable shapes, compiler errors, and positions without a
unique binding return `kotlin.scriptHoverUnavailable`. Both kinds use
the same source authority, context hash, and standalone host limits.

Use `standaloneSavedCompletion` or `standaloneDraftCompletion` for
`kind: "completion"` at the end of a same-script function prefix.
The first scope covers unqualified callees in complete positional call
syntax and a bare initializer prefix for a zero-argument function.
K2 checks up to eight distinct matching names in source order using
temporary in-memory substitutions. Only proven local function bindings
are returned. A ready response has `incomplete: true` and `items`,
which may be empty. Each item has `label`, `detail`, `symbolKind:
"function"`, `insertText`, `insertTextFormat: "plain-text"`,
`replacementRange`, and empty `additionalTextEdits` and
`commitCharacters`. The range covers only the prefix. A bare prefix
inserts the proven zero-argument call. An unsupported position or syntax
returns `kotlin.scriptCompletionUnavailable`.

Use `standaloneSavedSignatureHelp` or `standaloneDraftSignatureHelp` for
`kind: "signatureHelp"` inside a complete, unqualified positional call
to a local script function. The ready result has one entry in
`signatures`, `activeSignature: 0`, and the zero-based
`activeParameter` (null for no parameters). Each signature has a
plain-text `label` and `parameters: [{labelStart, labelEnd}]` with
UTF-16 offsets in the label. Open or ambiguous calls, named or spread
arguments, and external bindings return
`kotlin.scriptSignatureHelpUnavailable`. Both operations take the
same zero-based UTF-16 `position` and use the existing saved or
single-buffer authority. The script body is never evaluated or compiled
to bytecode.

Discover `standaloneSavedReferences` or `standaloneDraftReferences` for
`kind: "references"` with the same source authority and a zero-based
UTF-16 `position`. Select the name in a direct script function declaration
or its name in an unqualified direct call. The response covers only calls
bound by K2 to that exact overload in the selected script. Callable
references, unrelated overloads and other scripts are outside the scope.
Set `includeDeclaration: false` for uses alone. The default includes the
declaration once. `limit` defaults to 100 and accepts 1 through 500.

A ready result gives `coverage: "same-script-kotlin-direct-calls"`,
`complete: false`, `total`, `returned`, `truncated`, and `references`
in source order as `[{path, range}]`. `referenceContentSha256` maps only
returned paths to the digest of the saved file or the attested overlay.
A proven function with no matching uses yields a ready empty list and
empty digest map. Compiler errors or an unproved selection refuse with
`kotlin.scriptReferencesUnavailable`. Existing host and stale-authority
refusals also apply.

Discover `standaloneSavedCallHierarchy` or `standaloneDraftCallHierarchy`
for `kind: "callHierarchy"` with the same source authority and UTF-16
position as references. Set `direction` to `incoming` or `outgoing`.
The optional `limit` caps related functions, defaults to 100, and accepts
1 through 500. A ready response echoes `direction` and gives
`scope: "same-script-kotlin-direct-calls"`, `complete: false`, `total`,
`returned`, `truncated`, and `scopeComplete: !truncated`.

The `root` is `{id, name, location: {path, range}, contentSha256}`.
Each `items` entry has a `method` with the same shape and a
`callSites` array of `{path, range, contentSha256}` on the exact callee
name. All digests refer to the effective script bytes. The root ID and
location agree across both directions under the same authority.
Items are ordered by declaration range and sites by call range.
The provider groups K2-bound immediate calls inside named functions directly
declared by the script. Calls in lambdas, nested functions, classes, default
arguments, or top-level executable statements do not contribute an edge.
References through other files, callable references, and external bindings
are outside the scope. A proven function can have zero edges. A compiler
error or unproved selection returns `kotlin.scriptCallHierarchyUnavailable`
without items.

Discover `standaloneSavedImplementations` or
`standaloneDraftImplementations` for `kind: "implementations"`.
Select a directly declared script interface name or its bound token in
an explicit supertype entry. The result scope is
`same-script-kotlin-direct-implementations`, and every item has relation
`concreteType`. Only directly declared concrete classes with a proven
direct edge to the interface qualify.

Discover `standaloneSavedTypeHierarchy` or `standaloneDraftTypeHierarchy`
for `kind: "typeHierarchy"`. Select a directly declared class or
interface name or its bound token in an explicit supertype entry.
`direction` accepts `supertypes`, `subtypes`, or `both` (the default).
The result echoes the direction and has scope
`same-script-kotlin-type-hierarchy`. K2 follows transitive edges between
the qualified script classes and interfaces, including abstract classes,
and labels them `supertype` or `subtype`. Nested types, type aliases,
external types and other scripts are outside this scope.

Both kinds take the same UTF-16 `position` and source authority. The
`root` and each `items: [{relation, symbol}]` symbol have the same
`{id, name, location, contentSha256}` shape as script Call Hierarchy.
Both return `complete: false`, `scopeComplete: !truncated`, `total`,
`returned`, and `truncated`, with `limit` from 1 through 500 (default
100). A proven empty result is ready with zero items. Compiler errors
and unproved selections refuse with `kotlin.scriptImplementationsUnavailable`
or `kotlin.scriptTypeHierarchyUnavailable`. Existing host and stale
authority refusals also apply.

Saved Kotlin/JVM Find Implementations

Discover `intelligence.query.features.kotlinSavedSnapshotImplementations`.
Use `intelligence.query` with `kind: "implementations"`,
`languageId: "kotlin"`, a saved workspace-relative `.kt` `path`,
zero-based UTF-16 `position` on an interface name or its bound use,
and `sourceAuthority: {"kind": "saved-snapshot"}`. Include `requestId`,
`expectedSnapshotHash`, `expectedIndexGeneration`, `semanticLease`, and
the bound Maven or synchronized Gradle `javaContext`. Optional `limit`
bounds the number of returned results.

Provider `kotlin-k2-fir-direct-implementations-v1` reports named, non-local
concrete Kotlin classes, objects and enums whose direct supertype binds to the
selected Kotlin interface in the same evaluated main source set. The
response uses `root`, `targetKind: "type"`, and
`items: [{relation: "concreteType", symbol: {...}}]`. Each symbol contains
its exact saved declaration `location` and `contentSha256`. Compare that
digest with the destination file before navigating to the range.

The workspace result reports `complete: false`, `completeness: "partial"`
and `scope: "kotlin-source-set-direct-implementations"`. Within that scope
`scopeComplete` is true when the result is untruncated. `total` counts
all proven items in the scope, `returned` counts the items sent, and
`truncated` signals a result limited by the request. Indirect implementations,
Java declarations, binaries, other source sets, local classes and anonymous declarations are
outside this scope.

For a same-module Java/Kotlin source cycle, the lookup can run before the
first build. The bounded compiler first resolves Kotlin against saved Java
sources in an isolated overlay, checks Java against the disposable Kotlin
classes with annotation processing disabled, then obtains the final K2
implementation edges against the source-built Java classes. Owned build
output cannot stand in for either side of the cycle. This path requires the
qualified same-source-set classpath and excludes module descriptors and
unqualified in-workspace binary inputs. It creates no workspace build output.

A completed lookup with no direct implementation returns `status: "ready"`,
`scopeComplete: true`, `total: 0` and `items: []`. A compiler that cannot
supply the analysis returns `status: "refused"` with a typed `error.code`
such as `kotlin.implementationsUnavailable`, and no `items` or completion
claim. An unsupported selection returns `kotlin.implementationsTargetUnsupported`.

Discover `kotlinDraftSameSourceSetImplementations` in MAIN and
`kotlinTestDraftSameSourceSetImplementations` in TEST. Use the same
`implementations` request with an `immutable-editor-overlay`, including
the selected buffer and its expected version and SHA-256. Buffers must
belong to the same evaluated source set. The existing provider ID and
`root`/`items` response apply. Each symbol's `contentSha256` identifies
the effective buffer or saved source for its UTF-16 range. The response
attests the versions and hashes of all captured documents and reports
`sourceSetKind` and, for TEST, `javaEvidence`. A captured edit replaces
the saved source when determining its direct implementations. A stale
overlay or document expectation refuses without navigable items.

The [saved navigation feature](../features/kotlin-jvm-mixed-references.feature)
and [draft assistance feature](../features/kotlin-jvm-draft-assist.feature)
own the executable contract under `REQ-KOTLIN-CAPABILITY-BOUNDARY-001`.
The [ARC42 crosscutting view](arc42/08-crosscutting-concepts.adoc) describes
the shared authority model.

Saved Kotlin/JVM Type Hierarchy

Discover `intelligence.query.features.kotlinSavedSnapshotTypeHierarchy`.
Send `intelligence.query` with `kind: "typeHierarchy"`, `languageId: "kotlin"`,
and a UTF-16 cursor on a saved Kotlin type declaration or a bound type use.
Use the same `requestId`, `path`, `sourceAuthority`, snapshot, index generation,
semantic lease and Maven/Gradle `javaContext` as Find Implementations.
`direction` accepts `supertypes`, `subtypes`, or `both` (the default).
`limit` bounds the response.

Provider `kotlin-k2-fir-type-hierarchy-v1` follows K2-bound inheritance
between named non-local Kotlin types in the selected evaluated main source
set, including abstract classes and interfaces. It follows transitive paths
whose every edge lies in that source set. The mixed-source bootstrap supports
the same clean same-module Java/Kotlin cycles as Find Implementations.

A ready response supplies `root`, `direction`, and `items` containing
`relation: "supertype"` or `"subtype"` and the related `symbol`.
Every symbol carries its saved `location` and `contentSha256`. The scope
is `kotlin-source-set-type-hierarchy`, with `scopeComplete: true` for an
untruncated result in the requested directions. `total` counts the scoped
results before limiting, even when `returned` is smaller. `complete: false`
and `completeness: "partial"` describe workspace coverage. Paths through
different source sets, Java types, binaries and anonymous or local
declarations are outside this source hierarchy.

An isolated type can return `ready`, `scopeComplete: true` and `items: []`.
Missing evidence returns `refused` with a typed code such as
`kotlin.typeHierarchyUnavailable`. Unsupported selections return
`kotlin.typeHierarchyTargetUnsupported`. Refusals carry no `items`.
Discover `kotlinDraftSameSourceSetTypeHierarchy` in MAIN and
`kotlinTestDraftSameSourceSetTypeHierarchy` in TEST for the same hierarchy
over an `immutable-editor-overlay`. Supply the selected buffer's expected
version and SHA-256. The response retains the saved provider, scope,
direction and `root`/`items` fields, with each symbol hash computed from
the effective draft or saved bytes. Captured buffers must share the owning
source set. Overlay authority attests all buffer versions and digests, and
a stale or out-of-scope overlay refuses without hierarchy items.

The [navigation feature](../features/kotlin-jvm-mixed-references.feature)
owns executable coverage under `REQ-KOTLIN-CAPABILITY-BOUNDARY-001`.
The [ARC42 crosscutting view](arc42/08-crosscutting-concepts.adoc) describes
the shared authority model.

Saved Kotlin TEST structural navigation

Discover `kotlinSavedTestImplementations`, `kotlinSavedTestTypeHierarchy` and
`kotlinSavedTestCallHierarchy` on `intelligence.query`. These use the same
saved-snapshot requests and result fields as MAIN, with `sourceSetKind: "test"`
and `javaEvidence` identifying the isolated TEST projection and its MAIN class
evidence. Before the first build, the daemon uses temporary classes built from
saved MAIN. Implementation, hierarchy and call items are restricted to exact
bindings inside the selected module's owning Kotlin TEST compilation.
`complete` remains false. An empty qualified result has `status: "ready"`,
`scopeComplete: true` and zero items. A refusal carries no item coverage.

Saved Kotlin/JVM Call Hierarchy

Discover `intelligence.query.features.kotlinSavedSnapshotCallHierarchy`.
Send `intelligence.query` with `kind: "callHierarchy"`,
`languageId: "kotlin"` and `direction: "incoming"` or `"outgoing"`.
Select a named function declaration or a compiler-bound use in a saved
`.kt` file. Use the same `requestId`, `path`, UTF-16 `position`,
`sourceAuthority`, snapshot, generation, semantic lease and bound Maven
or Gradle `javaContext` as Type Hierarchy. Optional `limit` caps the
number of related functions.

Provider `kotlin-k2-fir-call-hierarchy-v1` groups explicit calls between
named top-level or member functions by the exact FIR-bound declaration.
The scope is `kotlin-source-set-direct-calls` in the evaluated main Kotlin
source set. The scope covers direct named calls in named function bodies,
including qualified calls and imported function aliases. It excludes constructors, callable
references, implicit operators, calls in anonymous or local functions and
property accessors, and calls through Java, binaries or other source sets.
For virtual calls the relation is to the statically resolved declaration.
The same-module mixed bootstrap works before the first build.

A ready response supplies `root`, `direction` and `items`. Each item includes
`method` with the function's exact saved name range and `contentSha256`,
`methodIdentity` with schema `kotlin-callable-binding-identity-v1` and the
verified JVM identity, and `sourceNavigation.status: "available"`.
Each `callSites` entry contains `path`, an exact UTF-16 range on the callee
name, and `contentSha256` for the file containing that call. A single related
function can have multiple call sites. Compare each digest with the file
bytes before navigating. `total` counts related functions before limiting.
`scopeComplete` is true when the result is untruncated in the requested
direction. `complete: false` and `completeness: "partial"` describe the
workspace coverage.

A completed search can return `ready` with `items: []`. Insufficient evidence
returns `refused` with a typed status such as
`kotlin.callHierarchyUnavailable`; an unsupported target returns
`kotlin.callHierarchyTargetUnsupported`. Refusals carry no `items`.
Discover `kotlinDraftSameSourceSetCallHierarchy` in MAIN or
`kotlinTestDraftSameSourceSetCallHierarchy` in TEST. Send the same
`incoming` or `outgoing` query with an `immutable-editor-overlay` and the
expected selected-buffer version and SHA-256. The provider, direction,
scope, `root` and `items` fields are shared with the saved form.
Hashes on methods and call sites identify their effective draft or saved
bytes. `sourceAuthority` attests every captured buffer, with `sourceSetKind`
and TEST `javaEvidence` in the result. A buffer change replaces that file's
calls, so removing one site can leave its caller and other sites in the
result. A stale authority or document outside the selected source set
refuses without items.

The [saved navigation feature](../features/kotlin-jvm-mixed-references.feature)
and [draft assistance feature](../features/kotlin-jvm-draft-assist.feature)
own executable coverage under `REQ-KOTLIN-CAPABILITY-BOUNDARY-001`.

Kotlin draft assistance is discovered independently on
`intelligence.query` through `kotlinImmutableEditorOverlayCompletion`,
`kotlinImmutableEditorOverlayHover` and `kotlinImmutableEditorOverlaySignatureHelp`.
Use the bound Maven or Gradle context and active Kotlin semantic lease, the
saved `expectedSnapshotHash`, the workspace-relative Kotlin `path` and the
UTF-16 `position`. Supply `sourceAuthority.kind: "immutable-editor-overlay"`
and its versioned Kotlin documents with full unsaved content. Replies echo
the overlay hash, the versions and per-document SHA-256 digests. The client
compares that identity to its current buffers before presenting the result.
Stale workspace, context, index or lease requests return a typed refusal.

For an unqualified call with simple positional arguments, completion replaces
a prefix using candidates declared in the edited Kotlin documents qualified by
the advertised overlay scope. Closed-call
signature help reports the active argument and exact parameter-label spans
for a K2-resolved function with explicit simple types. Hover on such a
function reports its signature and exact name range.

Additional features have independent discovery flags.

- `kotlinDraftOpenCallSignatureHelp` qualifies the cursor just after the opening
  parenthesis or after a comma, with preceding positional literals on one
  line and an optional closing parenthesis inserted by the editor. The
  provider checks a temporary continuation and requires its binding to agree
  with a unique Kotlin source declaration. It refuses same-name overloads
  in the candidate catalogue. The signature describes the verified
  continuation and can change when the user enters another argument.
- `kotlinDraftOpenCallInferredInitializerSignatureHelp` qualifies the same
  open-call shape after a comma in a property initializer with an inferred
  type. A fallback builds the declaration catalogue when the temporary
  placeholder would otherwise infer `Nothing`. The provider still compiles
  the completed call and verifies its binding. With multiple documents,
  also require `kotlinDraftSameSourceSetOverlaySignatureHelp`.
- `kotlinDraftReceiverCompletion` qualifies the end of a line after a simple
  receiver, a dot and an optional prefix. It tests up to four zero-argument
  Kotlin source functions and returns only exact call bindings. The
  replacement range excludes the receiver and dot, and insertion includes
  the parentheses.
- `kotlinDraftJvmBindingHover` reports the exact token of a compiler-proven
  external JVM type or callable. Plain text contains the binary type name
  or the binary owner, callable name and JVM descriptor.

Completion reports `incomplete: true` and can return an empty list.
Named arguments, general receiver chains and enumeration of binary JVM
members are outside this qualification. Requests are read-only and carry
no authority to apply edits.

### Kotlin TEST draft assistance

Discover `kotlinTestDraftCompletion`, `kotlinTestDraftHover` and
`kotlinTestDraftSignatureHelp` on `intelligence.query`. The overlay documents
must all belong to the selected Kotlin TEST compilation in one module.
The compiler uses that TEST classpath and saved MAIN classes. It uses
temporary classes built from saved MAIN before the first build.
Completion covers the existing compiler-checked source-function shapes.
Hover also covers proven JVM callables from MAIN and TEST dependencies.
Signature help uses a bound Kotlin declaration and a checked call or continuation.

Replies add `sourceSetKind: "test"` and `javaEvidence` with
`"saved-main-source-classes"` or `"attested-main-output"`. They attest the
overlay, document versions and content hashes. For a request-side guard, supply
both `expectedDocumentVersion` and `expectedDocumentSha256`.
A mismatch returns `kotlin.draftAuthorityStale`. Match the reply to the current
buffer identity again before using its results.

### Kotlin draft diagnostics

Discover `kotlinImmutableEditorOverlayDiagnostics` and
`kotlinTestDraftDiagnostics` on `intelligence.query`. Send
`kind: "diagnostics"`, `languageId: "kotlin"`, the bound Java context,
active Kotlin lease, expected saved snapshot and index generation, and the
workspace-relative Kotlin `path`. Include the selected Kotlin document in
`sourceAuthority.kind: "immutable-editor-overlay"`, with its full buffer
text, `expectedDocumentVersion`, and `expectedDocumentSha256`. The request
is document-wide and needs no cursor. A version or digest mismatch returns
`kotlin.draftAuthorityStale` before analysis.

A ready response with `providerId: "kotlin-k2-draft-assist-v1"` and
`coverage: "compiler-diagnostics"` echoes the path and the overlay
attestation. Each `items` entry carries severity, code, message, location
and `locationPrecision`. Locations use zero-based UTF-16 and an exclusive
end. `exact-range` uses both K2 endpoints. `line-only` retains the compiler's
reported point when its end is unavailable. The response reports `total`,
`returned`, and `truncated`. If the `limit` cuts off results,
`truncated: true` and `complete: false` indicate partial coverage. A complete
result with `items: []` clears diagnostics only for that attested version
and digest. Match the response to the current buffer before updating
markers or clearing them.

TEST retains the owning classpath and reports `sourceSetKind: "test"`
with the same `javaEvidence` values as TEST completion and hover. MAIN
analysis uses its own source set and classpath. Both project files and
build outputs stay intact. A compiler error outside the selected draft
returns `kotlin.draftDiagnosticsScopeIncomplete`.

### Kotlin drafts in the same source set

Discover `intelligence.query.features.kotlinDraftMainDependencyDiagnostics`
for diagnostics from a Kotlin MAIN consumer with draft documents from one
direct evaluated Kotlin-only MAIN dependency. Send the same versioned
`immutable-editor-overlay` request with documents from both source sets
and select the consumer document. The daemon compiles the library draft
into a temporary JAR and supplies it to K2 when diagnosing the consumer
draft. The response adds a flat `draftMainDependencyScope` with the same
module and source-set fields as `downstreamMainScope`. The existing overlay
hash and all document versions and digests attest both drafts. A document
from a peer or another source set returns `kotlin.draftSourceSetScopeUnavailable`.
An unproven dependency image returns `kotlin.draftMainDependencyUnavailable`.
The qualified cell uses consumer Kotlin that can compile independently of
local Java. This capability applies to diagnostics.

Discover `intelligence.query.features.kotlinDraftMainDependencyCompletion`
for completion at the end of a simple receiver member prefix, such as
`answer.va`, in the same consumer overlay scope. Include a UTF-16 position
and the selected document's expected version and SHA-256. The provider
uses the library draft's public zero-argument functions as candidates and
recompiles the proposed call in the consumer to verify its JVM binding.
The ready response uses the existing completion items and adds
`draftMainDependencyScope`. For example, a verified candidate can return
`label: "value"` and `insertText: "value()"` over the prefix range.
The response attests both documents. A stale expected overlay or selected
document returns `kotlin.draftAuthorityStale`. A dependency or receiver
that cannot be compiled returns `kotlin.draftMainDependencyUnavailable`.

Discover `kotlinDraftMainDependencyHover` and
`kotlinDraftMainDependencySignatureHelp` for reads in the same direct MAIN
dependency overlay. Send the selected consumer version and digest. Hover
returns the K2-bound member's signature in `contents` and its UTF-16 token
range. Signature help returns one `signatures` entry, UTF-16 parameter
label offsets, and a zero-based `activeParameter` for supported positional
calls. An incomplete call immediately after the opening parenthesis or a
comma requires a unique library declaration and a K2-verified continuation.
The result uses the names from the current library draft, even when the JVM
descriptor is unchanged. An unsupported or ambiguous call returns
`kotlin.draftShapeUnsupported`. Both operations attest the overlay and return
`draftMainDependencyScope`.

Discover `kotlinDraftMainDependencyAddMissingImport` for `kind: "quickFix"`
with the same dependency overlay. The selected consumer version and digest
are required. This cell supports a public top-level class declared in a
library buffer, used as an unresolved type in a simple Kotlin property
declaration in the consumer. K2 verifies the imported and fully qualified
forms against the same library image and compares the other references.
The response includes `draftMainDependencyScope` and one
`kotlin.addMissingImport` action with `writeAuthority: "editor-buffer"`.
For LF, the empty range at zero-based `(1,0)` can insert
`"\nimport pkg.DraftOnlyPayload\n"`. The action uses
the attested overlay versions and hashes. A removed or unproven type
returns `kotlin.missingImportUnavailable`. Competing candidates return
`kotlin.missingImportAmbiguous`.

Discover `kotlinDraftMainDependencyDefinition` for `kind: "definition"`
with the same direct MAIN dependency overlay. Send the selected consumer
version, digest, and UTF-16 position on a Kotlin member call. The ready
response includes `definitionOrigin: "upstream-kotlin-draft"`,
`draftMainDependencyScope`, and one `locations` entry whose range
selects the declaration name in the captured library buffer. Its path
appears in `sourceAuthority.documents` with that buffer's version and
digest. The response also returns the bound `jvmIdentity` with
`kind: "callable"`, `ownerBinaryName`, `memberName`, and `descriptor`.
An unresolved or unproven call returns `kotlin.draftDefinitionUnavailable`.
A stale expected document or overlay returns `kotlin.draftAuthorityStale`.
An unrelated overlay document returns `kotlin.draftSourceSetScopeUnavailable`.

Discover `kotlinDraftSavedUpstreamKotlinDefinition` for a MAIN consumer
draft calling a saved public top-level Kotlin function in its direct MAIN
dependency. The selected buffer can be the only overlay document. K2
proves the callable against the library image and checks visible upstream
signatures. A saved target returns `definitionOrigin: "upstream-kotlin-saved"`
and `definitionContentSha256` keyed by the single library location. The
result keeps `draftMainDependencyScope` and the JVM callable identity.
When the library buffer is captured, its declaration and range take
precedence under `upstream-kotlin-draft`. A captured edit that removes
the target refuses navigation.

Discover `kotlinDraftSameSourceSetReferences` for Find Usages on a top-level
Kotlin function or a compiler-resolved use in the owning MAIN source set.
Send `kind: "references"` with the same immutable editor authority, a UTF-16
cursor and the expected selected-document version and digest. Set
`includeDeclaration: false` to return uses only. The default includes the
declaration. `limit` bounds the sorted UTF-16 `references` array, with
`total`, `returned` and `truncated` as for saved references.
`referenceContentSha256` maps each returned path to the digest of its
effective draft or saved content. A captured buffer replaces its saved
copy, including when the buffer removes a call. Check all the attested
buffer versions and digests before using the ranges. The coverage is
partial and limited to the owning Kotlin MAIN source set. An unproven
target or scope refuses without reference data.

The existing saved and draft definition and references routes also cover
direct calls to top-level Kotlin extension overloads in a mixed MAIN source
set. The selected receiver participates in the K2 binding. In the qualified
Maven and Gradle cases, `score` on `String` and on `Int` stays distinct from
a regular `score(Boolean)`. Draft definition returns the existing callable
`jvmIdentity` with the receiver as the leading JVM parameter. References
retain partial coverage and attest the effective content of every returned
path. Use the existing mixed saved navigation and same-source-set draft
discovery flags for these reads.

Discover `kotlinTestDraftSameSourceSetReferences` for the equivalent read in
the owning Kotlin TEST source set. The response reports `sourceSetKind: "test"`
and `javaEvidence` as `saved-main-source-classes` before a build or
`attested-main-output` when current MAIN output is present. The analyzer uses
the isolated TEST compile classpath. Overlaying a MAIN file or a different
module refuses, and only locations in the selected TEST source set are returned.

Discover `kotlinDraftSameSourceSetMemberReferences` in MAIN or
`kotlinTestDraftSameSourceSetMemberReferences` in TEST for methods declared
in an ordinary top-level Kotlin class in the owning source set. Point to the
method name in its declaration or at a compiler-resolved call. The response
uses the same wire fields and partial coverage as the top-level function
route. K2 selects a single overload and only returns occurrences bound
to that declaration, including when a companion draft removes a call.

Discover `kotlinDraftSameSourceSetCompanionFunctionReferences` for calls
to an ordinary Kotlin companion overload in the owning MAIN source set.
Send `kind: "references"` with the immutable overlay and put the UTF-16
cursor on the declared name or on an explicit receiver call, such as
`Answer.score(41)`. The qualified signatures take one `Int` or `String`
and return `Int`. Discover `kotlinTestDraftSameSourceSetCompanionFunctionReferences`
for the same read in the owning TEST source set. A ready result adds `functionDeclarationKind: "companion"`
and the exact callable `jvmIdentity`. It also reports `sourceSetKind: "main"`,
`complete: false`, `references`, `referenceContentSha256`, `total`, `returned`,
and `truncated` with the regular overlay attestation. A TEST response uses
`sourceSetKind: "test"` and reports `javaEvidence: "saved-main-source-classes"`
before the first build or `"attested-main-output"` with current MAIN outputs.
Its overlay may only contain buffers owned by the same TEST source set.
A MAIN or peer buffer returns `kotlin.testDraftScopeUnavailable`.
A captured buffer supersedes its saved copy. `includeDeclaration` can add the declaration once.
Overloads, instance methods and other companion owners are distinct. The
qualified scope covers explicit Kotlin calls in the selected source set.
Selecting a callable reference or an unqualified call returns
`kotlin.draftReferencesUnavailable`.
Stale overlay authority returns `kotlin.draftAuthorityStale`.

Discover `kotlinDraftSameSourceSetTypeReferences` in MAIN or
`kotlinTestDraftSameSourceSetTypeReferences` in TEST for a top-level Kotlin
class with a single explicit primary `Int` constructor in the owning
source set. A cursor on the class declaration, an explicit import or type
annotation, or a proven construction selects the same class identity.
Responses combine compiler-bound imports, type references and
constructions, with at most one result per range. With `includeDeclaration`,
the class name is included once. The same result and authority fields apply.

Discover `kotlinDraftSameSourceSetPropertyReferences` in MAIN or
`kotlinTestDraftSameSourceSetPropertyReferences` in TEST for reads of an
ordinary top-level Kotlin `val` in the owning source set. Select its
declaration name or a compiler-resolved read. `references` and
`referenceContentSha256` use the same effective source and authority
rules as other draft references. `includeDeclaration` adds the
declaration once. Reads of same-named members with different K2 bindings
are excluded. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-property-references).

Discover `kotlinDraftSameSourceSetMemberPropertyReferences` in MAIN or
`kotlinTestDraftSameSourceSetMemberPropertyReferences` in TEST for an
initialized `val` declared in the body of an ordinary top-level class.
Select the declaration name or a qualified read whose binding K2 proves.
The same partial coverage, ranges, digests and overlay authority apply.
The search excludes homonyms with a different declaration identity.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-member-property-references).

Discover `kotlinDraftSameSourceSetConstructorPropertyReferences` in MAIN
or `kotlinTestDraftSameSourceSetConstructorPropertyReferences` in TEST
for the qualified primary-constructor `val` shape described below. Select
the property name in the primary constructor or an explicit K2-bound read.
At the shared declaration token the query selects the property identity.
Named constructor argument labels retain a separate parameter identity.
The same partial coverage, overlay authority and digests apply.
`includeDeclaration` includes the shared declaration range once.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-constructor-property-references).

Discover `kotlinDraftSameSourceSetMutablePropertyReferences` in MAIN or
`kotlinTestDraftSameSourceSetMutablePropertyReferences` in TEST for a
qualified class-body `var`. Select the declaration, a qualified read or
the left-hand side of a simple assignment. The response includes
`propertyDeclarationKind: "member"` and `propertyMutability: "var"`.
Each returned location adds an `accessKind` of `read`, `write` or
`declaration`. The declaration is included once if requested. The same
overlay and per-path digest rules apply. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-mutable-property-references).

Discover `kotlinDraftSameSourceSetReadWritePropertyReferences` in MAIN or
`kotlinTestDraftSameSourceSetReadWritePropertyReferences` in TEST to include
qualified `+=` and prefix or postfix `++` and `--` on the same class-body
`Int` property. Select the property name in an update, a simple access
or its declaration. Each proven update adds one location with
`accessKind: "read-write"`. K2 must identify the same property as the
assignment target and bind the operator to the standard `Int` method.
Unsupported updates, including `plusAssign` and overloaded operators,
refuse when selected and are omitted from the partial results.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-read-write-property-references).

Discover `kotlinDraftSameSourceSetMutableConstructorPropertyReferences`
in MAIN or `kotlinTestDraftSameSourceSetMutableConstructorPropertyReferences`
in TEST for a primary-constructor `var` with implicit accessors. Select the
shared declaration name, a qualified read or a simple assignment target.
The result reports `propertyDeclarationKind: "constructor"` and
`propertyMutability: "var"`. Locations carry `accessKind: "read"`,
`"write"` or `"declaration"`. K2 binds named constructor arguments to the
parameter identity, so they are excluded. The declaration is included
once if requested. The same overlay and per-path digests apply.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-mutable-constructor-property-references).

Discover `kotlinDraftSameSourceSetReadWriteConstructorPropertyReferences`
in MAIN or `kotlinTestDraftSameSourceSetReadWriteConstructorPropertyReferences`
in TEST for `+=` with an `Int` operand and prefix or postfix `++` or
`--` on that primary-constructor `Int var`. Each update contributes
one location on the property name with `accessKind: "read-write"`.
FIR must prove both the property assignment and the standard `Int` operator.
Simple accesses retain their existing labels and named argument labels
remain excluded. Unsupported compounds, including `plusAssign` and
overloaded operators, refuse when selected and are omitted from partial
results. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-read-write-constructor-property-references).

Discover `kotlinDraftSameSourceSetMutableTopLevelPropertyReferences` in MAIN
or `kotlinTestDraftSameSourceSetMutableTopLevelPropertyReferences` in TEST
for a top-level `var` with an initializer and implicit accessors.
Select its declaration, a bound read or a simple assignment target.
The response returns `propertyDeclarationKind: "top-level"` and
`propertyMutability: "var"`. References carry `accessKind: "read"` or
`"write"`, with `"declaration"` included once if requested.
Discover `kotlinDraftSameSourceSetReadWriteTopLevelPropertyReferences`
or `kotlinTestDraftSameSourceSetReadWriteTopLevelPropertyReferences` for
the same property when FIR proves an `Int` update through `+=`, prefix
or postfix `++`, or prefix or postfix `--`. Each supported update
contributes a single `"read-write"` location. Results remain partial
and use the effective overlay and per-path digests. Class members with
the same name are distinguished by their compiler identity. An unsupported
compound is omitted from the results and refuses when selected.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-mutable-top-level-property-references).

Discover `kotlinDraftDownstreamMainTypeReferences` for a Kotlin MAIN class
declared in the captured library buffer and used by one direct evaluated
MAIN consumer. Include at least one Kotlin buffer from each source set.
The library is Kotlin-only and the consumer Kotlin must compile against its
temporary library image. A ready response includes references from both MAIN
source sets, partial coverage and `draftMainDependencyScope` with the
evaluated owner and consumer IDs. Hashes identify the effective draft or
saved content for each returned path. A document outside the pair returns
`kotlin.draftSourceSetScopeUnavailable`. An unproven dependency or class
image returns `kotlin.draftMainDependencyUnavailable`.

Discover `kotlinDraftSameSourceSetPropertyDefinition` in MAIN or
`kotlinTestDraftSameSourceSetPropertyDefinition` in TEST to navigate from
a read of an ordinary top-level `val` to its declaration name. The
response uses the same saved and draft origins and overlay authority as
other local Kotlin definitions. A saved target includes
`definitionContentSha256`. The property response carries
`kotlinPropertyIdentity` with `kind: "property"`, `ownerBinaryName`,
`propertyName`, `descriptor` and `symbolId`. The descriptor is the JVM
property type, such as `I` for `Int`. The property response omits
`jvmIdentity`. The qualified declaration has an initializer and default
accessors and excludes extensions, delegated properties and custom getters.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-property-definition).

Discover `kotlinDraftSameSourceSetMemberPropertyDefinition` in MAIN or
`kotlinTestDraftSameSourceSetMemberPropertyDefinition` in TEST for a
qualified read of the same class-body property. The result has
`propertyDeclarationKind: "member"`. In `kotlinPropertyIdentity`,
`ownerBinaryName` identifies the declaring JVM class and `descriptor`
is the property type. The saved and draft origin, name range and authority
follow the top-level property contract. This scope covers initialized
class-body properties with default accessors. Constructor properties,
overrides, custom accessors, delegated and extension properties are outside
that scope. The top-level property response continues to omit the marker.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-member-property-definition).

Discover `kotlinDraftSameSourceSetConstructorPropertyDefinition` in MAIN
or `kotlinTestDraftSameSourceSetConstructorPropertyDefinition` in TEST
for a qualified read of a `val` declared in the primary constructor of a
top-level Kotlin class. The result uses `propertyDeclarationKind: "constructor"`
and returns the range of the parameter-property name. The JVM owner, property
descriptor, source digest and overlay authority follow the other property
results. The qualified shape has the standard accessor and excludes
ordinary parameters, `var`, overrides, annotated properties and varargs.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-constructor-property-definition).

Discover `kotlinDraftSameSourceSetMutablePropertyDefinition` in MAIN or
`kotlinTestDraftSameSourceSetMutablePropertyDefinition` in TEST for a
qualified read or simple assignment to a class-body `var` in the owning
source set. The result adds `propertyMutability: "var"` alongside
`propertyDeclarationKind: "member"`. The JVM identity, effective name
range and saved or draft authority follow the other property definition
results. This scope requires an initializer and implicit getter and
setter. Delegation, overrides and custom accessors are outside the
qualified scope. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-mutable-property-definition).

Discover `kotlinDraftSameSourceSetReadWritePropertyDefinition` in MAIN or
`kotlinTestDraftSameSourceSetReadWritePropertyDefinition` in TEST for the
same proven `Int` updates. The definition result adds
`accessKind: "read-write"` alongside `propertyDeclarationKind: "member"`
and `propertyMutability: "var"`. The declaration range, identity, saved
digest and overlay authority follow the existing mutable-property
response. Simple reads and assignments retain their existing response.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-read-write-property-definition).

Discover `kotlinDraftSameSourceSetMutableConstructorPropertyDefinition`
in MAIN or `kotlinTestDraftSameSourceSetMutableConstructorPropertyDefinition`
in TEST for a qualified read or a simple assignment to a primary-constructor
`var` with implicit accessors in a top-level class. The result reports
`propertyDeclarationKind: "constructor"` and `propertyMutability: "var"`.
A read and write resolve to the same JVM identity and the name range in
the effective saved or draft source. Named argument labels, ordinary
parameters and unsupported compound updates refuse. The existing
source authority and TEST separation apply.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-mutable-constructor-property-definition).

Discover `kotlinDraftSameSourceSetReadWriteConstructorPropertyDefinition`
in MAIN or `kotlinTestDraftSameSourceSetReadWriteConstructorPropertyDefinition`
in TEST for the same supported updates on the primary-constructor `Int var`.
The result adds `accessKind: "read-write"` alongside
`propertyDeclarationKind: "constructor"` and `propertyMutability: "var"`.
The property identity, name range and saved or draft authority follow
the mutable-constructor response. Simple accesses retain their existing
response. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-read-write-constructor-property-definition).

Discover `kotlinDraftSameSourceSetMutableTopLevelPropertyDefinition`
in MAIN or `kotlinTestDraftSameSourceSetMutableTopLevelPropertyDefinition`
in TEST for a read or simple assignment of a top-level `var` with an
initializer and implicit accessors. The response adds
`propertyDeclarationKind: "top-level"` and `propertyMutability: "var"`
and reports the property name range from the effective saved or draft
declaration. `kotlinPropertyIdentity` identifies the file facade, property
name and JVM type descriptor. Existing top-level `val` responses keep
their wire format.
Discover `kotlinDraftSameSourceSetReadWriteTopLevelPropertyDefinition`
or `kotlinTestDraftSameSourceSetReadWriteTopLevelPropertyDefinition` for
the same proven `Int` updates described for references. The response adds
`accessKind: "read-write"` only for such an update.
Delegation, custom accessors, `plusAssign` and overloaded operators
are outside this coverage. The existing overlay, saved digest and TEST
authority apply.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-draft-mutable-top-level-property-definition).

Discover `kotlinDraftSavedUpstreamJavaDefinition` for a Kotlin MAIN
draft calling a public static method in its direct Java-only MAIN
dependency. The response uses `upstream-java-saved` and returns one
location, the matching JVM callable, `definitionContentSha256` for the
saved Java file, and `draftMainDependencyScope` for the evaluated
consumer and owner. A competing class or output that disagrees with the
saved signatures returns `kotlin.upstreamDefinitionAmbiguous` or
`kotlin.upstreamDefinitionStale`.

Discover `kotlinDraftSameSourceSetDefinition` for calls to a top-level
Kotlin function in a captured buffer of the same MAIN source set. Send
`kind: "definition"` with the selected document version, digest, and
UTF-16 position. Include the declaration's buffer when it differs from the
selected buffer. The response carries the same callable `jvmIdentity`
and single `locations` entry, with
`definitionOrigin: "same-source-set-kotlin-draft"` and no dependency scope.
The returned range selects the name in the attested draft.

Discover `kotlinTestDraftSameSourceSetDefinition` for the equivalent query
in an owning Kotlin TEST source set. The result keeps the local definition
origin and adds `sourceSetKind: "test"` and `javaEvidence` attesting either
temporary classes compiled from MAIN sources or verified MAIN build output.
All captured buffers must belong to the selected TEST source set. A MAIN
or peer buffer returns `kotlin.testDraftScopeUnavailable`.

Discover `kotlinDraftSameSourceSetSavedDefinition` in MAIN or
`kotlinTestDraftSameSourceSetSavedDefinition` in TEST to navigate from a
draft call to a saved top-level Kotlin function in the same source set.
When the destination is absent from the overlay, the result uses
`definitionOrigin: "same-source-set-kotlin-saved"` and gives its saved
UTF-8 content digest in `definitionContentSha256`, keyed by the location's
path. If the destination is captured in the overlay, the current draft
supplies the declaration and range under the draft origin. A captured
edit that removes the binding returns `kotlin.draftDefinitionUnavailable`.

Discover `kotlinDraftSameSourceSetMemberDefinition` in MAIN or
`kotlinTestDraftSameSourceSetMemberDefinition` in TEST for explicit
receiver calls such as `LocalAnswer().render(7)`. K2 selects the overload
and proves its JVM owner, member name, and descriptor. The destination
can be a saved file or a captured buffer of the same source set. It has
the corresponding origin and authority from the contracts above.

Discover `kotlinDraftSameSourceSetCompanionFunctionDefinition` for
explicit draft calls such as `Answer.score(41)` in the owning MAIN
source set. Discover `kotlinTestDraftSameSourceSetCompanionFunctionDefinition`
for the same read in the owning TEST source set. Send `kind: "definition"` with the same
`immutable-editor-overlay` authority. The qualified signatures take one
`Int` or `String` and return `Int` from an ordinary companion of a top-level
class. A ready companion response adds `functionDeclarationKind: "companion"`
and a callable `jvmIdentity` with the exact companion owner (for example,
`pkg.Answer$Companion`) and descriptor (`(I)I` or
`(Ljava/lang/String;)I`). The single UTF-16 location selects the function name.
A saved destination uses `same-source-set-kotlin-saved` and supplies
`definitionContentSha256`. A captured destination uses
`same-source-set-kotlin-draft` and its version and digest come from
`sourceAuthority.documents`. A missing binding or a callable reference
returns `kotlin.draftDefinitionUnavailable`.
A stale overlay returns `kotlin.draftAuthorityStale`. The TEST variant also
reports `sourceSetKind: "test"` and the current `javaEvidence`, and refuses
MAIN or peer overlay documents with `kotlin.testDraftScopeUnavailable`.
Saved definitions and saved references retain their existing contract.

Discover `kotlinDraftSameSourceSetJvmStaticCompanionFunctionDefinition` and
`kotlinDraftSameSourceSetJvmStaticCompanionFunctionReferences` for Kotlin
drafts in the owning MAIN source set. Both `Answer.score(41)` and
`Answer.Companion.score(41)` select the public companion declaration with
descriptor `(I)I`. K2 proves the callable binding. The compiler also
verifies the annotation in the emitted class and checks that the outer
public static method delegates to the exact companion method. In addition
to `functionDeclarationKind: "companion"`, a ready result carries
`jvmIdentity` for the companion callable and `jvmStaticBridgeIdentity`
for the matching static callable in the outer class. The fields use the
same callable schema and attest different JVM owners. Origins, UTF-16
locations, digests and overlay authority use the existing companion
contracts. Find Usages reports partial Kotlin coverage in the owning
MAIN source set. A callable without verified bridge evidence returns the
existing typed draft refusal.

Discover `mixedJvmDraftJvmStaticCompanionFunctionReferences` to include
direct saved Java invocations in the Kotlin draft Find Usages response.
The request uses the same Kotlin overlay, cursor and MAIN scope. The
companion declaration file must match its saved content. The daemon
compiles the effective Kotlin buffers with the saved Java sources in
temporary storage and requires JDT to bind Java invocations to the
exact bridge emitted for that image. Existing project bytecode, when
present for the bridge, must agree with the compiled pair.

A response with `sameModuleSavedJavaCallersAnalyzed: true` includes the
attested Java invocations in the same partial result as the Kotlin ones.
The companion and bridge identities and Kotlin overlay authority retain
their existing shapes. The digest table covers the returned locations
using the effective bytes of each file, including the saved Java bytes.
The declaration option and limit apply to the combined results. If the
Java proof is unavailable, the reply keeps the Kotlin results and omits
`sameModuleSavedJavaCallersAnalyzed`. Stale overlay requests retain their
typed refusal.

Discover `mixedJvmSavedKotlinJavaDraftJvmStaticCompanionFunctionReferences`
to select a saved Kotlin declaration or call while including Java editor
buffers from the same evaluated MAIN module. Send `kind: "references"`
and `languageId: "kotlin"` with the existing Kotlin lease and Java context.
The immutable overlay contains the selected Kotlin document, whose bytes
must equal the saved source, and one or more Java documents. Identify the
Kotlin document by path and bind it with `expectedDocumentVersion` and
`expectedDocumentSha256`. Use `expectedOverlayHash` to pin the entire
capture. `expectedIndexGeneration` is required and is checked again before
returning a result.

A ready reply uses `kotlin-k2-draft-assist-v1` and attests the whole overlay.
It adds `sameModuleJavaDraftCallersAnalyzed: true` and both JVM identities
to the partial references result. `referenceContentSha256` uses captured
bytes for edited Java paths and saved bytes for other returned paths. The
declaration option and limit use the existing references semantics. A
divergent Kotlin document returns `kotlin.draftSavedKotlinDivergent`.
A Java document outside the owning MAIN module returns
`java.overlay.jvmStaticScopeUnavailable`. Stale authority and an unproven
mixed binding return typed refusals.

Discover `mixedJvmKotlinJavaDraftJvmStaticCompanionFunctionReferences`
for the same query when one or more captured Kotlin caller files also
contain edits. Include the selected Kotlin document and the captured
Kotlin and Java buffers from the same evaluated MAIN. The cursor may
be on the saved declaration or on a Kotlin call in the capture. The
file that declares the selected function must retain its saved bytes.
The daemon resolves the overload using K2 and JDT on the same captured
source image.

The partial result uses the same provider, generation checks, JVM
identities, reference ranges and digests. A capture containing Kotlin
edits reports `sameModuleMixedDraftCallersAnalyzed: true`. A capture
whose Kotlin files all match their saved bytes reports
`sameModuleJavaDraftCallersAnalyzed: true`. The declaration option
reports the saved declaration. Divergent declaration bytes and stale or
out-of-scope authority are refused.

Discover `kotlinDraftSameSourceSetTypeDefinition` in MAIN or
`kotlinTestDraftSameSourceSetTypeDefinition` in TEST for references to a
top-level Kotlin class, including its explicit primary constructor.
Both forms select the class name in the destination. A type reference
uses `jvmIdentity.kind: "type"`, an empty `memberName`, and the JVM class
descriptor. A construction uses `kind: "callable"`, `memberName: "<init>"`,
and the constructor descriptor. The saved or captured origin and authority
use the same contract as other definitions in that source set.

Discover `kotlinDraftLocalJavaDefinition` to navigate from an explicit
Kotlin MAIN draft call to a saved public static Java method in the same
module. K2 binds the call against classes compiled from the saved Java
sources. A single JDT declaration must prove the same JVM callable and
its modifiers. The result has origin `local-java-saved`, one location,
the callable identity and `definitionContentSha256` keyed by the Java
path. The existing overlay attests the Kotlin buffers. The editor
verifies the saved Java digest and declines navigation to a dirty Java buffer.

Discover `kotlinDraftLocalJavaOverlayDefinition` for navigation from
Kotlin to a public static Java method when the immutable editor overlay
contains both languages in the same evaluated Maven or Gradle MAIN.
The qualified path uses a bounded, non-generated source scope with no
workspace module dependencies or extra workspace classpath inputs.
Send `kind: "definition"`, `languageId: "kotlin"`, the Kotlin semantic
lease, saved snapshot and index generation, and the bound Java context.
Include the selected Kotlin buffer in `sourceAuthority.documents`,
even when its bytes match the saved file. Pin the selected buffer with
`expectedDocumentVersion` and `expectedDocumentSha256`. An optional
`expectedOverlayHash` pins the entire capture.

K2 binds the explicit call against Java classes compiled from the effective
sources in temporary storage, and JDT proves the corresponding declaration
and modifiers from that same view. The reply uses `kotlin-k2-draft-assist-v1`
and attests every captured document. It includes one UTF-16 location,
a callable `jvmIdentity` and `definitionContentSha256` keyed by the
destination. A captured Java target uses origin `local-java-draft` and its
captured bytes, even if they match the saved file. Other qualified Java
targets use `local-java-saved` and the saved digest. Editing an argument
supplier in a Java buffer can select a different overload without changing
the Kotlin buffer.

Stale buffer authority returns `kotlin.draftAuthorityStale`. Captures
outside the owning MAIN return `kotlin.draftSourceSetScopeUnavailable`.
Competing binary origins return `kotlin.mixedJavaBinaryAmbiguous`. A missing
or unproven declaration returns `kotlin.draftDefinitionUnavailable`.
Refusals carry no definition location.

Discover `kotlinDraftLocalJavaOverlayReferences` for Find Usages from a
Kotlin call to an ordinary public static Java method in the same mixed
MAIN capture. Use `kind: "references"` with the Kotlin lease, context,
generation and overlay pins described above. Supply the Kotlin anchor
even when it matches the saved file, and include at least one Java
document in the capture. Methods with zero parameters are supported.

K2 resolves the selected overload and the direct Kotlin callers. JDT
proves the Java declaration and its direct callers in the same effective
sources. The ready Kotlin draft reply reports `sourceSetKind: "main"`,
`sameModuleJavaMethodReferencesAnalyzed: true`, one callable `jvmIdentity`,
`completeness: "partial"` and `complete: false`. The `references` array
holds exact UTF-16 locations from saved and captured sources. Covered
ranges normally contain the JVM member name. A Kotlin call through a proven
import alias carries `sourceName` with the spelling at its range. Queries
can start on an explicit call or on an alias call proved by the resolved
Kotlin callable and import. Both select the Java JVM identity.
`referenceContentSha256` attests the effective bytes of each returned
path. `includeDeclaration` adds the Java declaration once, at its
captured range whenever the target is in the overlay. Sorting and
deduplication precede `limit`, and `total`, `returned` and `truncated`
describe the result.

The mixed references scope refusal is `java.overlay.jvmStaticScopeUnavailable`.
Other refusals include `kotlin.draftAuthorityStale` for mismatched pins,
`kotlin.mixedJavaBinaryAmbiguous` for a competing binary origin, and
`kotlin.draftReferencesUnavailable` for an unproven target. Companion
references retain their own markers and pair of JVM identities.

Discover `kotlinTestDraftMainJavaDefinition` for the same call from an
owning Kotlin TEST buffer to saved Java MAIN in the same module. K2 uses
the isolated TEST classpath and the attested MAIN image. The result keeps
the `local-java-saved` origin and adds `sourceSetKind: "test"` and
`javaEvidence` for temporary or already-built MAIN classes.

Discover `kotlinDraftSameSourceSetOverlayDocuments` together with the
advertised completion, hover, or diagnostics capability. Send the selected
document and the other unsaved Kotlin files in the same
`sourceAuthority.documents` array. Each carries its own full text, path
and version. Each must be an existing non-generated `.kt` file owned by
the selected Kotlin module and source set. A cross-scope document
returns `kotlin.draftSourceSetScopeUnavailable` in MAIN or
`kotlin.testDraftScopeUnavailable` in TEST.

Completion can use declarations from the other overlay files once K2
confirms the call in the selected document. Hover can report an unsaved
signature from another file. Diagnostics use all submitted files and
return markers for the selected path. Use the returned versions and
SHA-256 digests of every document to decide whether a response still
matches the current editor state.

Discover `kotlinDraftSameSourceSetOverlaySignatureHelp` for calls
bound to a signature declared in another overlay document. The qualified
forms are the same checked closed call and open-call continuation used
by single-document signature help.

Discover `kotlinDraftSameSourceSetOverlayAddMissingImport` for MAIN
and `kotlinTestDraftSameSourceSetOverlayAddMissingImport` for TEST when
the type is declared in another overlay document. K2 proves a unique
top-level type in the owning source set and checks both the proposed import
and a fully qualified control. An ambiguous candidate is refused. The
response contains one editor-buffer edit for the selected document.
For TEST, each compiler check in the request uses the same verified
MAIN class image. The provider checks saved outputs and the temporary
image for changes and discards the image when the request ends.

When the runtime advertises `kotlinDraftExpectedOverlayHash`, a draft
query can send `expectedOverlayHash` from an earlier
`sourceAuthority.overlayHash`. Any change to the submitted document
paths, versions or contents returns `kotlin.draftAuthorityStale` before
K2 runs. Before applying an import edit, compare the returned identities
of every document with the current buffers. A fresh request can propose
a different import when another buffer changes which type is visible.

### Kotlin Add Missing Import

Discover `kotlinTestDraftAddMissingImport` independently for saved Kotlin TEST
files with versioned buffers. The candidate search uses public JVM types from
the evaluated TEST classpath and the same module's attested MAIN class images.
It includes public types in unqualified exports of the selected JDK and
refuses competing names across these inputs.
K2 checks both the proposed import and the fully qualified control. A success
returns exactly one `editor-buffer` action, `sourceSetKind: "test"`,
`javaEvidence` and the same buffer authority as TEST hover. The client checks
the version and digest before applying the insertion range.

Discover `intelligence.query.features.kotlinDraftAddMissingImport`. Send
`kind: "quickFix"` and `languageId: "kotlin"` with the draft query fields
above. Also send `expectedDocumentVersion` (a nonnegative integer) and
`expectedDocumentSha256` (the SHA-256 of the selected buffer's UTF-8 bytes).
The daemon compares both against the supplied immutable overlay.
`kotlin.draftAuthorityStale` indicates a mismatch. The editor compares the
response's overlay, version and content hash with the current buffers before
displaying and again before applying the action.

The query covers one K2 unresolved reference at an unqualified property
type in a saved Kotlin source with an unsaved overlay. The
`kotlinDraftAddMissingImportJarAndWorkspaceTypes` flag additionally qualifies
top-level types in compile-classpath JARs and workspace sources. The scope
includes Kotlin declarations in the selected compiler source set, Java
main sources in that module, and Java-only upstream main source sets
visible on the effective Maven or evaluated Gradle compile path at the same
source level. Exported JDK top-level types remain supported.

The daemon accepts a single candidate across these origins. It compiles the
corrected draft and a fully qualified control, then verifies the exact K2
binding in both and checks for changes to the other recorded bindings.
`kotlin.missingImportAmbiguous` covers competing types, duplicate binary
origins and versioned class alternatives. `kotlin.missingImportUnavailable`
covers unsupported shapes, missing compiler proof and types outside the
selected compile scope, including downstream and test-only sources. Generated
inputs, Kotlin types in upstream workspace modules, and classpaths implied
only by JAR manifests are outside the qualified scope. Stale classpath
evidence invalidates the bound context before a proposal is returned.

Ready responses use `providerId: "kotlin-k2-draft-assist-v1"` and return one
entry in `actions` with `id: "kotlin.addMissingImport"`, `title`,
`qualifiedName`, `path`, `writeAuthority: "editor-buffer"`, and
`edit: {range, newText}`. The range is zero-based UTF-16 in the original
buffer. The client applies the insertion to that buffer and controls saving.
The daemon creates neither a plan nor a transaction. [ARC42 building-block
view](arc42/05-building-block-view.adoc) owns the shared JVM composition.

Saved Kotlin private-function rename is discovered on
`refactor.preview.features.kotlinSavedPrivateCursorRename`. It uses the
evaluated Maven or synchronized Gradle context and the active K2 lease.
This section defines the wire contract. The [ARC42 building-block view](arc42/05-building-block-view.adoc)
owns the shared JVM composition and transaction boundaries.

```json
{
  "operation": "renameSymbol",
  "languageId": "kotlin",
  "sourceAuthority": {"kind": "saved-snapshot"},
  "kotlinRenamePosition": {
    "path": "src/main/kotlin/example/Greeter.kt",
    "position": {"line": 2, "character": 15}
  },
  "arguments": {"newName": "messageForGuest"},
  "expectedSnapshotHash": "<saved snapshot SHA-256>",
  "expectedIndexGeneration": 7,
  "semanticLease": "<current Kotlin lease>",
  "javaContext": {
    "sdkHome": "/opt/jdk-21",
    "expectedContextHash": "<context SHA-256>",
    "contextSchemaVersion": "java-project-context-v3"
  }
}
```

The zero-based UTF-16 cursor must point to a plain top-level `private fun`
or its direct call in the same saved Kotlin file. The provider compares
compiler bindings before and after the proposed changes, including
unrelated declarations and calls with the same name. A successful preview
returns a `planId`, `managedWriteAuthority: "managed-stable"`,
`provenRenameTokenCount` and the bound `contextHash`. Existing new-name
tokens, unsupported Kotlin name occurrences and potential consumers in other
tracked inputs produce a refusal for this private scope.

Discover saved-cursor public Kotlin/JVM function rename with
`refactor.preview.features.kotlinSavedPublicJvmFunctionCursorRename` and
`refactor.apply.features.kotlinSavedPublicJvmFunctionRenameVerifiedApply`.
Use the same request with a cursor on a public top-level Kotlin function or
a direct Kotlin call and arguments
`{"newName":"newName","acceptExternalConsumerRisk":true}`.
An absent or false approval returns
`data.refusalCode: "jvm.renameExternalConsumerApprovalRequired"`.
Ask for explicit approval because callers outside the workspace may still
refer to the old public name. A successful preview returns
`renameScope: "public-jvm"`, the complete `affectedFiles` list,
`structuredDiff` entries of type `modifyFile`, and a warning about external
consumers. Public previews identify the target with `renameTargetKind`.
For function previews the value is `"function"`. The private response omits
both public rename fields.

The qualified cell requires a public, non-overloaded Kotlin function and
direct Kotlin and Java calls in one effective Maven or synchronized Gradle
MAIN module. K2 and JDT compare exact source ranges and the JVM owner,
method name and descriptor on both images. Potential consumers outside the
bound module, callable references, aliases, generated sources, workspace
compile dependencies and unproven binding changes cause a refusal. Preview
is read-only. Apply accepts a matching reissued Kotlin lease and rechecks
both images under the transaction lock. `changedFiles` reports each modified
path. Rollback restores the original bytes and checks the verified
pre-image when reporting diagnostics.

Discover public Kotlin class rename with
`refactor.preview.features.kotlinSavedPublicJvmTypeCursorRename` and
`refactor.apply.features.kotlinSavedPublicJvmTypeRenameVerifiedApply`.
The same saved-cursor and consent request accepts a plain, public top-level
class declaration or its direct Kotlin construction. The qualified cell
covers direct calls in Kotlin and Java to a single public constructor with
descriptor `()V` or `(I)V` in the owning MAIN module. Constructor arguments
retain their bytes and bind to the same descriptor after rename. The preview
reports `renameTargetKind: "type"` and modifies the declaration and callers
in place. For example, `Models.kt` keeps its path
when the class it declares is renamed. The daemon verifies the new JVM
class and constructor identity and uses the same lease rebind, Apply and
rollback contract. In the same MAIN module, callers in other packages can
use an explicit import and reference the type in return and parameter
signatures. K2 and JDT prove these locations independently of the constructor
calls. An explicit Kotlin import alias retains its spelling and the bytes
of its compiler-bound signature and constructor uses. The preview edits
only the class name in the import target. A wildcard import from the
renamed type's package returns `jvm.renameImportShapeUnsupported`.
Incomplete bindings return `jvm.renameReferenceCompletenessUnavailable`.

The same Type discovery and request also accept a saved declaration in a
Kotlin MAIN library with one direct, evaluated Maven reactor or Gradle MAIN
consumer. This cell covers a single public `(I)V` constructor, explicit
imports, signatures and direct construction in that consumer's Kotlin and
Java files. The provider verifies the declared edge and the consumer's
effective classpath. Before the first Maven build, the effective reactor
can attest the library's source roots in that scope. The provider builds
the library into a disposable JAR from saved sources and uses it to
verify the consumer's bindings. The library and consumer edits share one
plan and transaction. The first cell covers a Kotlin-only library and an
application whose Kotlin caller can compile from the library independently
of application Java. A consumer outside that evaluated dependency is
outside this cell.

For Kotlin TEST, discover `kotlinSavedTestPrivateCursorRename` on
`refactor.preview` and `kotlinSavedTestPrivateRenameVerifiedApply` on
`refactor.apply`. The same saved-cursor request targets a plain top-level
`private fun` or its direct call in the same owned TEST file. Discover
`kotlinSavedTestParameterCursorRename` for its value parameters and named
argument labels, and `kotlinSavedTestLocalVariableCursorRename` for simple
local `val` and `var` declarations and their uses. Both preview features use
the same verified TEST Apply, lease rebind, and rollback capabilities. Preview reports
`sourceSetKind: "test"` and `javaEvidence`. Maven CUSTOM test and Gradle TEST
use the evaluated TEST classpath and the same module's attested MAIN classes,
built temporarily from saved MAIN before the first build. The gate rechecks
the same MAIN classpath and exact file-local bindings under the apply lock.
Kotlin names in other files can survive as independent declarations or uses.
Unsupported target shapes, unresolved references and stale evidence refuse
the operation. The transaction uses the existing byte-exact rollback.
Discover `kotlinSavedTestPrivateRenameRollbackDiagnostics` on `patch.rollback`.
For a TEST Rename journal created by this capability, the restored saved image
is compared with the compiler-verified pre-image before reporting its clean
diagnostics. An unrelated change can preserve a successful file rollback
while reporting `kotlin.rollbackDiagnosticsAuthorityUnavailable`.

With `refactor.preview.features.kotlinSavedParameterCursorRename`, the
same request selects a value parameter of a plain, private top-level
function. K2 binds the declaration, body references and named Kotlin
argument labels in direct calls in the same file. Apply preserves the
owner, JVM callable name, descriptor and parameter ordinal. Public and
internal signatures, constructor parameters, callable references to the
owner and potential Java consumers of the old name or owner are outside
this qualified row.

With `refactor.preview.features.kotlinSavedLocalVariableCursorRename`,
the same request selects a simple local `val` or `var` in a named Kotlin
function body. K2 binds the declaration and its exact Kotlin reads and
writes. Named arguments, properties, destructuring and JVM signatures
are outside the local-variable row.

Discover `kotlinSavedPublicJvmPropertyCursorRename` on `refactor.preview`
and `kotlinSavedPublicJvmPropertyRenameVerifiedApply` on `refactor.apply`.
The initial public property cell covers ordinary top-level Kotlin
`val` and `var` of type `Int` with an initializer and implicit accessors.
The evaluated MAIN module contains both the Kotlin references and the
direct Java accessor calls. Select a saved Kotlin declaration or bound
read or simple assignment. Send `arguments.acceptExternalConsumerRisk: true`
for each public JVM rename.
The preview reports `renameScope: "public-jvm"`,
`renameTargetKind: "property"`, `propertyDeclarationKind: "top-level"`
and `propertyMutability`. Each entry in `jvmAccessorBindings` has
`role`, `ownerBinaryName`, `memberName`, `descriptor` and
`newMemberName`. A `val` has a getter with descriptor `()I`. A `var`
has a getter and a setter with descriptor `(I)V`. The role and descriptor
stay fixed across the rename, and the names are the original and staged
accessors in the same facade class.
The proof retains unrelated owner and overload bindings across both
source languages. Ambiguous names, opaque consumers, method references,
target accessor imports, custom accessors, and JVM name annotations
refuse. Apply and rollback reuse the saved public JVM rename authority.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-public-jvm-property-rename).

Discover `kotlinSavedPublicJvmMemberFunctionCursorRename` on
`refactor.preview` and `kotlinSavedPublicJvmMemberFunctionRenameVerifiedApply`
on `refactor.apply` for a final public Kotlin instance method of an
ordinary final top-level class, with saved Kotlin and Java direct callers
in the same evaluated MAIN module. Select the declaration or a Kotlin call
with `kotlinRenamePosition`. Set `arguments.acceptExternalConsumerRisk`
to `true` after explicit consent. Without consent the provider returns
`jvm.renameExternalConsumerApprovalRequired`.

The preview returns `renameScope: "public-jvm"`,
`renameTargetKind: "function"`, and `functionDeclarationKind: "member"`.
The planner matches Kotlin and JDT calls using the same JVM owner, member
name and descriptor. Other overloads and same-named members retain their
bindings. A collision returns `jvm.renameConflict`. A callable reference to
the target, an unproven occurrence outside the selected MAIN, or an incomplete
binding proof returns `jvm.renameReferenceCompletenessUnavailable`. The
plan supports the existing public JVM lease rebind, verified Apply and
journal-backed Undo. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-public-jvm-member-function-rename).

Discover `kotlinSavedPublicJvmExtensionFunctionCursorRename` and
`kotlinSavedPublicJvmExtensionFunctionRenameVerifiedApply` on Preview and
Apply. The first public extension scope is a top-level
`String.function(value: Int): Int` with direct Kotlin calls and direct
Java static calls to its facade in the same evaluated mixed MAIN module.
Use saved `renameSymbol`, `kotlinRenamePosition`, and explicit
`arguments.acceptExternalConsumerRisk: true`.
A ready plan has `renameScope: "public-jvm"`, `renameTargetKind: "function"`,
`functionDeclarationKind: "top-level-extension"`, and the callable
`jvmCallableBindings.before` / `after` objects. The owner and descriptor
`(Ljava/lang/String;I)I` agree across both images.

The compiler verifies all edited calls and preserves proven Kotlin and
Java homonyms, including the Int extension and a regular overload.
Missing consent, a conflicting new name, callable references, and
unproved or outside-scope consumers refuse. The saved public JVM gate
rechecks K2 and JDT bindings under the Apply lock. Lease rebind and
journal-backed Undo use the existing saved rename contract.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-public-jvm-extension-rename).

Discover `kotlinSavedDownstreamPublicJvmPropertyCursorRename` on
`refactor.preview` and `kotlinSavedDownstreamPublicJvmPropertyRenameVerifiedApply`
on `refactor.apply` for an ordinary public top-level Kotlin `Int` property
declared in a Kotlin-only MAIN library with one evaluated direct MAIN
consumer. Start F2 from the library's saved declaration. The same consent,
property markers, and `jvmAccessorBindings` contract apply. The preview
adds `downstreamMainScope` with `buildModelProviderId`, `ownerModuleId`,
`ownerSourceSetId`, `consumerModuleId`, `javaSourceSetId` and
`kotlinSourceSetId`. The authority binds the same evaluated direct
compile or provided dependency edge before and after the change.

The consumer's Kotlin and Java sources are bootstrapped against the same
temporary library JAR, then K2 and JDT rebind the consumer. The external
getter identity and FIR access evidence must prove a read for a `val`,
or both a read and a simple write for a `var`. Direct Java calls must
prove the getter and, for a `var`, the setter. Peer symbols in the proven
source sets keep their bindings. Competing binaries, unproved writes,
aliases, and any use outside the proven MAIN source sets refuse. Apply
rechecks the staged closure under lock without using project build outputs.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-downstream-public-jvm-property-rename).

Discover `kotlinSavedPrivateTopLevelPropertyCursorRename` for MAIN and
`kotlinSavedTestPrivateTopLevelPropertyCursorRename` for the owning TEST
source set. The same saved `renameSymbol` request accepts the declaration
or a bound read or simple assignment of an ordinary private top-level
`val` or `var` in its own file. The preview reports
`renameTargetKind: "property"`, `propertyDeclarationKind: "top-level"`
and `propertyMutability: "val"` or `"var"`. K2 proves the declaration
and the exact access kinds before and after the rename, preserving the
bindings of proven homonyms. The existing private rename Apply and lease
rebind capabilities cover the same plan. Rollback reports the clean
diagnostics of the exact verified pre-image. TEST keeps its own
`sourceSetKind` and `javaEvidence`. Custom accessors, delegates, callable
references, potential non-Kotlin consumers and ambiguous bindings remain
outside this scope.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-private-top-level-property-rename).

Discover `kotlinSavedPrivateTopLevelReadWritePropertyCursorRename` in MAIN
or `kotlinSavedTestPrivateTopLevelReadWritePropertyCursorRename` in TEST
for an ordinary private top-level `Int var` with proven read-write updates.
The same saved cursor may select the declaration or a proven access.
FIR must bind the same property for reading and assigning, and resolve the
primitive Int operator for `+=`, prefix or postfix `++`, or prefix or
postfix `--`. Each read-write access contributes one edit.
Preview reports the positive `provenReadWriteTokenCount` alongside the
total `provenRenameTokenCount`. Require
`kotlinSavedPrivateTopLevelReadWritePropertyRenameVerifiedApply` or
`kotlinSavedTestPrivateTopLevelReadWritePropertyRenameVerifiedApply` before
applying that plan. Unproven operators, overloaded operators and
`plusAssign` refuse. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-private-compound-property-rename).

Discover `kotlinSavedPrivateMemberFunctionCursorRename` in MAIN or
`kotlinSavedTestPrivateMemberFunctionCursorRename` in the owning TEST
source set. Use saved `renameSymbol` and `kotlinRenamePosition` on the
declaration or a direct Kotlin invocation of a private function in an
ordinary top-level class. The preview adds `renameTargetKind: "function"`
and `functionDeclarationKind: "member"`. It keeps
`provenRenameTokenCount` and returns one file modification.

K2 proves the class owner and the exact JVM callable descriptor. Preview
and verified Apply preserve compiler bindings for the other overloads and
homonyms. A callable reference to the selected function, a name collision,
or missing binding evidence refuses. Discover
`kotlinSavedPrivateMemberFunctionRenameVerifiedApply` or
`kotlinSavedTestPrivateMemberFunctionRenameVerifiedApply` on `refactor.apply`.
The plan supports the existing saved-rename lease rebind and rechecks the
preimage and staged image under the Apply lock. Undo uses the attested
preimage in the transaction journal and the existing
`kotlinSavedTestPrivateRenameRollbackDiagnostics` capability for both scopes.
See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-private-member-function-rename).

Discover `kotlinSavedPrivateExtensionFunctionCursorRename` on
`refactor.preview` and `kotlinSavedPrivateExtensionFunctionRenameVerifiedApply`
on `refactor.apply`. Use the same saved `renameSymbol` request and
`kotlinRenamePosition` on a top-level private extension function or a
direct invocation in its saved MAIN file. The first scope covers a plain
`String` or `Int` receiver, zero or one ordinary `Int` parameter, and
an `Int` result. A ready preview identifies
`renameTargetKind: "function"`, `functionDeclarationKind: "top-level-extension"`,
the exact token count, and one modified file. `jvmCallableBindings`
contains `before` and `after` objects with `kind: "callable"`,
`ownerBinaryName`, `memberName`, and `descriptor`. The verified owner and
descriptor agree across both images.

K2 checks the selected overload and preserves bindings of same-name
extensions, regular functions, and class members. A callable reference
to the target, an unproved binding, a potential consumer outside the
scope, a collision or stale authority refuses. Apply reuses the existing
lease rebind and verifies both images and their JVM identity under lock.
Undo restores the journal-attested preimage with empty diagnostics.

For the owning TEST source set, discover
`kotlinSavedTestPrivateExtensionFunctionCursorRename` and
`kotlinSavedTestPrivateExtensionFunctionRenameVerifiedApply` on the same
methods. The preview keeps the callable identities and reports
`sourceSetKind: "test"` and `javaEvidence: "saved-main-source-classes"`
before the first build or `"attested-main-output"` for current MAIN outputs.
The compiler uses the isolated TEST classpath. A same-name extension in
MAIN or in another file stays outside the edit. The same Apply rebind and
journal-attested Undo guarantees apply. See
[ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-private-extension-rename).

Discover `kotlinSavedPrivateMemberPropertyCursorRename` in MAIN or
`kotlinSavedTestPrivateMemberPropertyCursorRename` in TEST for an ordinary
`private val` or `private var` with an initializer and implicit
accessors in the body of a top-level class. The same request targets its
declaration, a read or a simple assignment in the saved file. The plan
reports `propertyDeclarationKind: "member"` and omits
`provenReadWriteTokenCount`. Require
`kotlinSavedPrivateMemberPropertyRenameVerifiedApply` or
`kotlinSavedTestPrivateMemberPropertyRenameVerifiedApply` for this plan.
The gate rechecks the same owner, declaration shape and bound accesses
after staging. Proven homonyms in other owners retain their original
bindings. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-private-member-property-rename).

Discover `kotlinSavedPrivateMemberReadWritePropertyCursorRename` in MAIN or
`kotlinSavedTestPrivateMemberReadWritePropertyCursorRename` in TEST for a
private member `Int var` with implicit accessors and the proven primitive
updates listed above. The preview reports `propertyDeclarationKind: "member"`,
`propertyMutability: "var"`, and a positive `provenReadWriteTokenCount`.
Require `kotlinSavedPrivateMemberReadWritePropertyRenameVerifiedApply` or
`kotlinSavedTestPrivateMemberReadWritePropertyRenameVerifiedApply` before
applying that plan. See [ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-private-member-read-write-rename).

Discover `kotlinSavedPrivateConstructorPropertyCursorRename` in MAIN or
`kotlinSavedTestPrivateConstructorPropertyCursorRename` in TEST for a
private `val` or `var` declared as the single explicit `Int` parameter of
the primary constructor of an ordinary private top-level class. Use the
same saved-cursor request from the declaration, a read, a simple assignment
or a compiler-bound named argument label in the same file.
K2 must attest the shared property and parameter name range, the
constructor owner, descriptor and parameter ordinal, and the direct calls.
The plan counts the shared declaration once, edits the proved property
references and named labels, and preserves positional calls and homonyms.
It reports `propertyDeclarationKind: "constructor"` and the nonnegative
`provenNamedArgumentTokenCount`, including zero when all calls are positional.
Require `kotlinSavedPrivateConstructorPropertyRenameVerifiedApply` or
`kotlinSavedTestPrivateConstructorPropertyRenameVerifiedApply` before
applying that plan. Defaulted or overloaded constructors, constructor
callable references and unproven uses refuse. See
[ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-private-primary-property-rename).

Discover `kotlinSavedPrivateConstructorReadWritePropertyCursorRename` in
MAIN or `kotlinSavedTestPrivateConstructorReadWritePropertyCursorRename`
in TEST for the same primary-constructor `Int var` with proven primitive
read-write updates. The cursor may select a bound update or a named
argument. The result has `propertyDeclarationKind: "constructor"`,
`propertyMutability: "var"`, a positive `provenReadWriteTokenCount` and
a nonnegative `provenNamedArgumentTokenCount`. The single declaration and
each supported update still contribute one edit each.
Require `kotlinSavedPrivateConstructorReadWritePropertyRenameVerifiedApply`
or `kotlinSavedTestPrivateConstructorReadWritePropertyRenameVerifiedApply`
before applying the compound plan. Under the lock, the gate rechecks the
same names, bound call sites and labels, and access kinds. Lease rebind and
rollback use the existing private rename authority. Unsupported operators
or incomplete evidence refuse. See
[ARC42 requirement evidence](arc42/appendix-requirements.adoc#kotlin-saved-private-primary-read-write-rename).

`refactor.apply` accepts the `planId`, the exact preview
`expectedSnapshotHash` and `javaContext`, plus the active Kotlin
`semanticLease` and current `expectedIndexGeneration` from `index.status`.
Clients enable managed Apply for this row when
`refactor.apply.features.kotlinSavedPrivateRenameVerifiedApply` is true.
That capability attests a compiler binding gate under the workspace lock
for the baseline, staged edit and committed sources. Missing or changed
proof before writing refuses Apply without a transaction or source
changes. Evidence failure after writing triggers transaction rollback.
The successful response reports diagnostics verified by that transaction.
Its `snapshotHash` identifies the refreshed workspace for subsequent requests.
`kotlinSavedPrivateRenameLeaseRebind` indicates that stopping and restarting
Kotlin in the same daemon preserves the pending plan on an identical saved
snapshot, build context and compiler toolchain projection. On restart,
fetch the current index generation and use the new lease with the original
`planId`. A stopped or superseded lease cannot apply that plan. File or model
changes require a new preview. Gradle synchronization can be reused for
the identical context. After Apply, `patch.rollback` uses the returned
`transactionId` to restore the original bytes and detects conflicting edits.

### Move a saved Kotlin top-level function

Discover `kotlinSavedTopLevelFunctionMove` and
`kotlinSavedTopLevelFunctionMoveLeaseRebind` on `refactor.preview`, and
`kotlinSavedTopLevelFunctionMoveVerifiedApply` on `refactor.apply`. The
request adds the active Kotlin lease, expected saved snapshot and index
generation, and an evaluated Maven or synchronized Gradle `javaContext` to
this frame.

```json
{
  "operation": "moveDeclaration",
  "languageId": "kotlin",
  "sourceAuthority": {"kind": "saved-snapshot"},
  "kotlinMovePosition": {
    "path": "src/main/kotlin/fixture/pricing/Invoice.kt",
    "position": {"line": 2, "character": 4}
  },
  "arguments": {"targetPackage": "fixture.accounting", "acceptExternalConsumerRisk": true}
}
```

The cursor is a zero-based UTF-16 position on the declaration name. The K5
planner qualifies a public top-level function in a dedicated file, optional
proven private helpers, and directly resolved Kotlin callers with simple
explicit imports. It checks old and new JVM identities and refuses known
Java consumers and callable references. Public JVM identity changes require
the caller to accept unknown external-consumer risk.

`refactor.preview.features.kotlinSavedTopLevelFunctionMoveLocalJavaSource`
qualifies an unrelated Kotlin caller of a Java main-source declaration in
the same evaluated module. The move excludes local build outputs. K2 stages
the selected Java sources in a read-only overlay so ECJ can compile them
against fresh Kotlin classes, including when Java also calls Kotlin. The
planner then runs with those disposable Java classes. Apply regenerates and
checks the same Java class evidence for the reviewed source images.

The review carries `managedWriteAuthority: "managed-stable"`.
`affectedFiles` contains the source, destination, and edited consumer paths.
`structuredDiff` includes one `renameFile` row with `path` and `newPath`.
Its `modifyFile` rows record package or import edits, including an edit on
the old path before relocation. Use all affected paths for the editor's
dirty-buffer gate.

Apply takes the retained `planId`, the preview context and snapshot, and
the current Kotlin lease and index generation. A new semantic lease can
rebind to the same plan when its context, snapshot and toolchain still
match. The gate checks the exact relocation and re-evaluates mixed JVM
diagnostics. Apply reports a `changedFiles` move row with the destination in
`path` and the source in `previousPath`, together with the modify rows.
`patch.rollback` takes the transaction ID and returns the inverse move with
the same path fields. [ARC42](arc42/appendix-requirements.adoc) owns the
integrated qualification record for `REQ-KOTLIN-MOVE-FUNCTION-001`.

### Safe Delete a saved Kotlin private function

Discover `kotlinSavedPrivateFunctionSafeDelete` and
`kotlinSavedPrivateFunctionSafeDeleteLeaseRebind` on `refactor.preview`, and
`kotlinSavedPrivateFunctionSafeDeleteVerifiedApply` on `refactor.apply`.

For a function in the owning Kotlin TEST source set, discover
`kotlinSavedTestPrivateFunctionSafeDelete` on `refactor.preview` and
`kotlinSavedTestPrivateFunctionSafeDeleteVerifiedApply` on `refactor.apply`.
The preview reports `sourceSetKind: "test"` and `javaEvidence`. K2 checks the
TEST classpath against attested MAIN classes, building disposable MAIN classes
before the first build. Direct calls and callable references refuse the
deletion. Independent Kotlin functions with the same name in other files
stay outside the edit. Apply verifies the same classpath and surviving
bindings under the transaction lock with the existing lease rebind and rollback.
Discover `kotlinSavedTestPrivateFunctionSafeDeleteRollbackDiagnostics` on
`patch.rollback` for diagnostics attested against a clean restored pre-image.
If the original compiler result was not clean or other inputs changed, the
file rollback can succeed while reporting unavailable diagnostic authority.
Send the expected saved snapshot, current index generation, active Kotlin
lease, and evaluated Maven or synchronized Gradle `javaContext` with this
request.

```json
{
  "operation": "safeDelete",
  "languageId": "kotlin",
  "sourceAuthority": {"kind": "saved-snapshot"},
  "kotlinSafeDeletePosition": {
    "path": "src/main/kotlin/fixture/Greeter.kt",
    "position": {"line": 5, "character": 12}
  },
  "arguments": {}
}
```

The UTF-16 cursor selects the declaration name of a plain, file-private
top-level function in the qualified Kotlin main source. The query uses
the saved source-backed Java evidence when the module is mixed. K2 records
the exact declaration and its source uses. The provider refuses known
uses with `kotlin.safeDeleteReferencesExist` and callable-reference
occurrences with `kotlin.safeDeleteCallableReferenceUnsupported`. Opaque
name occurrences and incomplete compiler or surviving-binding evidence
return `kotlin.safeDeleteReferenceCompletenessUnavailable`. This scope
covers recorded source bindings and captured text, with arbitrary dynamic
invocation outside its authority. The request accepts no force argument.

A reviewable plan lists one path in `affectedFiles` and one `modifyFile` in
`structuredDiff`. The edit removes the exact declaration span. Apply
re-attests both source images and surviving bindings under lock. It
accepts the original plan ID after a Kotlin stop/start on the same
snapshot, toolchain and context with a current generation and lease.
`kotlin.safeDeleteAuthorityStale` indicates a stale saved authority.
`patch.rollback` restores the original bytes for the Apply transaction ID.
The [Safe Delete feature](../features/kotlin-jvm-safe-delete-private-function.feature)
owns the executable contract for `REQ-KOTLIN-SAFE-DELETE-001`. The
[ARC42 crosscutting view](arc42/08-crosscutting-concepts.adoc) owns the
shared transaction boundary.

Saved Kotlin/JVM Change Signature Reorder Parameters

Discover the read method `kotlin.changeSignatureParameters` with
`features.declaredParameterOrder: true`. Send `languageId: "kotlin"`,
`sourceAuthority: {"kind": "saved-snapshot"}` and
`kotlinChangeSignaturePosition: {"path": "...", "position": {"line": 0, "character": 0}}`
using zero-based UTF-16. The cursor can select the declaration or a bound
direct call. Supply the current expected snapshot, index generation,
semantic lease and bound Maven or synchronized Gradle `javaContext`.
The read returns `status: "ready"`, `snapshotHash`, `contextHash`,
`semanticLease`, `indexGeneration`, `function: {name, location}` and
`parameters: [{name, ordinal, type, range}]` in declaration order. Ordinals
are zero-based, types are `kotlin.Int` and ranges select parameter names.

For preview, discover `kotlinSavedReorderIntParameters` and
`kotlinSavedReorderIntParametersLeaseRebind` on `refactor.preview` and
`kotlinSavedReorderIntParametersVerifiedApply` on `refactor.apply`.
Reuse the read authority and selection with `operation: "changeSignature.reorderParameters"`
and `arguments.order` as a JSON array containing the names in reversed order.

The bounded MAIN and owning TEST operation accepts a saved private top-level function
with two explicit `Int` parameters and an `Int` return. It reorders whole
parameter declarations and positional argument values after proving
plain decimal literals or direct, immutable local reads. Calls with
both arguments named keep their original bytes and source evaluation
order. Mixed or unproven reference shapes refuse. Evaluation without a
purity proof returns `kotlin.reorderParametersEvaluationOrderUnproven`.
Apply retains the original plan ID, accepts a renewed lease for the
reviewed snapshot, and replays the K2 bindings under lock. Rollback uses
the Apply transaction ID.

For TEST, discover `declaredTestParameterOrder` on the read method,
`kotlinSavedTestReorderIntParameters` on `refactor.preview` and
`kotlinSavedTestReorderIntParametersVerifiedApply` on `refactor.apply`.
Reuse the same request, lease rebind and rollback. The read and preview
report `sourceSetKind: "test"` and `javaEvidence`. Values
`saved-main-source-classes` and `attested-main-output` distinguish temporary
MAIN classes from captured build outputs. The compiler proof uses the
isolated TEST classpath and the bound MAIN class image.

Saved Kotlin/JVM Change Signature Add Parameter

Discover `addIntParameterTargets` on `kotlin.changeSignatureParameters`
for a saved private top-level Kotlin function with one explicit
`Int` parameter and an `Int` return. Use the same read request and
authority as Reorder Parameters. The reader takes no `arguments` and
returns one exact parameter name, ordinal zero, type `kotlin.Int`, and
the name's UTF-16 range. The two-parameter reader remains available.

Discover `kotlinSavedAddIntParameter` and
`kotlinSavedAddIntParameterLeaseRebind` on `refactor.preview` and
`kotlinSavedAddIntParameterVerifiedApply` on `refactor.apply`.
Send `operation: "changeSignature.addParameter"`, the same saved cursor
and authority, and `arguments: {"name":"extra","type":"Int","defaultArgument":0}`.
`defaultArgument` accepts signed JSON integers from `-2147483648`
through `2147483647`. It is inserted at call sites. The declaration
receives a new explicit last parameter.

K2 checks the identity change from `(I)I` to `(II)I` and preserves the
existing parameter and argument bindings. Positional calls append the
literal. Named calls append a new label and literal with the existing
argument bytes preserved. The first cell accepts direct calls with a
decimal Int literal or an immutable local read. A name collision,
an unproven reference or an outdated authority refuses before writing.
The same plan ID can rebind to a renewed Kotlin lease. Apply verifies
under lock and rollback uses the Apply transaction ID.

For owning TEST, discover `addTestIntParameterTargets` on the read method,
`kotlinSavedTestAddIntParameter` on `refactor.preview` and
`kotlinSavedTestAddIntParameterVerifiedApply` on `refactor.apply`.
The reader still takes no `arguments`. Read and preview carry
`sourceSetKind: "test"` and `javaEvidence` on the same isolated TEST
classpath as Reorder Parameters. The signed Int domain and lease rebind
are the same for both source sets.

Saved Kotlin/JVM Change Signature Remove Parameter

Discover `removeIntParameterTargets` on `kotlin.changeSignatureParameters`,
`kotlinSavedRemoveIntParameter` and `kotlinSavedRemoveIntParameterLeaseRebind`
on `refactor.preview`, and `kotlinSavedRemoveIntParameterVerifiedApply`
on `refactor.apply`. The shared reader takes no `arguments`, returns
declared parameter order and UTF-16 name ranges, and includes targets
shared with the other Change Signature operations. Remove Parameter
qualifies two explicit `Int` parameters on a saved private top-level
Kotlin function returning `Int` in the owning MAIN or TEST source set.

Send `operation: "changeSignature.removeParameter"`, `languageId: "kotlin"`,
the same `kotlinChangeSignaturePosition` and saved-snapshot authority as
Reorder Parameters, and `arguments: {"name":"ignored"}` using the exact
declared name. The selected parameter may be first or second. K2 proves
the descriptor change from `(II)I` to `(I)I` and the retained bindings.
Direct positional and named calls lose only the selected argument and
its separator. Named calls retain their surviving label and argument
bytes even when the source lists labels in a different order.

The initial cell accepts signed decimal Int literals and direct reads of
plain initialized local `val` declarations. A parameter read in the body
returns `kotlin.removeIntParameterUsedInBody`. Unproven evaluation returns
`kotlin.removeIntParameterEvaluationOrderUnproven`. A callable reference
to the selected function or incomplete reference evidence returns
`kotlin.reorderParametersReferencesIncomplete`. Apply rechecks K2 evidence
under lock and can reuse the approved plan ID with a renewed lease for
the same authority. Rollback restores the original file by transaction ID.

For owning TEST, discover `removeTestIntParameterTargets` on the read
method, `kotlinSavedTestRemoveIntParameter` on `refactor.preview`, and
`kotlinSavedTestRemoveIntParameterVerifiedApply` on `refactor.apply`.
The request, lease rebind, and rollback are the same. The read and
preview carry `sourceSetKind: "test"` and `javaEvidence`. The latter
distinguishes temporary MAIN classes (`saved-main-source-classes`)
from captured build outputs (`attested-main-output`). Analysis uses
the isolated TEST classpath and the bound MAIN class image.

Saved Kotlin/JVM Change Signature Change Parameter Type

Discover `changeIntToLongParameterTargets` on
`kotlin.changeSignatureParameters`, `kotlinSavedChangeIntToLongParameterType`
and `kotlinSavedChangeIntToLongParameterTypeLeaseRebind` on
`refactor.preview`, and `kotlinSavedChangeIntToLongParameterTypeVerifiedApply`
on `refactor.apply`. The parameter reader uses the saved cursor and authority
used by Reorder Parameters. It takes no `arguments` and returns an exact
`kotlin.Int` parameter name and UTF-16 range for the supported signature.

Send `operation: "changeSignature.changeParameterType"`, `languageId: "kotlin"`,
the same saved cursor and authority, and `arguments: {"name":"value","type":"Long"}`.
The initial scope is a private top-level function with one explicit `Int`
parameter in the owning Kotlin MAIN or TEST source set. Direct positional and named
calls from the same file keep their original argument bytes and labels,
and each admitted Int literal or plain local Int read gains `.toLong()`.

An `Int` body reads the parameter directly or multiplies it by a signed
decimal Int literal. The new body uses `java.lang.Math.toIntExact` before
the original Int operation. The preview warns that new Long arguments
outside `-2147483648..2147483647` throw `ArithmeticException`. A `Long`
body starts with the verified built-in `Int.toLong()` and may multiply by
a signed decimal Long literal. After widening, it uses the Long parameter
directly and follows Long arithmetic for the full Long range. K2 checks
the JVM descriptor, existing references, numeric operators, and conversion
bindings before issuing a plan. Apply verifies the same bindings under
lock with the original plan ID, and Undo uses its transaction ID.

Unsupported body shapes return
`kotlin.changeIntToLongParameterBodyUnsupported`. An argument without the
required local or literal evidence returns
`kotlin.changeIntToLongParameterArgumentUnproven`. Callable references
and incomplete reference coverage use
`kotlin.reorderParametersReferencesIncomplete`.

For owning TEST, discover `changeTestIntToLongParameterTargets` on the
reader, `kotlinSavedTestChangeIntToLongParameterType` on `refactor.preview`,
and `kotlinSavedTestChangeIntToLongParameterTypeVerifiedApply` on
`refactor.apply`. The request, lease rebind, numeric semantics, and rollback
are the same. The read and preview carry `sourceSetKind: "test"` and
`javaEvidence`, with `saved-main-source-classes` for temporary MAIN classes
or `attested-main-output` for captured MAIN outputs. The proof uses the
isolated TEST classpath and the bound MAIN class image.

Saved Kotlin/JVM Extract Method

Discover `kotlinSavedExtractMethodIntExpression` and
`kotlinSavedExtractMethodIntExpressionLeaseRebind` on `refactor.preview`,
and `kotlinSavedExtractMethodIntExpressionVerifiedApply` on `refactor.apply`.
Send `operation: "extractMethod"`, `languageId: "kotlin"`,
`sourceAuthority: {"kind": "saved-snapshot"}`, `arguments: {"methodName": "..."}`
and `kotlinExtractMethodRange: {"path": "...", "range": {"start": ..., "end": ...}}`.
The coordinates use zero-based UTF-16 and must cover exactly the
PSI-proven whole integer expression body of a private, top-level,
zero-argument function in MAIN or its owning TEST source set. Supply the
current snapshot hash, index
generation, Kotlin lease and bound Maven or synchronized Gradle
`javaContext`. The existing one-based line request remains available
for proposal previews.

The managed preview contains one `modifyFile` that inserts the private
helper and replaces the original expression with a call. A partial
selection produces `kotlin.extractSelectionUnsupported` and a conflicting
helper name produces `kotlin.extractNameConflict`. Apply rechecks both
images under lock. After a semantic restart, send the same `planId`
with the current lease and index generation for the same context.
A stale lease returns `kotlin.extractMethodAuthorityStale`.
Use `patch.rollback` with the Apply transaction ID to restore the
original bytes.

Saved Kotlin/JVM Inline Method

Discover `kotlinSavedInlineMethodIntExpression` and
`kotlinSavedInlineMethodIntExpressionLeaseRebind` on `refactor.preview`,
and `kotlinSavedInlineMethodIntExpressionVerifiedApply` on `refactor.apply`.
Send `operation: "inlineMethod"`, `languageId: "kotlin"`,
`sourceAuthority: {"kind": "saved-snapshot"}` and
`kotlinInlineMethodPosition: {"path": "...", "position": {"line": 0, "character": 0}}`.
Place the zero-based UTF-16 cursor on the private helper's declaration name
or its direct call. Operation arguments are empty. Supply the current snapshot
hash, index generation, Kotlin lease and bound Maven or synchronized Gradle
`javaContext`.

The qualified helper is a private, top-level, zero-argument integer expression
in a saved MAIN file or its owning TEST source set. K2 must resolve exactly
one direct call in that file.
One `modifyFile` replaces the call with the parenthesized expression and
removes the helper. Multiple calls yield `kotlin.inlineUsageCardinalityUnsupported`.
A callable reference to the target or a reference without binding proof yields
`kotlin.inlineCallableReferenceUnsupported`. References to other Kotlin
functions are preserved when K2 proves their identities in both images.
Apply checks both images under lock. The same plan can rebind after a Kotlin
restart with unchanged snapshot, context and toolchain. A stale lease or indexed
snapshot returns `kotlin.inlineMethodAuthorityStale`. A change first detected
while checking the bound project returns `java.context.snapshotStale`. Rollback restores the
original bytes by Apply transaction ID. The existing symbol-based request
remains available for proposal previews.

For saved Kotlin TEST, discover `kotlinSavedTestExtractMethodIntExpression`
or `kotlinSavedTestInlineMethodIntExpression` on `refactor.preview`, with the
corresponding `VerifiedApply` suffix on `refactor.apply`. The requests use
the same selections and lease rebind as MAIN. Preview returns
`sourceSetKind: "test"` and `javaEvidence`. The value `saved-main-source-classes`
records temporary MAIN classes built with the isolated MAIN classpath.
`attested-main-output` records captured MAIN outputs. Apply replays both
images with the same TEST classpath and MAIN class evidence. Rollback
reports diagnostics from the verified restored image.

Saved Kotlin/JVM Extract Variable

Discover `refactor.preview.features.kotlinSavedExtractVariableLocalInitializer`
and `kotlinSavedExtractVariableLocalInitializerLeaseRebind`. Enable Apply
when `refactor.apply.features.kotlinSavedExtractVariableLocalInitializerVerifiedApply`
is present and true.

Use `refactor.preview` with `operation: "extractVariable"`,
`languageId: "kotlin"`, `sourceAuthority: {"kind": "saved-snapshot"}`,
`arguments: {"newName": "extracted"}` and
`kotlinExtractVariableRange: {"path": "<workspace-relative .kt>", "range": {"start": {"line": 0, "character": 0}, "end": {"line": 0, "character": 5}}}`.
Supply the current `expectedSnapshotHash`, `expectedIndexGeneration`,
`semanticLease` and evaluated Maven or synchronized Gradle `javaContext`.
The start and exclusive end are zero-based UTF-16 positions.

The first scope is a decimal literal addition that K2 binds to
`kotlin.Int.plus(Int)` inside an unannotated local `val` initializer
in a named function body. The selection can be the whole initializer or
follow its eager left operand through parentheses and primitive `Int`
arithmetic. For example, selecting only `2 + 3` in
`val result = (2 + 3) * probe()` inserts `val extracted = 2 + 3`
before the original declaration and replaces the selected text with the
new local. Surrounding source bytes are preserved.

Partial selections return `kotlin.extractVariableSelectionUnsupported`.
Recognized expressions without a proof of eager evaluation return
`kotlin.extractVariableEvaluationOrderUnproven`. Existing occurrences of
the requested name return `kotlin.extractVariableNameConflict`. The
selected source set must compile with the qualified Kotlin toolchain.

Preview returns one `modifyFile` in `structuredDiff`. Apply accepts the
original `planId` after Kotlin stop/start on the reviewed snapshot,
toolchain and context, using the current generation and semantic lease.
It rechecks the source and staged binding under lock. An outdated lease
returns `kotlin.extractVariableAuthorityStale`. Apply and `patch.rollback`
report one `modify` in `changedFiles`, and rollback restores the original
bytes for the Apply transaction ID.

The [Extract Variable feature](../features/kotlin-jvm-extract-variable.feature)
owns the executable contract for `REQ-KOTLIN-EXTRACT-VARIABLE-001`.
The [ARC42 crosscutting view](arc42/08-crosscutting-concepts.adoc) owns
the shared transaction boundary.

Saved Kotlin/JVM Inline Variable
- `refactor.preview.features.kotlinSavedInlineVariableLocalInitializer`
- `refactor.preview.features.kotlinSavedInlineVariableLocalInitializerLeaseRebind`
- `refactor.apply.features.kotlinSavedInlineVariableLocalInitializerVerifiedApply`

`refactor.preview` takes `operation: "inlineVariable"`, `languageId: "kotlin"`,
`sourceAuthority: {"kind": "saved-snapshot"}` and
`kotlinInlineVariablePosition: {"path": "<workspace-relative .kt>", "position": {"line": 0, "character": 0}}`.
The cursor uses zero-based UTF-16 and points to the saved local declaration or
its compiler-proven read. Operation arguments are empty. Send the current
`expectedSnapshotHash`, `expectedIndexGeneration`, `semanticLease` and evaluated
Maven or synchronized Gradle `javaContext`.



```kotlin
    val local = 2 + 3
    val result = local * probe() + next()
```

becomes

```kotlin
    val result = (2 + 3) * probe() + next()
```

K2 must bind the initializer to primitive `Int.plus(Int)`. The proof
requires one exact read of the local, in the next declaration on the
eager left path of an unannotated local `val` in a named function body.
The staged K2 proof rechecks the insertion, absence of the old declaration
and preservation of the enclosing primitive arithmetic. The first slice
covers a whole-line declaration and a plain decimal literal sum.
Maven and Gradle qualifier fixtures retain calls to same-module Java.

`kotlin.inlineVariableSelectionUnsupported` indicates a missing supported
local binding. `kotlin.inlineVariableEvaluationOrderUnproven` covers an
effectful initializer, a conditional or otherwise unproved evaluation
path, or incomplete compiler evidence. `kotlin.inlineVariableUsageCountUnsupported`
covers zero or multiple proven reads. `kotlin.inlineVariableAuthorityStale`
covers an outdated snapshot, generation or lease. Refusals leave sources
and journal untouched.

The successful response carries one `modifyFile` in `structuredDiff`.
Verified Apply accepts the same `planId` after Kotlin stop/start with the
reviewed snapshot, context and toolchain. Apply and rollback each report
one `modify` in `changedFiles`. Rollback uses the Apply transaction ID
and restores source bytes.

The [Inline Variable feature](../features/kotlin-jvm-inline-variable.feature)
owns the executable contract for `REQ-KOTLIN-INLINE-VARIABLE-001`.
The [ARC42 crosscutting view](arc42/08-crosscutting-concepts.adoc) owns
the shared transaction boundary.

For saved Kotlin TEST, discover `kotlinSavedTestExtractVariableLocalInitializer`
or `kotlinSavedTestInlineVariableLocalInitializer` on `refactor.preview`.
For each operation, the corresponding feature on `refactor.apply` adds
`VerifiedApply`, and the feature on `patch.rollback` adds
`RollbackDiagnostics`. The request shapes, evaluation rules, refusals
and lease rebind stay the same. The preview adds `sourceSetKind: "test"`
and `javaEvidence`. `saved-main-source-classes` records disposable MAIN
classes compiled using the MAIN classpath. `attested-main-output` records
captured MAIN outputs. Apply requires the same isolated TEST classpath,
MAIN class image and K2 proof under lock. Exact rollback can reuse the
clean verified pre-image.

Saved Kotlin/JVM Organize Imports

Discover this row through `refactor.preview.features.kotlinSavedOrganizeImports`
and enable Apply only when
`refactor.apply.features.kotlinSavedOrganizeImportsVerifiedApply` is true.
Use `refactor.preview` with `operation: "organizeImports"`,
`languageId: "kotlin"`, `arguments: {"file": "<workspace-relative .kt>"}`
and `sourceAuthority: {"kind": "saved-snapshot"}`. Supply the current
`expectedSnapshotHash`, `expectedIndexGeneration`, `semanticLease` and
evaluated Maven or synchronized Gradle `javaContext`.

A successful preview returns `planId`, `managedWriteAuthority: "managed-stable"`
and `contextHash`. K2 checks each explicit directive proposed for removal
and compares ordered bindings for the complete staged edit.
Resolved direct static Java fields include the declaring JVM owner, name
and exact field descriptor in that comparison. The provider joins the FIR
binding to a unique class image in the selected JDK or evaluated classpath.
For example, `Stamp.EPOCH` with `import java.time.Instant as Stamp` binds
to `java.time.Instant#EPOCH:Ljava/time/Instant;`. Duplicate owner binaries,
unproved field names or descriptors and multi-release variants of that class
produce `kotlin.usageExternalFieldUnsupported`. Retained aliased and
wildcard directives preserve their bytes. Layout follows captured
`.editorconfig` with the supported
`ij_kotlin_imports_layout` grammar or captured official Gradle style.
Evaluated Gradle captures `gradle.properties` at the workspace root and
project directories as declaration evidence alongside `.editorconfig`.
An uncaptured ancestor style file or a comment inside or adjoining the
import block produces a refusal. Comments elsewhere in the file are
outside the edited range.

Apply sends `planId`, the original snapshot and context, and a current
Kotlin lease and index generation. When
`refactor.preview.features.kotlinSavedOrganizeImportsLeaseRebind` is
true, the same pending plan can be applied in the same daemon after
`kotlin.semantic.stop` and `kotlin.semantic.start` with identical
saved snapshot, JVM context and toolchain. Fetch the new generation from
`index.status`. The old lease is refused and synchronized Gradle context
can be reused. The gate rechecks bindings and style under the workspace
lock. Use `patch.rollback` with the returned `transactionId` to restore
the original bytes.

For the owning Kotlin TEST source set, discover
`kotlinSavedTestOrganizeImports` on `refactor.preview` and
`kotlinSavedTestOrganizeImportsVerifiedApply` on `refactor.apply`.
The same request returns `sourceSetKind: "test"` and `javaEvidence` in
preview. `saved-main-source-classes` means MAIN was compiled in temporary
storage from the isolated MAIN classpath. `attested-main-output` means
the checks used captured MAIN outputs. The counterfactual and locked gate
use the same TEST classpath and MAIN class image. A changed classpath
invalidates Apply. `kotlinSavedTestOrganizeImportsRollbackDiagnostics`
on `patch.rollback` identifies restored-image diagnostics backed by the
verified pre-image.

Preview carries the project-style warning in `warnings` (array of
strings). Its `diagnosticsAfterPreview` entries have `severity`
(`ERROR`, `WARNING`, or `INFO`) and `message`, with optional `code`,
`evidence`, `category`, `file` and one-based `line`. Apply carries
verified `diagnostics` with `severity` (`error`, `warning`, or
`information`) and `message`. Fields `code`, `path`, `line`,
`column`, `evidence` and `category` are nullable. Line and column are
one-based. `diagnosticsTruncated` is a boolean. The project-style warning
belongs to the preview. For planning refusals, `error.data.refusalCode` distinguishes
`kotlin.organizeImportsStyleUnavailable` and
`kotlin.organizeImportsStyleUnsupported` from
`kotlin.organizeImportsShapeUnsupported`.
[ARC42](arc42/appendix-requirements.adoc) owns integrated qualification.

Saved Kotlin/JVM Format Document

Discover `refactor.preview.features.kotlinSavedFormatDocument` and
`refactor.preview.features.kotlinSavedFormatDocumentLeaseRebind`.
Use `refactor.preview` with `operation: "formatFile"`, `languageId: "kotlin"`,
`sourceAuthority: {"kind": "saved-snapshot"}` and
`arguments: {"file": "<relative .kt>", "formatterJar": "<absolute JAR path>"}`.
Supply the saved snapshot hash, Kotlin semantic lease, index generation and
the evaluated Maven or synchronized Gradle `javaContext`.

The caller provisions the official standalone KtLint 1.5.0 JAR separately
from the RefactorKit runtime. Its SHA-256 is
`a27854622198800f50971a049dcdba38f2105d47e7e7258786c7d28045c5735d`.
The daemon verifies the JAR and runs it on an isolated copy.
[Upstream KtLint release](https://github.com/ktlint/ktlint/releases/tag/1.5.0)

The qualified profile uses a single captured ancestor `.editorconfig`,
a single `[*.kt]` section, `indent_style = space`, `indent_size` of 2,
4 or 8 and `end_of_line = lf`. Optional keys include
`insert_final_newline` (default true), `charset = utf-8`,
`ktlint_code_style = ktlint_official` and `ij_kotlin_imports_layout`
(for Organize Imports). The bounded KtLint rules apply indentation,
trailing whitespace, final newline, and operator, brace and comma spacing.
A separate Kotlin PSI comparison requires identical parsed structure,
non-layout tokens, comments and complete string literals. It refuses
changes to comment text, raw strings or other content. K2 checks both
versions in the same JVM context.

A successful preview returns `managedWriteAuthority: "managed-stable"`,
`planId`, the usual preview diagnostics and a `formatter` object with
`id`, `sha256`, `stylePath` and `styleSha256`. Enable Apply when
`refactor.apply.features.kotlinSavedFormatDocumentVerifiedApply` is true.
Apply uses the same plan, snapshot and context, plus the current Kotlin
lease and index generation. When the rebind flag is true, the same plan
survives Kotlin stop/start in the same daemon with identical snapshot,
context and toolchain. The gate checks K2, formatter and style under lock.
`patch.rollback` uses the transaction ID to restore original bytes.

For saved Kotlin TEST, discover `kotlinSavedTestFormatDocument` on
`refactor.preview` and `kotlinSavedTestFormatDocumentVerifiedApply` on
`refactor.apply`. The same request returns `sourceSetKind: "test"` and
`javaEvidence` with either `saved-main-source-classes` or
`attested-main-output`. The K2 preview and Apply gate require the same
isolated TEST classpath and the same verified MAIN class image. The
formatter attestation and lease rebind have the same wire shape as MAIN.
Discover `kotlinSavedTestFormatDocumentRollbackDiagnostics` on
`patch.rollback` for diagnostics backed by the verified pre-image.

Style acquisition includes the workspace root for Maven and Gradle and
captured reactor POM directories.
[ARC42](arc42/appendix-requirements.adoc) owns integrated qualification.

Java `hover` returns the exact selected range, binding-derived Java
signature, qualified identity, bounded Javadoc and warning-derived completeness.
Java `references` uses the same authority, accepts `includeDeclaration`
(default `true`) and a limit up to 1,000, and returns deterministic locations with
total/returned/truncation metadata plus `complete` and JDT warning count. Responses report compiler provenance, source
content hash, resulting index generation and cache counters without exposing
binding keys.

TypeScript/JavaScript `documentSymbols`, `completion`, `hover` and `signatureHelp` additionally accept
`sourceAuthority.kind=immutable-editor-overlay`, versioned existing documents and
the active `semanticLease`. The selected path must be in the overlay. RefactorKit
queries the derived provider snapshot, rejects stale versions, restores saved LSP
documents before returning, and reports provider/overlay hashes without echoing
content. Completion and hover additionally require a zero-based UTF-16
`position`. Completion returns bounded typed candidates, replacement ranges,
additional text edits, snippet/plain-text format, commit characters and explicit
incompleteness. Provider completion commands are not executed. Hover returns bounded typed
plaintext/Markdown sections plus an optional exact range. Signature help returns
bounded overloads, exact parameter-label spans, and active signature/parameter
state. The response schema is
[`api-0.2-intelligence-query-schema.json`](api-0.2-intelligence-query-schema.json).

The daemon recursively watches saved workspace files after `project.open` without
creating metadata. `workspace.watch.status` reports active/failed state, bounded
directory/event counters, overflow and refresh count. `workspace.refresh` forces
a rescan and returns the new snapshot/generation, change counts, a bounded path
sample, invalidated providers and stopped semantic languages; result schema:
[`api-0.2-workspace-refresh-schema.json`](api-0.2-workspace-refresh-schema.json).
Automatic refresh
runs before later requests after coalesced events. Watcher failure or the 4,096-
directory bound falls back to refresh-before-request.

`intelligence.cancel` accepts a semantic `requestId`. A queued or running query
finishes with JSON-RPC error `-32800`. Running LSP operations receive
`$/cancelRequest`; acknowledged cancellation preserves the provider lease, while
no acknowledgement within 250 ms stops the provider. Cancellation never
publishes partial semantic results.

## Open a saved Kotlin JVM test source

Check `kotlin.testSource.features.savedJvmTestIdentity` in the method catalogue
from `server.capabilities`. Maven and Gradle supply the test identity and
execution results. The daemon resolves saved declarations in the selected
effective TEST source set. The `mixedJavaTestOutputs` feature on
`kotlin.testSource` adds a Kotlin TEST that calls Java from the same TEST.
After an explicit build, the daemon recompiles the saved Java TEST sources in a
disposable overlay with the selected SDK's javac, annotation processing
disabled, and the attested TEST classpath. It compares the reconstructed
classes byte for byte with the unique owned outputs before passing only the
verified Java classes to K2. This scope covers ordinary javac output with
default debug information or full debug information.

The separate `javaCallsKotlinTestOutputs` capability admits Java TEST that
depends on saved Kotlin TEST in the same scope. The Kotlin TEST sources must
compile independently of Java TEST. The daemon reproduces the Kotlin classes
and module metadata, compares them to the owned output, then uses the private
Kotlin image to replay javac. The combined live TEST class inventory must match
the two replayed images. Gradle supplies the evaluated Kotlin compiler module
name. The Maven case uses the Kotlin test compiler's default artifact-based
module name. Missing or unproven Kotlin output, bytecode drift and competing
Kotlin origins return `kotlin.testKotlinOutputsUnavailable`,
`kotlin.testKotlinBinaryStale` and `kotlin.testKotlinBinaryAmbiguous`,
respectively. The request and response shape stays the same.

With `reciprocalJavaKotlinTestOutputs`, Kotlin TEST may also use Java TEST in
the same source set. The initial K2 pass sees only the owned saved Java
sources alongside the evaluated classpath. After both compiled outputs match
their build images, a final K2 pass uses the verified Java binaries and must
reproduce the same Kotlin bytecode and module metadata. Only that final pass
can supply the returned ranges. Existing missing-output, drift and
competing-origin refusals also apply to this case.

Send `requestId`, `expectedSnapshotHash`, `semanticLease`, and the same bound
`javaContext` object as saved Kotlin navigation. Pass the exact `providerId`,
`moduleId`, and `sourceSetId` from the evaluated context. Use the Kotlin
compiler source set for Maven when the plugin declares a separate test
execution. Send the package-qualified JVM `className` for a top-level Kotlin
class. Add `methodName` for an ordinary declared JVM method with descriptor
`()V`. An optional `methodDescriptor: "()V"` disambiguates overloads. Leave
both method fields absent for class navigation.

A ready result contains `schemaVersion: 1`, `requestId`, `status: "ready"`,
`snapshotHash`, `contextHash`, `semanticLease`, and `classLocation`. A method
request also returns `methodLocation`. Each location has a workspace-relative
`path`, zero-based UTF-16 `range`, and saved `contentSha256`. Compare the
digest with the target document before using the range.

A refusal contains `schemaVersion: 1`, `requestId`, `status: "refused"`, and
`failure {code, message}`. `kotlin.testSourceClassNotFound` means an exact JVM
class was absent after complete Kotlin declaration analysis. A consumer can
then try Java resolution in the same build-tool scope. Keep
`kotlin.testSourceMethodAmbiguous`, `kotlin.testSourceIdentityUnsupported`,
`kotlin.testSourceOwnerUnavailable`, `kotlin.testSourceUnavailable`, stale
lease, and stale context or snapshot as refusals. In a mixed TEST,
`kotlin.testJavaOutputsUnavailable` covers absent or unproven Java TEST output
or classpath, `kotlin.testJavaBinaryStale` covers a failed byte comparison or
drift, and `kotlin.testJavaBinaryAmbiguous` covers competing class origins.
Compiler or source-set failures can also return their own typed refusal. See
[ARC42](arc42/appendix-requirements.adoc#kotlin-jvm-test-source) for qualification.

## Experimental TypeScript/JavaScript semantic session

After `project.open`, callers may start one explicit language session:

```json
{"jsonrpc":"2.0","id":20,"method":"typescript.semantic.start","params":{"languageId":"typescript","nodeExecutable":"/tools/node","languageServerPackageRoot":"/tools/typescript-language-server","typeScriptPackageRoot":"/tools/typescript"}}
```

No PATH lookup or workspace-local executable/package root is accepted unless the
corresponding explicit boolean policy is supplied. The response reports bounded
server/capability/executable/argument hashes, the owned local process ID, and
semantic completeness, never raw arguments or environment values. Startup also
requests a saved-snapshot declaration projection and, when qualified, atomically
adds it to `WorkspaceIndex` with language-server evidence and a path-free
provenance hash. The nested `index` result reports ready/refused status, generation,
symbol count and truncation. Projection is bounded to 256 source files, 50,000
symbols and one 30-second aggregate deadline; timeout, evidence drift, invalid
ranges or unsafe paths publish no partial provider partition. A request timeout
or protocol failure stops the worker and refuses startup/restart rather than
issuing a dead semantic lease.

If that process crashes, `typescript.semantic.restart` is the only restart path:
it requires the original snapshot, preserves provenance, rotates the lease and
refreshes the provider partition under the same bounds. `typescript.semantic.stop`
is idempotent and removes the TypeScript/JavaScript provider partition.

Once started, `symbol.search`, `symbol.definition`, `symbol.references`, and
`diagnostics` accept `languageId=typescript|javascript`. Semantic rename uses:

```json
{"jsonrpc":"2.0","id":21,"method":"refactor.preview","params":{"operation":"renameSymbol","languageId":"typescript","symbol":"lsp-symbol-v1:<sha256>","arguments":{"newName":"AccountService","allowExternalConsumers":"false","allowDynamicReferences":"false"}}}
```

A caller may provide zero-based `arguments.file`, `arguments.line`, and
`arguments.character` instead of `symbol`. Preview remains non-writing. Apply
uses the retained language-specific exact diagnostics gate, explicit daemon
authorization, `PatchEngine`, WAL and rollback. A successful apply closes semantic
sessions because their original snapshot is stale.

## Maven reactor and source-root relocation

`project.open` builds Maven effective models offline and does not execute plugins.
Set `resolveDependencies=true` only for explicit anonymous Maven Central
resolution; Maven settings and credentials are never loaded. `refactor.preview`
accepts the rename-only relocation contract:

```json
{"operation":"moveSourceRoot","arguments":{"from":"domain/src/main/java","to":"domain-relocated/src/main/java"}}
```

A successful result is retained and applied through normal `refactor.apply`; the
resulting transaction is rolled back through `patch.rollback`. A refused result
uses `PLAN_REFUSED (-32001)` and `error.data.refusalCode` with a typed
`sourceRoot.*`, `buildModel.unavailable`, or `classpath.unavailable` value.
Protocol paths always use `/`. `diagnostics` accepts optional `verbose=true` to
show derivative JDT errors otherwise suppressed behind a typed module root cause.
The additive `languageId=jvm` route deterministically combines Java JDT and Kotlin
K2 rows for the saved snapshot, tags each row with its owning language and retains
a concise `kotlin.toolchainNotConfigured` root when Kotlin inputs are unavailable;
see `docs/requirements/mixed-jvm-diagnostics.md`.

For standalone Java diagnostics, optional `jdkHome` is the explicitly selected
project SDK; CLI uses `--jdk-home`. SDK27 has separately qualified native API
diagnostics for source/target8,17,25 on Maven and evaluated Gradle9.8.1; release17
still selects API17, including declared plain Java. This does not enable source27
analysis. V2-v5 SDK API-profile values include27 while their source-level bound
remains25; closed property sets and API versions are unchanged. Legacy source26
acquisition returns `java.context.sourceLevelUnsupported`; v6/v7 retain their
independent metadata/semantic policies. See [SDK27 authority](arc42/appendix-requirements.adoc#java-sdk27-native-api-provider-matrix-2026-11-14).
 SDK21/25 with complete `source=8,target=8`
compiler facts uses native SDK APIs, while `--release 8` retains API8. The runtime
property/environment fallback remains available for historical release analysis;
it does not authorize source/target compilation without an explicit project SDK.
Missing explicit source/target SDK emits `java.platform.explicitJdkRequired`;
custom system/compiler facts emit `java.platform.compilerApiUnqualified` rather
than clean diagnostics or derivative type-resolution errors. Compiler SDK pins
must match the selected SDK. Java module filtering excludes unrelated providers,
including TypeScript projects with the same module name.

Maven auxiliary inputs that also occur in generic source inventory are promoted
to one source classification only when captured contents agree. Different captured
contents fail with the existing source-capture `INPUT_CHANGED` classification
before evidence attachers; files and unrelated auxiliary metadata are retained.
This repairs project.open on Maven workspaces containing report JavaScript.
No IDE-specific exclusion, build, processor or user-code execution is introduced.

Exact local qualification and limits:
`.refactorkit/runs/java-diagnostics-sdk-selection-r001/handoff.json`, linked to
[ARC42 SDK diagnostics](arc42/appendix-requirements.adoc#java-standalone-diagnostics-sdk-selection-2026-11-14).
No wire field/version changes: diagnostics still returns its existing structured
array. The original library Path-based method remains compatible; the additional
typed selection separates project SDK from release fallback.

SDK-source and dependency-source declaration navigation now have separate bounded
qualification for source8 with SDK21/25 APIs. They select the owning Java source
set's API profile independently of consumer grammar, including flat roots shared
with JavaScript. Exact JRT module/class provenance, binary/source identity,
archive integrity and closed editor-frame guards remain required. Historical
release8 sources on SDK21 remain unavailable; a missing src.zip remains unavailable.
No request field, schema or capability flag was added. Immutable runtime paths,
checksums, source/runtime tests and the old/new comparison are recorded in
`.refactorkit/runs/java-sdk-source-api-selector-r003/handoff.json`; integrated
authority is [ARC42](arc42/appendix-requirements.adoc#java-source-navigation-api-profile-2026-11-14).
Consumer acceptance and broader source/target, Gradle and resource matrices remain
open. A subsequent candidate qualifies Java compiler diagnostics over immutable
editor drafts through `intelligence.query` with `languageId: "java"`,
`kind: "diagnostics"`, the existing `javaContext` and `sourceAuthority` frame.
Discover `javaImmutableEditorOverlayDiagnostics` in that method's feature flags.
`diagnostics.v2` continues to accept TypeScript/JavaScript only.

The new result has `coverage: "compiler-errors"`, `complete`, `items`, `total`,
`provenanceHash` and `analyzedSourceCount`, plus the existing snapshot/generation,
context/platform/provider-snapshot and exact document version/content attestations.
Items have error severity, code/message and UTF16 path/range locations. Analysis
uses all captured Java: saved sources plus supplied draft replacements. Thus
`analyzedSourceCount` may exceed the number of draft documents. Clients must capture
all open unsaved Java buffers and discard results if the draft set or its versions/
content change; buffers never communicated cannot be attested by the server.
Compiler-error completeness does not include lint warnings or project-build parity.

Optional `limit` must be an integer in 1..500. Count/message budgets refuse with
`java.diagnostics.limitExceeded`, without partial items or a complete assertion.
Stale frames and changed SDK/context retain typed refusals. Queued cancellation
retains JSON-RPC `REQUEST_CANCELLED` (-32800), clears registration and permits
request-ID reuse. Saved and editor diagnostics now report cross-file duplicate
native TYPE identities within one Java module/source set; separate modules and
main/test compilations remain separate. The route never builds or runs user code.

Exact candidate, real messages, limits and qualification:
`.refactorkit/runs/java-editor-sdk-diagnostics-r002/handoff.json`, with authority in
[ARC42 editor diagnostics](arc42/appendix-requirements.adoc#java-editor-compiler-diagnostics-2026-11-14)
and [cross-source collisions](arc42/appendix-requirements.adoc#java-editor-cross-source-type-collisions-2026-11-14).
Local qualification is complete; independent IDE/native/GUI acceptance is pending.
No default installation or full M2/0.8 promotion is implied.

After an explicitly authorized Gradle sync, the evaluated Java source-set and
compiler generated-output roots now populate `sourceRootEvidence`. Every root
has exact provider, source-set and installed `java`/`java-base` plugin ownership;
`executionId` is the corresponding `JavaCompile` task path as metadata, not task
execution. Normal roots use `build-plugin` origin; roots reported as generated by
Gradle use `generated`. Source-root coverage, uniqueness, origin and task/source-set
agreement are validated before publishing the model. Unknown/inconsistent exports
refuse `gradle.sync.sourceRootProvenanceUnavailable`; partial ownership retains
`java.context.sourceRootProvenanceIncomplete` at diagnostics. No directory-name
heuristic or consumer-side reconstruction supplies authority.

The new qualified candidate supports the bounded Gradle 9.8.1/SDK21,25 source8/
target8 and release8 editor cells, custom and pre-existing generated inputs. Its qualification
runs no JavaCompile task; editor queries do not re-evaluate Gradle. Reacquire the
snapshot/context after sync: the authoritative model now includes provenance,
so its hashes can differ from the preceding candidate. A changed build with a
pinned generation retains `intelligence.indexStale` before the Java context check.

Exact immutable paths, SHA256, messages and limits:
`.refactorkit/runs/java-gradle-source-root-provenance-r003/handoff.json`.
[ARC42 Gradle provenance](arc42/appendix-requirements.adoc#gradle-evaluated-source-root-provenance-2026-11-14)
owns integrated status. No new public wire key, capability flag, API/source version or
default installation changes. Independent IDE acceptance and full 0.8 remain open.


For Java/Maven `moveClass`, the operation-specific dispatcher admits exact JDT
plans, returns REQ-003 non-managed guidance for bounded enumerable authority
defects, or projects broad legacy lexical uncertainty as schema-v1
`LEXICAL_FALLBACK_REVIEW`. The lexical-review result is explicitly
`NOT_SEMANTICALLY_PROVEN`, exposes no `planId` or edit, and is retained only in a
bounded edit-free audit cache under its deterministic non-capability
`operationId`. `refactor.apply` accepts exactly one of `planId` or `operationId`:
a still-known lexical operation returns `PLAN_VALIDATION_FAILED (-32008)` with
`evidence.insufficient` and the same envelope in `error.data`, before lock/WAL;
unknown or evicted identities return `INVALID_PARAMS (-32602)`.

## Java plan-only preview command dispatch

For `renameClass`, `renameMember`, `moveSourceRoot`, single-file Java
`organizeImports`, and `safeDelete`, `DaemonSession` now completes the existing
JSON-RPC parsing, alias/default conversion, required-field checks, and unknown-
operation handling before constructing one sealed `JavaRefactoringPreviewCommand`.
It then calls the fieldless `JavaRefactoringPreviewDispatcher` with the current
session snapshot and current Java adapter. An internal per-call invoker seam maps
the command to one unchanged default planner and returns the exact planner result
or exception. Refused-plan conversion, pending-plan admission, and structured
plan rendering remain daemon-owned after dispatch.

This is an internal implementation reconciliation, not a protocol revision.
`refactor.preview` method/operation names, arguments, response and error shapes,
stability classifications, `server.capabilities`, external schemas, and
capability catalogues are unchanged. The boundary excludes `moveClass`, all
other-language/mixed/experimental/Maven routes, CLI/LSP, multi-file imports,
diagnostics, lifecycle, managed apply/rollback, persistence, and
`ManagedApplyInvoker`.

Bounded OpenJDK 21.0.11 source-built/in-process acceptance passed all four
requirements/eight cases/94 steps (log SHA-256
`10c805b67306026cb4ab4a79de9b7258c712e28aaf0bb0070279edbbc44914f5`).
The corrected REQ-003 case uses public daemon and MCP session dispatch for all
five operations plus missing, unknown, and refused paths and verifies no preview
writes/residue. Daemon regression remained 58/58 within the combined zero-
failure Java/daemon/MCP regression receipt SHA-256
`9a1cb587e7e377682a09353f470140a76e4dae1e5cb42a727f8ed346e2a0e9b1`.
Final dated mutable whole-working-tree source-built verification on 2026-08-01
used OpenJDK 21.0.11 and
`./gradlew --no-daemon --rerun-tasks check goldenTest`: `BUILD SUCCESSFUL` in
6m 54s; 1045 tests were discovered, 817 executed, 228 skipped/tag-filtered,
zero failures/errors, 140 XML files were produced, and 79 tasks executed; log
SHA-256
`fddde07b954c36898252e510ad07758408f2c9b4e35b9102a5e71d7dd518d535`.
The targeted affected-module static command passed (log SHA-256
`8f29ec9da3ff6a96d0044423e8ac1f415b2651ce0870fab9b2b86d6f5f007c33`).
The classification is deliberately non-zero: the full targeted log contains no
finding owned by `JavaRefactoringPreviewCommand`,
`JavaRefactoringPreviewDispatcher`,
`ExistingJavaRefactoringPreviewPlannerInvoker`, daemon `refactorPreview`, MCP
`toolPreviewRefactoring`, or the five changed generic decoder helpers. Exactly
48 reviewed/non-blocking slice-local glue findings remain: Java-module command
glue 24 (15 NP, 6 RCN, 1 Dm, 2 BC) and CLI real-surface glue 24 (13 NP, 7 RCN,
4 BC). Dispatcher-method references are generated Kotlin nullability analysis at
glue call sites, not production-method findings. Wider configured SpotBugs/PMD
baselines remain non-blocking; aggregate static cleanliness and numerical
coverage are not claimed. This dated mutable source-built aggregate complements
the focused source-built/in-process receipt and does not qualify packaged,
native, cross-platform, concurrent, crash-restart, general-orchestration, or
numerical-coverage behavior.

## External Java import preview

`java.importExternalClass` is preview-only. `targetDirectory` is an existing
workspace-relative filesystem directory; RefactorKit derives module, source root,
source set, and package. Legacy `targetPackage` is a logical Java package and
continues to work. If both are supplied they must agree.

Importer responses use normalized lower-case values and retain temporary API
`0.2` aliases (`legacyStatus`, `legacyRiskLevel`, `legacyEvidence`,
`affectedFilePaths`, `applyEligible`, and legacy provenance names).
Representative fields:

```json
{
  "planId": "plan-...",
  "operation": "importExternalJavaClass",
  "status": "preview",
  "legacyStatus": "PREVIEW",
  "summary": "...",
  "confidence": 0.9,
  "riskLevel": "low",
  "evidence": ["structural"],
  "affectedFiles": [
    {"change":"create","path":"module/src/main/java/com/example/Foo.java","previousPath":null,"primary":true}
  ],
  "placement": {
    "moduleName": "module",
    "sourceRoot": "module/src/main/java",
    "sourceSet": "main",
    "packageName": "com.example"
  },
  "renderedDiff": "--- /dev/null\n+++ b/module/src/main/java/com/example/Foo.java\n...",
  "structuredDiff": [
    {
      "path": "module/src/main/java/com/example/Foo.java",
      "change": "create",
      "previousPath": null,
      "hunks": [{
        "oldStart": 0,
        "oldLines": 0,
        "newStart": 1,
        "newLines": 3,
        "lines": ["+package com.example;", "+", "+public class Foo {}"],
        "truncated": false
      }],
      "truncated": false
    }
  ],
  "diagnosticsAfterPreview": [],
  "applyEligibility": {
    "eligible": true,
    "blockers": [],
    "acknowledgementRequirements": []
  },
  "staleness": {"stale":false,"reasons":[]},
  "snapshot": {"hash":"...","validatedOnApply":true},
  "provider": {"name":"refactorkit-java-external-importer","version":"..."}
}
```

The diff is derived from the exact retained `WorkspaceEdit`, never from a second
planning pass. Create, modify, move, and delete have explicit change kinds. Files
are ordered by protocol path; hunks preserve deterministic plan content. Source
may appear in this caller-facing preview only—never in errors, events, logs, or
stderr. No raw HTML is emitted.

Diff limits are returned in `diffLimits`; `diffTruncated` and
`diffTruncationReasons` declare every truncation:

- combined rendered/structured source-line budget: 524,288 UTF-8 bytes;
- files: 128;
- hunks per file: 64;
- lines per hunk: 2,000.

## Virtual diagnostics and eligibility

Preview applies the exact edit through `WorkspaceEditSimulator`, then runs the
Java/JDT provider against the virtual post-image. It does not modify workspace
files. At most 500 structured diagnostics, 262,144 UTF-8 bytes total, and
4,096 characters per message are returned; `diagnosticsTruncated` reports
overflow. Paths use `/`; line and column are one-based.

Preview diagnostics are advisory evidence calculated at planning time. They are
not copied into `PatchPlan.diagnosticsAfterPreview` as approved errors. Any new
ERROR compared with the pre-image becomes an `applyEligibility.blockers` entry,
so the plan is not retained or applicable. Apply independently rescans the
workspace and reruns the central JDT diagnostics gate under the workspace lock;
preview success never bypasses apply-time validation.

For `licensePolicy=warn`, unknown/high-risk provenance remains eligible but adds
an acknowledgement requirement; the explicit apply RPC is the audited approval.
Unknown license uses conservative `high` risk because core API `0.2` has no
`UNKNOWN` risk enum. `block-unknown` returns `status=refused` and is not pending.

## Apply and rollback

Managed apply uses an exact retained `planId`. A lexical-review `operationId` is
audit correlation only and can never reach this managed result:


```json
{
  "status":"applied",
  "planId":"plan-...",
  "transactionId":"transaction-...",
  "changedFiles":[{"change":"create","path":".../Foo.java","previousPath":null,"primary":true}],
  "changedFilePaths":[".../Foo.java"],
  "primaryFile":".../Foo.java",
  "diagnostics":[],
  "diagnosticsTruncated":false,
  "snapshotHash":"...",
  "provider":{"name":"RefactorKit","version":"..."}
}
```

Rollback derives inverse change kinds from the WAL's retained forward edit:

```json
{
  "status":"rolledBack",
  "transactionId":"transaction-...",
  "rolledBack":true,
  "changedFiles":[{"change":"delete","path":".../Foo.java","previousPath":null,"primary":false}],
  "changedFilePaths":[".../Foo.java"],
  "diagnostics":[],
  "diagnosticsTruncated":false,
  "snapshotHash":"...",
  "provider":{"name":"RefactorKit","version":"..."}
}
```

Create rollback is delete, delete rollback is create, modify remains modify, and
move reverses source/target. Normal rollback remains post-image conflict-safe;
force remains explicit. Filesystem bytes/metadata are restored by the existing
WAL contract.

The daemon now delegates only shared rollback-entry mechanics to core
`ManagedRollbackExecutor`: exact raw-ID parsing, one pre-lock journal lookup using
`JOURNAL_RECORD` visibility, an allow preflight, and one public
`PatchEngine.rollback` call. The resolved pre-lock record remains available for
the inverse `changedFiles` projection. Response/error rendering, diagnostics,
workspace/index refresh, pending-plan clearing, and lexical-audit lifecycle remain
daemon-owned, so this extraction adds no method, request, response, error-code,
or authority change. CLI, managed LSP, and MCP deliberately use the executor's
narrower `APPLIED_ONLY` visibility.

For managed apply, daemon and MCP also share the stateless
`ManagedApplyDiagnosticsGateSelector`. The daemon supplies its current Java and
Kotlin adapters and keeps external semantic-adapter lookup in its existing
resolver. Selection returns the existing lazy gate without running diagnostics;
`PatchEngine` still invokes it under lock and owns regression refusal, WAL,
post-image verification, and automatic rollback. Pending-plan/lease validation,
authorization, response rendering, post-success bounded diagnostics, index and
adapter lifecycle remain daemon-owned. This adds no method, request, response,
error-code, capability, or authority change. CLI, managed LSP, recipes, and
testkit retain their existing different gate-selection paths.

Daemon project open, saved-workspace refresh, managed-apply baseline/post-image,
and rollback refresh now obtain their mixed snapshots through the shared core
`WorkspaceSnapshotComposer`; MCP uses the same composer at its existing scan and
mutation-refresh points. The daemon still supplies its configured
`JavaProjectScanner`, exact TS/TSX/JS/JSX `GenericProjectScanner`, conditional
TypeScript build-model attachment, and current optional Kotlin/JVM attachment on
every invocation. An empty script inventory remains exact Java-snapshot
pass-through before optional Kotlin attachment.

The composer changes no JSON-RPC method, request, response, error, capability, or
write authority. Saved-workspace watcher timing, refresh refusal/rendering,
`WorkspaceIndex` reconciliation, pending plans, lexical audit, semantic leases,
post-apply scan-before-adapter-cleanup, and stored snapshot replacement remain in
`DaemonSession`. It performs no write, lock, WAL, transaction, apply, recovery, or
rollback action. CLI and LSP are outside this extraction.

The importer primary file is the file for the sole public top-level type. With
multiple public types it is the first declaration in source order, independent
of set/map or diff ordering.

## Portable paths and capabilities

Every workspace-relative protocol path uses `/` on all hosts. This includes file
changes, primary/source-root paths, diffs, diagnostics, conflicts/evidence, apply,
and rollback. Absolute workspace/module roots remain native descriptive paths.

`server.capabilities` advertises importer features explicitly:

```json
{
  "name":"java.importExternalClass",
  "stability":"experimental",
  "requiresProject":true,
  "writesWorkspace":false,
  "features":{
    "targetDirectory":true,
    "preview":true,
    "renderedDiff":true,
    "structuredDiff":true,
    "previewDiagnostics":true,
    "apply":true,
    "discard":true,
    "rollback":true
  }
}
```

See [Integration contracts](integration-contracts.md),
[External class importer](external-class-importer.md),
[Resource limits](resource-limits.md), and
[Transactionality audit](transactionality-audit.md).

## C compiler declaration search

After `project.open`, `symbol.search` accepts `languageId=c`, an explicit
`expectedSnapshotHash` from that open response, and configured `clang`, `clangd`
and `clangFormat` executable paths. The qualified examples use Clang tooling
22.1.8 and complete captured C11/C17 translation-unit contexts.

```json
{"jsonrpc":"2.0","id":31,"method":"symbol.search","params":{"languageId":"c","query":"value","expectedSnapshotHash":"<project.open snapshotHash>","clang":"/qualified/usr/bin/clang-22","clangd":"/qualified/usr/bin/clangd","clangFormat":"/qualified/usr/bin/clang-format","limit":100}}
```

The existing result array contains the usual id/name/kind/file/line and a
zero-based character, plus `cKind`, `lookupSpace`, `linkage`, `translationUnit`,
`providerId`, `evidence=compiler`, `completeness=declarations`, `snapshotHash`,
`compilationContextHash`, `queryTotal` and `queryTruncated`. Lines remain
one-based on this legacy route. Typedefs/enumerators belong to ordinary space;
tags, members and labels remain separate. Header observations remain per TU.
Search limits are 1..200 (default 200), query length at most 512 characters.
Source/configuration changes and unavailable compiler input are errors rather
than successful empty searches. The separate C navigation routes below reuse
this acquisition. C routing through `intelligence.query` remains unavailable.

Authority and qualified boundaries: [ARC42](arc42/appendix-requirements.adoc#c04-compiler-search-main-qualification-2026-11-13).
This protocol section owns caller syntax; ARC42 owns integrated acceptance.


## C compiler definitions and references

After the C search above, pass one returned opaque `c-decl:<64 hex>` ID to
`symbol.definition` or `symbol.references`, with `languageId=c`, the same
`expectedSnapshotHash` and explicit `clang`, `clangd`, `clangFormat` paths.
Names and source positions are not substitutes for this ID. Reopen/rescan and
search again after project changes.

```json
{"jsonrpc":"2.0","id":32,"method":"symbol.definition","params":{"languageId":"c","symbol":"<c-decl ID from symbol.search>","expectedSnapshotHash":"<same project.open snapshotHash>","clang":"/qualified/usr/bin/clang-22","clangd":"/qualified/usr/bin/clangd","clangFormat":"/qualified/usr/bin/clang-format"}}
```

`symbol.definition` returns one object whose `id` identifies the actual target
declaration; `requestedSymbolId` retains the caller's ID. `symbol.references`
returns an array of spelled reference locations. It accepts `includeDeclaration`
(boolean, default false) and `limit` (integer 1..200, default 200). Each returned
reference has `queryTotal`/`queryTruncated`; a known unused binding can have no
references. Declaration sites and use sites remain distinct by default.

Locations use workspace-relative `file`, one-based `line`/`endLine` and
zero-based `character`/`endCharacter`, with an exclusive end. Results retain
`cKind`, `lookupSpace`, `linkage`, selected/target `translationUnit`, actual
observed `translationUnits`, snapshot/context hashes, `compilerVersion` and
`compilerSha256`. Provider is `clang.c-navigation.v1`, evidence is `compiler`
and completeness is `captured-family`; it does not imply all configurations.

An absent valid ID is `c.navigation.symbolNotFound` (`SYMBOL_NOT_FOUND`).
Stale expected snapshots, changed captured inputs and unsupported/ambiguous
families are errors (`c.navigation.snapshotStale`, `.snapshotChanged`,
`.familyUnavailable` or `.definitionAmbiguous`), never empty success. The
qualified Story covers a function, typedef, named struct field and source
parameter in captured standalone C11/C17 contexts, database drift and an unknown
ID. Other contexts/families require separate qualification.

MCP `symbol_definition` and `symbol_references` accept the same arguments after
`project_scan`/`symbol_search`; successful JSON is returned in their legacy text
content. Tool failures use the existing `isError` response. Qualification here
is in-process session dispatch, with framed stdio and packaged execution open.
Authority: [ARC42 checkpoint](arc42/appendix-requirements.adoc#c04-navigation-main-qualification-2026-11-13).
This section owns caller syntax; ARC42 owns integrated acceptance.


## Owned source capture during project startup

`project.open` validates ownership of the root and its ancestors before
inspecting the transaction journal, without reading source contents. Its
generic C/header/TypeScript/JavaScript inventory now uses the same core source
reader as the C structural scanner. The reader uses descriptor-relative,
NOFOLLOW reads and strict UTF-8. Its default caps are 25,000 entries, depth 64,
4,096 sources, 2 MiB/source and 64 MiB total source bytes; API startup uses those
defaults. A failed inventory returns no partial source snapshot.

An owned-source refusal returns PLAN_REFUSED, with
`data.refusalCode=workspace.sourceCapture.unavailable` and
`data.sourceCaptureFailure`, such as SYMBOLIC_LINK, INVALID_UTF8 or
FILE_BYTES_EXCEEDED. MCP `project_scan` returns the existing `isError=true`
envelope with `workspace.sourceCapture.unavailable: <cause>` in its text.
No compiler/SDK is required for these structural ownership checks. On a failed
fresh open, no project summary or transaction is created. A successful open may
retain normal index/session metadata.

Qualified examples include mixed C/header/TypeScript sources on both surfaces,
an external source link, a symbolic root, invalid UTF-8 and a source over the
default size limit. The profile requires SecureDirectoryStream and stable file
identities; other filesystem providers are unavailable rather than silently
falling back to path-following reads.

After journal inspection, daemon and MCP acquire the complete owned generic
inventory before invoking the authoritative Java scanner. Existing Java/Kotlin
source links therefore refuse before a path-based JVM read is attempted. The
old composer entry point keeps its original contract for other library callers.
Root paths are limited to 256 normalized absolute components, independently of
workspace-relative depth 64; overflow reports DEPTH_EXCEEDED. Native evidence
accepts exactly 256 and refuses 257. The Java base scanner now captures JVM
source text through the same owned reader, restricted to its modeled source
roots with shared limits. A file/directory changed to a link after the generic
inventory therefore still refuses. Generated roots selected by the model are
included even below generic ignored directories. Missing modeled directories
remain optional; roots outside the workspace report OWNERSHIP_UNAVAILABLE.
Model discovery and auxiliary metadata reads retain separate policies; broader
concurrent metadata and configuration/provider closure remain unqualified.
See [JVM source acquisition](arc42/appendix-requirements.adoc#c03-jvm-source-main-qualification-2026-11-13).
See [the later checkpoint](arc42/appendix-requirements.adoc#c03-inventory-order-main-qualification-2026-11-13).
Authority: [ARC42 checkpoint](arc42/appendix-requirements.adoc#c03-owned-generic-main-qualification-2026-11-13).
This section owns caller errors; ARC42 owns integrated qualification.

Compilation database provider/snapshot IO now also uses descriptor-relative,
strict UTF-8 acquisition with its original 8 MiB limit. Root CMake input retains
512 KiB and refuses ancestor links. Unavailable input cannot become new captured
build authority; this does not change the caller error contract above or qualify
all auxiliary IO. See [input acquisition evidence](arc42/appendix-requirements.adoc#c03-owned-aux-main-qualification-2026-11-13).


## Explicit C SDK inputs for managed previews

For the bounded SDK-type workspace-header field profile, daemon `c.preview`
accepts optional top-level `readOnlySdks`. Each object has exactly three string
fields: absolute normalized external `root`, caller-declared `provenance`, and
caller-declared `license`. The array has at most eight entries; omit it for
legacy empty SDK scope. Existing discovery policy validates root ownership,
metadata and the bounded closed header tree. SDKs remain readonly inputs.

```json
{"jsonrpc":"2.0","id":41,"method":"c.preview","params":{"operation":"renameSymbol","clang":"/qualified/usr/bin/clang-22","clangd":"/qualified/usr/bin/clangd","clangFormat":"/qualified/usr/bin/clang-format","readOnlySdks":[{"root":"/opt/example-sdk","provenance":"caller:example-sdk-build","license":"LicenseRef-ProjectSdk"}],"arguments":{"symbol":"raw_count","newName":"scaled_count","file":"include/api.h","line":2,"character":14}}}
```

MCP `preview_refactoring` accepts the same field alongside `languageId: "c"`,
tool paths, operation and operation-specific `arguments`. Its tools/list schema
advertises the bounded array and nested required strings. A malformed SDK value
is not discarded: daemon returns INVALID_PARAMS (-32602), with
`error.data.refusalCode = "c.sdkConfigurationInvalid"` and a `field` location;
MCP returns `isError: true` with compatible text and `structuredContent.error`
containing the typed code/message/data; [MCP caller contract](integration-contracts.md#mcp-typed-sdk-tool-errors).
Root/metadata/tree admission failures retain existing discovery refusals.
Provenance/license declarations do not independently verify licensing.

Apply uses the retained plan and SDK-bound diagnostics gate. An SDK change after
preview refuses without WAL even when the workspace snapshot is unchanged;
resending a new SDK declaration at Apply does not refresh the plan's authority.
Rollback uses the existing transaction ID. Qualified C11/C17 daemon/MCP cases
cover exact field/designator/member images and preserve unrelated SDK fields,
workspace fields, comments and strings. Six cases/24 steps, fresh C716, daemon64,
MCP32 and 19 prior native controls/76 steps pass.

This section owns bounded caller syntax;
[ARC42 owns integrated acceptance](arc42/appendix-requirements.adoc#c03-sdk-public-managed-2026-11-15).
Evidence: `.refactorkit/runs/c03-sdk-public-managed-r001/archive-audit.json`
and `public-sdk-matrix.json`. CLI SDK input now forwards the same field via
`--read-only-sdks '<json-array>'`; [CLI syntax and bounds](c-language.md#cli-sdk-json)
have separate native6/24 and19-control evidence. Managed LSP now accepts the same
SDK array in its preview command; [LSP caller syntax](integration-contracts.md#c-sdk-inputs-for-managed-lsp-commands)
has separate native6/24, LspSession23 and13-control evidence. Remaining malformed-JSON
boundaries, read/provider propagation, other managed SDK families and broader
platform SDK forms remain `actionable`; full original C02-C17/release stays open.
Private delivered runtimes retain older C code; no install/publication follows.


## C readonly SDK query locations

C `symbol.search`, `symbol.definition` and `symbol.references` accept optional
`readOnlySdks` using the existing [SDK array contract](#explicit-c-sdk-inputs-for-managed-previews).
Pass the same SDK declarations, tool paths and expected workspace snapshot to
search and navigation. MCP equivalents advertise this array in tools/list;
successful payloads remain JSON in the existing text content.

SDK contexts add `sdkInputsIdentity` to results and `uri`, `sourceOwnership`
(`WORKSPACE`/`SDK`) and `readOnly` to locations. Workspace `file` remains relative;
SDK `file` is its real absolute header path and `uri` is the real file URI. SDK
locations include `sdk` with `root`, `identity`, `provenance`, `license`; the last
two fields are caller declarations. SDK bytes are readonly and never patch
ownership. Legacy one-based lines/zero-based characters/exclusive ends remain.

SDK IDs bind captured SDK identity. After an SDK change, a prior SDK declaration
ID returns `c.navigation.symbolNotFound`; search again for current IDs. Missing
SDK input refuses rather than returning no references. A workspace snapshot hash
alone does not cover external SDK changes. Without SDK configuration the legacy
workspace-only JSON shape remains unchanged.

Six native daemon/MCP/CLI C11/C17 cases pass 24 steps: typedef/field locations,
SDK identity drift and missing inputs. Fresh C726/MCP32 and 19 old native cases
pass. [ARC42 owns bounded acceptance](arc42/appendix-requirements.adoc#c04-sdk-queries-2026-11-15).
Evidence: `.refactorkit/runs/c04-sdk-queries-r001/archive-audit.json` and matrix.
Broader SDK families/configurations, direct SDK document cursors and platform
SDK layouts remain `actionable`; full original C02-C17/release remain open.
[Standard LSP workspace-to-SDK query contract](integration-contracts.md#c-workspace-cursor-navigation-to-sdk-locations).


### C managed preview provider

A successful `c.preview` response identifies its language adapter with
`provider.name = "refactorkit-c"`. The `provider.version` is the RefactorKit
build version. The CLI projects the same preview response for `refactorkit c`
operations. The [CMake surface Story](../features/c-cmake-single-tu-managed-surface.feature)
covers the daemon method and the CLI.

The daemon lists `c.preview` in `server.capabilities` as experimental, with
`requiresProject: true` and `writesWorkspace: false`. Open a project before
requesting a preview. Applying a retained plan uses `refactor.apply`.

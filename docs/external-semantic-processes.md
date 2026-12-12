# External semantic process lifecycle

Status: P4 lifecycle, bounded LSP transport, source-overlay, and untrusted edit
normalization implemented; real parser bindings and integration-surface schemas
remain in progress.

`ExternalSemanticProcessManager` owns bounded local compiler/language-server
processes. It does not grant semantic mutation authority and is not an OS sandbox.

## Launch contract

`SemanticProcessSpec` requires:

- canonical unique process ID;
- absolute regular-file executable;
- existing working directory;
- at most 128 bounded arguments;
- an explicit environment of at most 32 entries;
- no NULs or secret-shaped environment keys (`TOKEN`, `SECRET`, `PASSWORD`,
  `CREDENTIAL`, `AUTH`, `PRIVATE_KEY`);
- bounded stdout, stderr, and graceful shutdown limits.

The host environment is cleared rather than inherited. Executable real path and
SHA-256, argument-vector SHA-256 (not raw arguments), canonical working directory,
PID, and start timestamp are recorded as `SemanticProcessProvenance`. The
executable is hashed before and after launch; drift terminates the process and
refuses provenance.

At launch the manager copies and revalidates the environment, then supplies that
same copy to the child. Changes to a caller-owned map after specification
construction are therefore checked again; changes after capture cannot change
the launched environment. Invalid input is refused before a child is started.
This does not promise an atomic view of a map being mutated while it is copied.
The manager likewise copies and revalidates the argument vector and computes
provenance from that same copy. Mutating a caller-owned list after capture
cannot change the launched vector or its digest; an invalid captured vector is
refused before launch. A list being modified during copying is not guaranteed
to yield an atomic view.

The manager defaults to eight concurrent processes and supports at most 64.
Duplicate IDs and capacity overflow fail before launch. Naturally exited
processes release their registry slot.

Manager closure is terminal: a launch admitted before `close()` is registered
before closure proceeds, and a launch after closure acquires the admission lock
is refused with `IllegalStateException`. Racing calls have no FIFO guarantee.
Closing the manager retires its registered processes;
callers that need to launch again must create a new manager. Previously a
closed manager could be reused; callers relying on that undocumented behavior
must migrate. This does not change daemon or LSP protocol contracts. See the
bounded lifecycle evidence in [ARC42](arc42/08-crosscutting-concepts.adoc).

## Runtime limits and cancellation

Stdout is exposed through a counting stream. Crossing the configured total byte
limit terminates the process tree and raises `SemanticProcessLimitException`.
Stderr is drained concurrently into a bounded buffer; overflow sets an explicit
truncation flag and terminates the tree. This prevents child stderr backpressure
from deadlocking the parent.

Cancellation and close are idempotent. Shutdown first requests normal process and
descendant termination, waits for the bounded grace period, then forcibly kills
remaining descendants and the root. Tests launch a JVM child process and prove
process-tree death across the native CI matrix. Termination remains subject to
OS behavior; this is not a hard end-to-end deadline or a guarantee for escaped
descendants or unkillable processes.

If admission fails after a process has been returned by the starter, the manager
attempts to terminate it and preserves the original failure. An exception that
escapes cleanup is attached as a suppressed exception; if process-handle access fails,
the fallback attempts to terminate the root directly. That fallback cannot
establish cleanup of descendants when their handles are unavailable.

## Security boundary

This lifecycle manager is not a filesystem, syscall, or network sandbox. A caller
must not treat it as permission to expose an untrusted workspace to arbitrary
code. Current stable adapters do not use external executable proposals for
managed mutation. `ExternalLspAdapter` now runs through this manager and provides byte-counted
`Content-Length` framing, 8 MiB frames/headers limits, bounded request deadlines,
initialization validation, server version and capability-hash provenance, and
fail-closed transport cancellation. Production callers can start it from a
`ProjectSnapshot`; RefactorKit materializes a bounded source-only temporary
workspace, remaps outbound/inbound URIs, detects server writes to materialized
sources, and deletes the overlay on every lifecycle exit. Direct-root start is
retained only as a prototype compatibility path.

Standard LSP `changes` and `documentChanges` are parsed strictly. Unknown schema,
non-file URIs, unsafe overwrite/ignore/recursive options, paths outside the
overlay/workspace, symlink traversal, generated roots, invalid ranges, overlap,
structural conflicts, and bounded-size violations are refused. Accepted output is
still only an unapproved `LANGUAGE_SERVER` proposal.

The experimental TypeScript adapter adds backend-specific full-document
synchronization, exact-version diagnostics, and explicit crash restart. Restart
is capped at three attempts per rolling 60 seconds and refuses changed server
version, capability hash, executable hash or argument hash. It is never implicit.

Future production language-server/compiler adapters still require:

- diagnostics/provenance schema exposure across CLI/daemon/LSP/MCP;
- hostile-workspace and packaged real-toolchain process-kill acceptance;
- operating-system memory isolation where stable support requires it.

No process output bypasses `PatchPlan`, evidence validation, diagnostics,
approval, `PatchEngine`, WAL, or rollback.

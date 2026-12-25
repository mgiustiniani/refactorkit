package org.refactorkit.core

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.stream.Collectors

enum class PatchFaultPoint {
    BEFORE_AUTHORITY_LEASE_VALIDATION,
    AFTER_STAGED_FILE_FORCE,
    AFTER_COMMITTED_IMAGE,
}

fun interface PatchFaultInjector {
    fun inject(point: PatchFaultPoint, path: Path, sequence: Int)

    companion object {
        val NONE = PatchFaultInjector { _, _, _ -> }
    }
}

sealed interface RollbackAuthorityResolution {
    data object NotRequired : RollbackAuthorityResolution
    data class Available(val snapshot: ProjectSnapshot, val diagnosticsGate: DiagnosticsGate) : RollbackAuthorityResolution
    data class Refused(val code: String, val message: String) : RollbackAuthorityResolution
}

class PatchEngine(
    private val workspaceRoot: Path,
    private val transactionLog: TransactionLog = TransactionLog(
        workspaceRoot.toAbsolutePath().normalize().resolve(".refactorkit/transactions"),
    ),
    private val faultInjector: PatchFaultInjector = PatchFaultInjector.NONE,
) {
    private val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
    private val stagingReservation = "filesystem, snapshot, edit, approval, precondition, and diagnostics validation passed; workspace-staging=transaction-path-v2"
    private val recoveryStates = setOf(
        JournalState.PREPARED,
        JournalState.APPLYING,
        JournalState.ROLLING_BACK,
        JournalState.RECOVERY_REQUIRED,
    )

    /**
     * Inspect recovery state without creating metadata, a lock file, or changing
     * journal/workspace bytes. Read-only project/session startup uses this gate.
     */
    fun inspectRecovery(): List<Diagnostic> = try {
        val records = transactionLog.listRecordsReadOnly()
        buildList {
            if (transactionLog.hasOrphanedTempsReadOnly()) add(Diagnostic(
                "Interrupted transaction temporary files require explicit recovery",
                Diagnostic.Severity.ERROR,
                code = "transaction.recoveryRequired",
            ))
            records.filter { it.state in recoveryStates }.forEach { record -> add(Diagnostic(
                "Transaction ${record.transaction.id.value} in ${record.state} state requires explicit recovery",
                Diagnostic.Severity.ERROR,
                code = "transaction.recoveryRequired",
            )) }
        }
    } catch (error: Exception) {
        listOf(Diagnostic(
            "Cannot inspect transaction journal without recovery: ${error.message}",
            Diagnostic.Severity.ERROR,
            code = "transaction.recoveryRequired",
        ))
    }

    /** Acquire the workspace lock and recover any interrupted managed lifecycle. */
    fun recover(): List<Diagnostic> {
        val result = withWorkspaceLock {
            ApplyResult.Applied(Transaction(
                planId = PlanId("startup-recovery"),
                snapshotHashBefore = "",
                rollbackEdit = WorkspaceEdit(),
            ))
        }
        return (result as? ApplyResult.Refused)?.diagnostics.orEmpty()
    }

    /** Probe the workspace-root filesystem used by managed staging and journals. */
    fun filesystemCapabilities(): WorkspaceFilesystemCapabilities {
        val metadataDir = normalizedRoot.resolve(".refactorkit")
        val source = metadataDir.resolve(".capability-${UUID.randomUUID()}.tmp")
        val target = metadataDir.resolve(".capability-${UUID.randomUUID()}.moved")
        var fileForce = false
        var atomicMove = false
        var directoryForce = false
        val failures = mutableListOf<String>()
        try {
            Files.createDirectories(metadataDir)
            FileChannel.open(source, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                channel.write(java.nio.ByteBuffer.wrap(byteArrayOf(0)))
                channel.force(true)
                fileForce = true
            }
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
                atomicMove = true
            } catch (error: AtomicMoveNotSupportedException) {
                failures += "atomicMove:${error.message}"
            }
            try {
                forceWorkspaceDirectory(metadataDir)
                directoryForce = true
            } catch (error: Exception) {
                failures += "directoryForce:${error.message}"
            }
        } catch (error: Exception) {
            failures += "probe:${error.message}"
        } finally {
            runCatching { Files.deleteIfExists(source) }
            runCatching { Files.deleteIfExists(target) }
        }
        val store = fileStoreAtOrAbove(normalizedRoot)
        val journalStore = fileStoreAtOrAbove(transactionLog.logDir)
        return WorkspaceFilesystemCapabilities(
            fileStoreName = store?.name() ?: "unknown",
            fileStoreType = store?.type() ?: "unknown",
            journalFileStoreName = journalStore?.name() ?: "unknown",
            journalFileStoreType = journalStore?.type() ?: "unknown",
            journalSharesWorkspaceFileStore = store != null && journalStore != null && store == journalStore,
            atomicMoveSupported = atomicMove,
            durableFileForceSupported = fileForce,
            durableDirectoryForceSupported = directoryForce,
            replacementStrategy = "same-directory-temp-file+atomic-move+directory-force",
            failures = failures,
        )
    }

    private fun fileStoreAtOrAbove(path: Path): java.nio.file.FileStore? {
        var current: Path? = path.toAbsolutePath().normalize()
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) current = current.parent
        return current?.let { runCatching { Files.getFileStore(it) }.getOrNull() }
    }

    /** Validate a preview plan against the current snapshot hash before applying. */
    fun validate(plan: PatchPlan, currentSnapshotHash: String): List<Diagnostic> = buildList {
        val normalizedEdit = WorkspaceEditSimulator.normalize(plan.workspaceEdit)
        if (plan.status != PatchStatus.PREVIEW) {
            add(Diagnostic("Only preview plans can be applied", Diagnostic.Severity.ERROR, code = "plan.notPreview"))
        }
        if (plan.snapshotHash != currentSnapshotHash) {
            add(Diagnostic("Project changed since preview; regenerate the plan", Diagnostic.Severity.ERROR, code = "snapshot.changed"))
        }
        validateImmutableManagedWriteEvidence(plan)?.let(::add)
        addAll(validateEdits(normalizedEdit))
        addAll(validateRuntimeState(normalizedEdit))
        if (none { it.severity == Diagnostic.Severity.ERROR }) {
            try {
                stageWorkspaceEdit(normalizedEdit)
            } catch (error: IllegalArgumentException) {
                val rangeFailure = error.message?.contains("outside line") == true ||
                    error.message?.startsWith("line ") == true
                add(Diagnostic(
                    "Cannot render workspace edit before mutation: ${error.message}",
                    Diagnostic.Severity.ERROR,
                    code = if (rangeFailure) "edit.rangeOutOfBounds" else "edit.renderFailed",
                ))
            } catch (error: Exception) {
                add(Diagnostic(
                    "Cannot render workspace edit before mutation: ${error.message}",
                    Diagnostic.Severity.ERROR,
                    code = "edit.renderFailed",
                ))
            }
        }
    }

    /**
     * Apply a preview while holding the workspace's one-writer lock. The supplied
     * scan is treated as the pre-lock expectation and every initially affected
     * file is revalidated after lock acquisition before the first mutation.
     */
    fun apply(
        plan: PatchPlan,
        currentSnapshot: ProjectSnapshot,
        authorization: ApplyAuthorization,
        diagnosticsGate: DiagnosticsGate,
    ): ApplyResult = validateImmutableManagedWriteEvidence(plan)
        ?.let { ApplyResult.Refused(listOf(it)) }
        ?: withWorkspaceLock {
        val normalizedEdit = WorkspaceEditSimulator.normalize(plan.workspaceEdit)
        val normalizedPlan = plan.copy(
            workspaceEdit = normalizedEdit,
            affectedFiles = normalizedEdit.affectedFiles(),
        )
        if (normalizedPlan.authorityLease != null) {
            faultInjector.inject(PatchFaultPoint.BEFORE_AUTHORITY_LEASE_VALIDATION, Path.of("."), 0)
        }
        val diagnostics = buildList {
            val capabilities = filesystemCapabilities()
            if (!capabilities.supportsDurableAtomicReplacement) {
                add(Diagnostic(
                    "Workspace filesystem does not satisfy durable atomic replacement: ${capabilities.failures.joinToString()}",
                    Diagnostic.Severity.ERROR,
                    code = "filesystem.capabilityUnsupported",
                ))
            }
            if (currentSnapshot.workspace.root.toAbsolutePath().normalize() != normalizedRoot) {
                add(Diagnostic(
                    "Snapshot workspace does not match PatchEngine workspace",
                    Diagnostic.Severity.ERROR,
                    code = "snapshot.workspaceMismatch",
                ))
            }
            addAll(validate(normalizedPlan, currentSnapshot.hash))
            if (normalizedPlan.requiresUserApproval && !authorization.approved) {
                add(Diagnostic(
                    "Explicit approval is required before applying this plan",
                    Diagnostic.Severity.ERROR,
                    code = "approval.required",
                ))
            }
            val snapshotObservation = validateEngineOwnedSnapshot(currentSnapshot)
            addAll(validateOperationAuthorityLease(
                normalizedPlan,
                currentSnapshot,
                snapshotObservation.observedSnapshotSha256,
                snapshotObservation.observedTrackedFileSha256ByPath,
            ))
            addAll(snapshotObservation.diagnostics)
            addAll(validateAffectedFilePreconditions(normalizedEdit, currentSnapshot))
        }
        if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
            ApplyResult.Refused(diagnostics)
        } else {
            val authoritativeProvider = diagnosticsGate.authoritativeProvider
            if (authoritativeProvider == null) {
                val gateValidation = validateDiagnosticsGate(
                    currentSnapshot,
                    normalizedEdit,
                    normalizedPlan.diagnosticsAfterPreview,
                    diagnosticsGate,
                )
                if (gateValidation.diagnostics.isNotEmpty()) {
                    return@withWorkspaceLock ApplyResult.Refused(gateValidation.diagnostics)
                }
                val approval = ApprovalRecord(
                    kind = if (normalizedPlan.requiresUserApproval) ApprovalKind.EXPLICIT_APPLY else ApprovalKind.NOT_REQUIRED,
                    surface = authorization.surface,
                    actor = authorization.actor,
                    recordedAt = java.time.Instant.now(),
                )
                val applied = applyPrepared(normalizedPlan, currentSnapshot, approval)
                if (applied is ApplyResult.Applied && gateValidation.provider != null) {
                    validatePostApplyDiagnostics(
                        currentSnapshot,
                        applied.transaction,
                        gateValidation,
                        diagnosticsGate.id,
                    )
                } else applied
            } else {
                val scope = try {
                    authoritativeProvider.openEvaluationScope()
                } catch (error: Exception) {
                    return@withWorkspaceLock ApplyResult.Refused(listOf(authoritativeUnavailable(diagnosticsGate.id, "setup", error)))
                }
                scope.use { evaluation ->
                    val gateValidation = validateAuthoritativeDiagnosticsGate(
                        currentSnapshot,
                        normalizedPlan,
                        diagnosticsGate.id,
                        evaluation.evaluator,
                    )
                    if (gateValidation.diagnostics.isNotEmpty()) {
                        return@use ApplyResult.Refused(gateValidation.diagnostics)
                    }
                    val approval = ApprovalRecord(
                        kind = if (normalizedPlan.requiresUserApproval) ApprovalKind.EXPLICIT_APPLY else ApprovalKind.NOT_REQUIRED,
                        surface = authorization.surface,
                        actor = authorization.actor,
                        recordedAt = java.time.Instant.now(),
                    )
                    val stagedEvaluation = requireNotNull(gateValidation.stagedEvaluation)
                    val applied = applyPrepared(
                        normalizedPlan,
                        currentSnapshot,
                        approval,
                        requireNotNull(gateValidation.stagedWorkspaceEdit),
                        stagedEvaluation.snapshot.hash,
                        stagedEvaluation.rollbackEmptyDirectories,
                        stagedEvaluation.sourceDirectoryToRetire,
                    )
                    if (applied is ApplyResult.Applied) {
                        validatePostApplyAuthoritativeDiagnostics(
                            currentSnapshot,
                            applied.transaction,
                            gateValidation,
                            diagnosticsGate.id,
                        )
                    } else applied
                }
            }
        }
    }

    private fun validateImmutableManagedWriteEvidence(plan: PatchPlan): Diagnostic? = when {
        !plan.managedWriteEligible || plan.referenceAnalysis?.let {
            !it.completeProject || it.completeness != PlanReferenceCompleteness.COMPLETE
        } == true -> Diagnostic(
            "Managed apply is refused because the plan's typed reference analysis is incomplete or unresolved",
            Diagnostic.Severity.ERROR,
            code = "referenceAnalysis.incomplete",
        )
        plan.evidence == RefactoringEvidence.LEXICAL_FALLBACK -> Diagnostic(
            "Lexical fallback previews are review-only and cannot be applied through the stable managed-write contract",
            Diagnostic.Severity.ERROR,
            code = "evidence.insufficient",
        )
        plan.authorityLease?.operation?.let { it != plan.operation } == true -> Diagnostic(
            "Operation-authority lease does not belong to ${plan.operation}",
            Diagnostic.Severity.ERROR,
            code = "authorityLease.operationMismatch",
        )
        plan.authorityLease?.snapshotHash?.let { it != plan.snapshotHash } == true -> Diagnostic(
            "Operation-authority lease does not belong to the preview snapshot",
            Diagnostic.Severity.ERROR,
            code = "authorityLease.snapshotMismatch",
        )
        else -> null
    }

    /** Revalidate language-planner lease inputs under the workspace lock and before WAL creation. */
    private fun validateOperationAuthorityLease(
        plan: PatchPlan,
        snapshot: ProjectSnapshot,
        observedSnapshotSha256: String?,
        observedTrackedFileSha256ByPath: Map<Path, String>?,
    ): List<Diagnostic> {
        val lease = plan.authorityLease ?: return emptyList()
        if (lease.snapshotHash != snapshot.hash) return listOf(Diagnostic(
            "Operation-authority lease changed since preview; regenerate the plan",
            Diagnostic.Severity.ERROR,
            code = "authorityLease.snapshotMismatch",
        ))
        if (lease.evidenceCompleteness != OperationAuthorityEvidenceCompleteness.COMPLETE ||
            lease.workspaceEditSha256 == null
        ) return listOf(Diagnostic(
            "Operation-authority lease evidence is incomplete and cannot authorize managed write",
            Diagnostic.Severity.ERROR,
            code = "authorityLease.evidenceIncomplete",
            details = DiagnosticDetails(mapOf(
                "authorityLayer" to "LEASE_COMPLETENESS",
                "expectedCompleteness" to OperationAuthorityEvidenceCompleteness.COMPLETE.name,
                "observedCompleteness" to lease.evidenceCompleteness.name,
                "workspaceEditIdentity" to if (lease.workspaceEditSha256 == null) "MISSING" else "PRESENT",
            )),
        ))
        val observedWorkspaceEditSha256 = WorkspaceEditIdentity.sha256(plan.workspaceEdit)
        if (lease.workspaceEditSha256 != observedWorkspaceEditSha256) return listOf(Diagnostic(
            "Operation-authority lease does not match the normalized workspace edit selected at preview",
            Diagnostic.Severity.ERROR,
            code = "authorityLease.workspaceEditMismatch",
            details = DiagnosticDetails(mapOf(
                "authorityLayer" to "EDIT_IDENTITY",
                "expectedWorkspaceEditSha256" to lease.workspaceEditSha256,
                "observedWorkspaceEditSha256" to observedWorkspaceEditSha256,
            )),
        ))
        if (lease.requiresEmptyBuildOutputDirectories) {
            validateEmptyBuildOutputDirectories(snapshot)?.let { return listOf(it) }
        }

        // Non-managed source evidence is the narrowest freshness boundary and must win
        // diagnostic precedence over the broader engine-owned snapshot drift check.
        val snapshotFiles = snapshot.trackedFiles.associateBy { it.path.normalize() }
        val missingFileEvidence = lease.requiredFileEvidence.filter { expected ->
            val source = snapshotFiles[expected.path]
            source == null || sha256(source.content.toByteArray(Charsets.UTF_8)) != expected.expectedContentSha256
        }
        if (missingFileEvidence.isNotEmpty()) return listOf(Diagnostic(
            "Operation-authority lease is missing ${missingFileEvidence.size} required file evidence record(s) " +
                "from its exact preview snapshot",
            Diagnostic.Severity.ERROR,
            code = "authorityLease.evidenceMissing",
        ))
        val observedFileIdentities = linkedMapOf<Path, String>()
        try {
            lease.requiredFileEvidence.forEach { expected ->
                observedFileIdentities[expected.path] = observedTrackedFileSha256ByPath
                    ?.get(expected.path)
                    ?: stableWorkspaceFileSha256(expected.path)
            }
        } catch (error: Exception) {
            return listOf(Diagnostic(
                "Operation-authority lease file evidence cannot be revalidated under lock: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "authorityLease.evidenceUnreadable",
            ))
        }
        val driftedFile = lease.requiredFileEvidence.firstOrNull { expected ->
            observedFileIdentities.getValue(expected.path) != expected.expectedContentSha256
        }
        if (driftedFile != null) {
            val observedContentSha256 = observedFileIdentities.getValue(driftedFile.path)
            val observedRequiredFileEvidenceSha256 = OperationAuthorityLease.fileEvidenceSha256(
                lease.requiredFileEvidence,
                observedFileIdentities,
            )
            val changedSourceManaged = driftedFile.path.normalize() in
                plan.workspaceEdit.affectedFiles().map(Path::normalize)
            val canonicalPath = ProtocolPath.serialize(driftedFile.path)
            val details = DiagnosticDetails(buildMap {
                put("authorityLayer", "EVIDENCE_FRESHNESS")
                put("evidenceKind", driftedFile.kind)
                put("path", canonicalPath)
                put("expectedContentSha256", driftedFile.expectedContentSha256)
                put("observedContentSha256", observedContentSha256)
                put("expectedRequiredFileEvidenceSha256", lease.requiredFileEvidenceSha256)
                put("observedRequiredFileEvidenceSha256", observedRequiredFileEvidenceSha256)
                put("previewSnapshotSha256", lease.snapshotHash)
                observedSnapshotSha256?.let { put("observedSnapshotSha256", it) }
                lease.attributes["candidateInventoryHash"]?.let {
                    put("expectedCandidateInventorySha256", it)
                }
                put("changedSourceManaged", changedSourceManaged.toString())
            })
            return listOf(Diagnostic(
                "Operation-authority lease evidence drift: kind=${driftedFile.kind} path=$canonicalPath " +
                    "expectedContentSha256=${driftedFile.expectedContentSha256} " +
                    "observedContentSha256=$observedContentSha256 " +
                    "expectedRequiredFileEvidenceSha256=${lease.requiredFileEvidenceSha256} " +
                    "observedRequiredFileEvidenceSha256=$observedRequiredFileEvidenceSha256",
                Diagnostic.Severity.ERROR,
                code = "authorityLease.evidenceDrift",
                details = details,
            ))
        }

        val available = snapshot.classpathEvidence.toSet()
        val missing = lease.requiredClasspathEvidence.filterNot(available::contains)
        if (missing.isNotEmpty()) return listOf(Diagnostic(
            "Operation-authority lease is missing ${missing.size} required classpath presence/absence evidence record(s)",
            Diagnostic.Severity.ERROR,
            code = "authorityLease.evidenceMissing",
        ))
        val drifted = try {
            lease.requiredClasspathEvidence.filter { expected ->
                ClasspathEvidence.capture(normalizedRoot, expected.path, expected.kind) != expected
            }
        } catch (error: Exception) {
            return listOf(Diagnostic(
                "Operation-authority lease evidence cannot be revalidated under lock: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "authorityLease.evidenceUnreadable",
            ))
        }
        if (drifted.isEmpty()) return emptyList()
        val identities = lease.attributes.filterKeys { it.endsWith(".coordinate") }.values.distinct().sorted()
        val identityDetail = identities.takeIf(List<String>::isNotEmpty)?.joinToString(", ") ?: lease.kind
        return listOf(Diagnostic(
            "Operation-authority lease evidence drift for $identityDetail at " +
                drifted.joinToString(", ") { "${it.path} (${it.kind})" },
            Diagnostic.Severity.ERROR,
            code = "authorityLease.evidenceDrift",
        ))
    }

    private fun stableWorkspaceFileSha256(relative: Path): String {
        val absolute = resolveInsideWorkspace(relative)
        require(absolute.startsWith(normalizedRoot)) { "Required evidence path escapes the workspace: $relative" }
        require(validateNoSymbolicLinkTraversal(relative) == null) {
            "Required evidence path traverses a symbolic link: $relative"
        }
        val before = Files.readAttributes(
            absolute,
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        require(before.isRegularFile && !Files.isSymbolicLink(absolute)) {
            "Required evidence path is not a regular file: $relative"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(absolute, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val after = Files.readAttributes(
            absolute,
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        require(after.isRegularFile && before.size() == after.size() &&
            before.lastModifiedTime() == after.lastModifiedTime() && before.fileKey() == after.fileKey()
        ) { "Required evidence changed during under-lock validation: $relative" }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    /**
     * Roll back an applied journaled transaction under the workspace lock.
     * Normal mode refuses any post-apply path divergence; force mode is an
     * explicit destructive override that restores journaled pre-images.
     */
    fun rollback(
        transaction: Transaction,
        mode: RollbackMode = RollbackMode.NORMAL,
        authorityProvider: ((TransactionJournalRecord) -> RollbackAuthorityResolution)? = null,
    ): ApplyResult = withWorkspaceLock {
        val record = transactionLog.loadRecord(transaction.id)
            ?: return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
                "Transaction journal record is missing: ${transaction.id.value}",
                Diagnostic.Severity.ERROR,
                code = "transaction.journalMissing",
            )))
        if (record.state != JournalState.APPLIED) {
            return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
                "Transaction is not in APPLIED state: ${record.state}",
                Diagnostic.Severity.ERROR,
                code = "transaction.notApplied",
            )))
        }
        val journalErrors = validateJournalImages(record)
        if (journalErrors.isNotEmpty()) return@withWorkspaceLock ApplyResult.Refused(journalErrors)
        if (record.preImages.isEmpty() || record.postImages.isEmpty()) {
            return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
                "Transaction lacks stable rollback pre/post images",
                Diagnostic.Severity.ERROR,
                code = "rollback.preconditionUnavailable",
            )))
        }
        val stagingConflicts = validateReservedStagingPathsAbsent(record)
        if (stagingConflicts.isNotEmpty()) return@withWorkspaceLock ApplyResult.Refused(stagingConflicts)
        try {
            RetiredSourceDirectories.requireReadyForRollback(normalizedRoot, record)
        } catch (error: Exception) {
            return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
                "Rollback source directory cannot be restored: ${error.message}",
                Diagnostic.Severity.ERROR, code = "rollback.conflict",
            )))
        }
        val cleanup = if (mode == RollbackMode.NORMAL) {
            try {
                RollbackEmptyDirectories.validateScope(record.rollbackEmptyDirectories, record.createdDirectories, record.postImages)
                RollbackEmptyDirectories.observe(normalizedRoot, record.rollbackEmptyDirectories)
            } catch (error: Exception) {
                return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
                    "Rollback output directories cannot be verified: ${error.message}",
                    Diagnostic.Severity.ERROR, code = "rollback.conflict",
                )))
            }
        } else emptyMap()
        if (mode == RollbackMode.NORMAL) {
            val conflicts = validateRollbackPostImages(record) +
                validateCreatedDirectoryState(record, cleanup.keys.mapTo(hashSetOf(), ::resolveInsideWorkspace))
            if (conflicts.isNotEmpty()) {
                transactionLog.update(record.copy(failure = conflicts.joinToString("; ") { it.message }))
                return@withWorkspaceLock ApplyResult.Refused(conflicts)
            }
        }

        val protected = "rollbackAuthorityProvider" in record.authorityAttributes
        if (protected && mode != RollbackMode.NORMAL) return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
            "Protected rollback does not admit forced source restoration", Diagnostic.Severity.ERROR,
            code = "rollback.forceAuthorityUnsupported")))
        if (protected) faultInjector.inject(PatchFaultPoint.BEFORE_AUTHORITY_LEASE_VALIDATION, Path.of("."), 0)
        val authority = try { authorityProvider?.invoke(record) ?: RollbackAuthorityResolution.NotRequired }
        catch (_: Exception) { RollbackAuthorityResolution.Refused("rollback.authorityUnavailable", "Rollback authority could not be evaluated") }
        if (authority is RollbackAuthorityResolution.Refused) return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
            authority.message, Diagnostic.Severity.ERROR, code = authority.code)))
        if (protected && authority !is RollbackAuthorityResolution.Available) return@withWorkspaceLock ApplyResult.Refused(listOf(Diagnostic(
            "Protected transaction requires its original rollback authority", Diagnostic.Severity.ERROR,
            code = "rollback.authorityRequired")))
        if (authority is RollbackAuthorityResolution.Available) return@withWorkspaceLock rollbackAuthoritatively(record, authority)

        val rollbackDiagnostics = rollbackAppliedRecord(
            record,
            if (mode == RollbackMode.FORCE) "Forced rollback explicitly requested" else null,
            cleanup,
        )
        if (rollbackDiagnostics.isEmpty()) ApplyResult.Applied(transaction)
        else ApplyResult.Refused(rollbackDiagnostics)
    }

    // ── private ──────────────────────────────────────────────────────────────

    private fun rollbackAuthoritatively(record: TransactionJournalRecord, authority: RollbackAuthorityResolution.Available): ApplyResult {
        val provider = authority.diagnosticsGate.authoritativeProvider ?: return ApplyResult.Refused(listOf(Diagnostic(
            "Protected rollback requires authoritative diagnostics", Diagnostic.Severity.ERROR, code = "rollback.authorityUnavailable")))
        if (authority.snapshot.hash != record.postSnapshotHash) return ApplyResult.Refused(listOf(Diagnostic(
            "Protected rollback snapshot differs from journal post-image", Diagnostic.Severity.ERROR, code = "rollback.snapshotStale")))
        val plan = PatchPlan(operation = "rollback", snapshotHash = authority.snapshot.hash, confidence = 1.0,
            summary = "Restore exact transaction pre-image", affectedFiles = record.transaction.rollbackEdit.affectedFiles(),
            workspaceEdit = record.transaction.rollbackEdit)
        val validation = validateAuthoritativeDiagnosticsGate(authority.snapshot, plan, authority.diagnosticsGate.id, provider,
            originalRestorationHash = record.preSnapshotHash)
        if (validation.diagnostics.isNotEmpty()) return ApplyResult.Refused(validation.diagnostics)
        val restored = requireNotNull(validation.stagedEvaluation)
        if (restored.snapshot.hash != record.preSnapshotHash) return ApplyResult.Refused(listOf(Diagnostic(
            "Protected rollback candidate differs from original snapshot", Diagnostic.Severity.ERROR, code = "rollback.preSnapshotMismatch")))
        val rollbackDiagnostics = rollbackAppliedRecord(record, "Authoritative rollback validated")
        if (rollbackDiagnostics.isNotEmpty()) return ApplyResult.Refused(rollbackDiagnostics)
        val failure = authoritativePostApplyFailure(restored, provider, authority.diagnosticsGate.id)
            ?: return ApplyResult.Applied(record.transaction)
        return try {
            val current = record.postImages.map { FileImage(it.path, readImage(it.path)) }
            transactionLog.update(record.copy(state = JournalState.ROLLING_BACK, failure = "Compensating failed authoritative rollback"))
            commitPostImages(record, current, record.postImages, record.postImages.associate { it.path to it.posixPermissions })
            transactionLog.update(record.copy(state = JournalState.APPLIED, failure = failure.message))
            val restoredFailure = authoritativeRestoredFailure(authority.snapshot, requireNotNull(validation.baselineEvaluation), provider, authority.diagnosticsGate.id)
            ApplyResult.Refused(listOfNotNull(failure, restoredFailure))
        } catch (_: Exception) {
            markRecoveryRequired(record, "Failed rollback compensation requires recovery")
            ApplyResult.Refused(listOf(failure, Diagnostic("Rollback compensation requires recovery", Diagnostic.Severity.ERROR, code = "transaction.recoveryRequired")))
        }
    }

    private fun rollbackAppliedRecord(
        record: TransactionJournalRecord,
        reason: String?,
        cleanup: Map<Path, String> = emptyMap(),
    ): List<Diagnostic> {
        val rolling = record.copy(
            state = JournalState.ROLLING_BACK, failure = reason, rollbackEmptyDirectoryIdentities = cleanup,
        )
        return try {
            val currentImages = record.preImages.map { image -> FileImage(image.path, readImage(image.path)) }
            val permissions = record.preImages.associate { it.path to it.posixPermissions }
            transactionLog.update(rolling)
            RetiredSourceDirectories.restore(normalizedRoot, rolling, ::forceWorkspaceDirectory)
            RollbackEmptyDirectories.remove(normalizedRoot, cleanup)
            commitPostImages(rolling, currentImages, record.preImages, permissions)
            removeCreatedDirectories(record.createdDirectories)
            transactionLog.update(rolling.copy(state = JournalState.ROLLED_BACK, rollbackEmptyDirectoryIdentities = emptyMap()))
            emptyList()
        } catch (error: Exception) {
            markRecoveryRequired(rolling, "Rollback failed: ${error.message}")
            listOf(Diagnostic(
                "Rollback failed; recovery is required: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "transaction.recoveryRequired",
            ))
        }
    }

    private fun withWorkspaceLock(action: () -> ApplyResult): ApplyResult {
        val metadataDir = normalizedRoot.resolve(".refactorkit")
        val lockPath = metadataDir.resolve("workspace.lock")
        validateLockPath(metadataDir, lockPath)?.let { return ApplyResult.Refused(listOf(it)) }
        var actionStarted = false
        return try {
            Files.createDirectories(metadataDir)
            validateLockPath(metadataDir, lockPath)?.let { return ApplyResult.Refused(listOf(it)) }
            FileChannel.open(
                lockPath,
                setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
            ).use { channel ->
                restrictLockPermissions(lockPath)
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock == null) {
                    ApplyResult.Refused(listOf(Diagnostic(
                        "Workspace is locked by another RefactorKit writer",
                        Diagnostic.Severity.ERROR,
                        code = "workspace.locked",
                    )))
                } else {
                    lock.use {
                        actionStarted = true
                        val recoveryErrors = recoverIncompleteTransactions()
                        if (recoveryErrors.isNotEmpty()) ApplyResult.Refused(recoveryErrors) else action()
                    }
                }
            }
        } catch (error: Exception) {
            if (actionStarted) throw error
            ApplyResult.Refused(listOf(Diagnostic(
                "Cannot acquire workspace lock: ${error.message ?: error::class.simpleName}",
                Diagnostic.Severity.ERROR,
                code = "workspace.lockFailed",
            )))
        }
    }

    private fun validateLockPath(metadataDir: Path, lockPath: Path): Diagnostic? {
        validateNoSymbolicLinkTraversal(normalizedRoot.relativize(metadataDir))?.let { return it.copy(
            message = "Workspace metadata path traverses a symbolic link: $metadataDir",
            code = "workspace.lockUnsafe",
        ) }
        if (Files.exists(metadataDir, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isDirectory(metadataDir, LinkOption.NOFOLLOW_LINKS)
        ) {
            return Diagnostic(
                "Workspace metadata path is not a directory: $metadataDir",
                Diagnostic.Severity.ERROR,
                code = "workspace.lockUnsafe",
            )
        }
        if (Files.isSymbolicLink(lockPath) ||
            (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS))
        ) {
            return Diagnostic(
                "Workspace lock path is not a safe regular file: $lockPath",
                Diagnostic.Severity.ERROR,
                code = "workspace.lockUnsafe",
            )
        }
        return null
    }

    private fun restrictLockPermissions(lockPath: Path) {
        if (Files.getFileAttributeView(lockPath, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) != null) {
            Files.setPosixFilePermissions(
                lockPath,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
    }

    private fun validateJournalImages(record: TransactionJournalRecord): List<Diagnostic> = buildList {
        val prePaths = record.preImages.map { it.path }.toSet()
        val postPaths = record.postImages.map { it.path }.toSet()
        if (prePaths != postPaths) {
            add(Diagnostic(
                "Transaction pre/post image path sets do not match",
                Diagnostic.Severity.ERROR,
                code = "transaction.corrupt",
            ))
        }
        (prePaths + postPaths).forEach { path ->
            validateInsideWorkspace(path)?.let(::add)
            validateNoSymbolicLinkTraversal(path)?.let(::add)
        }
    }

    private fun validateCreatedDirectoryState(
        record: TransactionJournalRecord,
        allowedAdditionalPaths: Set<Path> = emptySet(),
    ): List<Diagnostic> {
        if (record.createdDirectories.isEmpty()) return emptyList()
        val allowed = (record.createdDirectories + record.postImages.filter { it.content != null }.map { it.path })
            .map { resolveInsideWorkspace(it) }
            .toSet() + allowedAdditionalPaths
        return record.createdDirectories.flatMap { relative ->
            val directory = resolveInsideWorkspace(relative)
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) emptyList() else {
                val unexpected = Files.walk(directory).use { stream ->
                    stream.filter { it != directory && it !in allowed }.collect(Collectors.toList())
                }
                if (unexpected.isEmpty()) emptyList() else listOf(Diagnostic(
                    "Rollback conflict: created directory $relative contains external paths: " +
                        unexpected.map { normalizedRoot.relativize(it) },
                    Diagnostic.Severity.ERROR,
                    code = "rollback.conflict",
                ))
            }
        }
    }

    private fun validateRollbackPostImages(record: TransactionJournalRecord): List<Diagnostic> = buildList {
        record.postImages.forEach { expected ->
            val actual = try {
                readImage(expected.path)
            } catch (error: Exception) {
                add(Diagnostic(
                    "Cannot verify rollback state for ${expected.path}: ${error.message}",
                    Diagnostic.Severity.ERROR,
                    code = "rollback.conflict",
                ))
                return@forEach
            }
            if (actual != expected.content) {
                add(Diagnostic(
                    "Rollback conflict: ${expected.path} changed after apply",
                    Diagnostic.Severity.ERROR,
                    code = "rollback.conflict",
                ))
            }
        }
    }

    private fun validateEngineOwnedSnapshot(snapshot: ProjectSnapshot): EngineOwnedSnapshotObservation {
        val diagnostics = mutableListOf<Diagnostic>()
        if (snapshot.sourceExtensions.isEmpty()) {
            return EngineOwnedSnapshotObservation(listOf(Diagnostic(
                "Snapshot source scope must declare at least one file extension",
                Diagnostic.Severity.ERROR,
                code = "snapshot.scopeInvalid",
            )))
        }
        diagnostics += validateClasspathEvidence(snapshot)
        val scopeDiagnosticStart = diagnostics.size

        val declaredRoots = snapshot.modules.flatMap { it.sourceRoots }
            .map(::resolveInsideWorkspace)
        val roots = (declaredRoots.ifEmpty { listOf(normalizedRoot) })
            .map { it.toAbsolutePath().normalize() }
            .distinct()
            .sortedBy { it.nameCount }
            .fold(mutableListOf<Path>()) { selected, candidate ->
                if (selected.none { candidate.startsWith(it) }) selected.add(candidate)
                selected
            }

        roots.forEach { root ->
            if (!root.startsWith(normalizedRoot)) {
                diagnostics += Diagnostic(
                    "Snapshot source root is outside workspace: $root",
                    Diagnostic.Severity.ERROR,
                    code = "snapshot.scopeInvalid",
                )
            } else {
                validateNoSymbolicLinkTraversal(normalizedRoot.relativize(root))?.let(diagnostics::add)
            }
        }
        if (diagnostics.size > scopeDiagnosticStart) return EngineOwnedSnapshotObservation(diagnostics)

        val languageByExtension = snapshot.files.mapNotNull { file ->
            val extension = extensionOf(file.path) ?: return@mapNotNull null
            extension to file.languageId
        }.toMap()
        val actualByPath = linkedMapOf<Path, SourceFile>()
        val actualAuxiliaryFiles = mutableListOf<SourceFile>()
        try {
            roots.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.forEach { sourceRoot ->
                Files.walk(sourceRoot).use { stream ->
                    stream
                        .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                        .filter { absolute ->
                            declaredRoots.isNotEmpty() || sourceRoot.relativize(absolute)
                                .none { component -> component.toString() in snapshot.ignoredDirectories }
                        }
                        .filter { extensionOf(it) in snapshot.sourceExtensions }
                        .map { absolute ->
                            val relative = normalizedRoot.relativize(absolute)
                            val extension = requireNotNull(extensionOf(relative))
                            SourceFile(relative, Files.readString(absolute), languageByExtension[extension] ?: extension)
                        }
                        .collect(Collectors.toList())
                        .forEach { actualByPath[it.path] = it }
                }
            }
            snapshot.auxiliaryFiles.forEach { file ->
                val absolute = resolveInsideWorkspace(file.path)
                require(Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
                    "Auxiliary workspace file is unavailable: ${file.path}"
                }
                actualAuxiliaryFiles += file.copy(content = Files.readString(absolute))
            }
        } catch (error: Exception) {
            return EngineOwnedSnapshotObservation(listOf(Diagnostic(
                "Cannot rescan snapshot scope under workspace lock: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "snapshot.scopeUnreadable",
            )))
        }

        val actualFiles = actualByPath.values.toList()
        val actualHash = ProjectSnapshot.hashSnapshot(
            snapshot.modules,
            actualFiles,
            snapshot.sourceExtensions,
            snapshot.ignoredDirectories,
            snapshot.classpathEvidence,
            snapshot.buildModels,
            actualAuxiliaryFiles,
        )
        if (actualHash != snapshot.hash) {
            val expectedByPath = snapshot.files.associateBy { it.path }
            val added = actualByPath.keys - expectedByPath.keys
            val missing = expectedByPath.keys - actualByPath.keys
            val changed = (actualByPath.keys intersect expectedByPath.keys).filter { path ->
                val actual = actualByPath.getValue(path)
                val expected = expectedByPath.getValue(path)
                actual.content != expected.content || actual.languageId != expected.languageId
            }
            val detail = buildList {
                if (added.isNotEmpty()) add("added=${added.sortedBy(Path::toString)}")
                if (missing.isNotEmpty()) add("missing=${missing.sortedBy(Path::toString)}")
                if (changed.isNotEmpty()) add("changed=${changed.sortedBy(Path::toString)}")
                if (isEmpty()) add("scope metadata changed")
            }.joinToString(", ")
            diagnostics += Diagnostic(
                "Workspace source scope changed since the supplied snapshot ($detail); rescan and regenerate the plan",
                Diagnostic.Severity.ERROR,
                code = "snapshot.scopeChanged",
            )
        }
        val observedTrackedFileSha256ByPath = (actualFiles + actualAuxiliaryFiles).associate { file ->
            file.path.normalize() to sha256(file.content.toByteArray(Charsets.UTF_8))
        }
        return EngineOwnedSnapshotObservation(
            diagnostics = diagnostics,
            observedSnapshotSha256 = actualHash,
            observedTrackedFileSha256ByPath = observedTrackedFileSha256ByPath,
        )
    }

    private data class EngineOwnedSnapshotObservation(
        val diagnostics: List<Diagnostic>,
        val observedSnapshotSha256: String? = null,
        val observedTrackedFileSha256ByPath: Map<Path, String>? = null,
    ) {
        init {
            require((observedSnapshotSha256 == null) == (observedTrackedFileSha256ByPath == null)) {
                "Observed snapshot identity and tracked-file identities must be available together"
            }
        }
    }

    private data class DiagnosticsGateValidation(
        val diagnostics: List<Diagnostic>,
        val baseline: List<Diagnostic> = emptyList(),
        val staged: List<Diagnostic> = emptyList(),
        val stagedSnapshot: ProjectSnapshot? = null,
        val provider: ((ProjectSnapshot) -> List<Diagnostic>)? = null,
    )

    private data class AuthoritativeDiagnosticsGateValidation(
        val diagnostics: List<Diagnostic>,
        val baselineEvaluation: AuthoritativeDiagnosticsEvaluation? = null,
        val stagedCandidate: ProjectSnapshot? = null,
        val stagedEvaluation: AuthoritativeDiagnosticsEvaluation? = null,
        val stagedWorkspaceEdit: StagedWorkspaceEdit? = null,
        val provider: AuthoritativeDiagnosticsProvider,
    )

    private fun validateAuthoritativeDiagnosticsGate(
        snapshot: ProjectSnapshot,
        plan: PatchPlan,
        gateId: String,
        provider: AuthoritativeDiagnosticsProvider,
        originalRestorationHash: String? = null,
    ): AuthoritativeDiagnosticsGateValidation {
        val baselineEvaluation = try {
            provider.evaluate(snapshot)
        } catch (error: Exception) {
            return AuthoritativeDiagnosticsGateValidation(
                diagnostics = listOf(authoritativeUnavailable(gateId, "baseline", error)),
                provider = provider,
            )
        }
        val baselineBoundaryDiagnostics = validateAuthoritativeSnapshotBoundary(snapshot, baselineEvaluation.snapshot)
        if (baselineBoundaryDiagnostics.isNotEmpty()) {
            return AuthoritativeDiagnosticsGateValidation(baselineBoundaryDiagnostics, provider = provider)
        }
        if (baselineEvaluation.snapshot != snapshot || baselineEvaluation.snapshot.hash != snapshot.hash) {
            return AuthoritativeDiagnosticsGateValidation(
                diagnostics = listOf(Diagnostic(
                    "Authoritative diagnostics gate '$gateId' baseline result did not preserve exact S0 hash",
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.baselineSnapshotMismatch",
                    details = DiagnosticDetails(mapOf(
                        "expectedSnapshotHash" to snapshot.hash,
                        "observedSnapshotHash" to baselineEvaluation.snapshot.hash,
                    )),
                )),
                provider = provider,
            )
        }

        val stagedCandidate = try {
            WorkspaceEditSimulator.apply(snapshot, plan.workspaceEdit)
        } catch (error: Exception) {
            return AuthoritativeDiagnosticsGateValidation(
                diagnostics = listOf(Diagnostic(
                    "Authoritative diagnostics gate '$gateId' cannot simulate exact staged candidate C1: ${error.message}",
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.candidateSimulationFailed",
                )),
                provider = provider,
            )
        }
        val stagedEvaluation = try {
            provider.evaluate(stagedCandidate)
        } catch (error: Exception) {
            return AuthoritativeDiagnosticsGateValidation(
                diagnostics = listOf(authoritativeUnavailable(gateId, "staged", error)),
                provider = provider,
            )
        }
        val stagedBoundaryDiagnostics = validateAuthoritativeSnapshotBoundary(
            stagedCandidate,
            stagedEvaluation.snapshot,
        )
        if (stagedBoundaryDiagnostics.isNotEmpty()) {
            return AuthoritativeDiagnosticsGateValidation(stagedBoundaryDiagnostics, provider = provider)
        }

        // A protected inverse restores journal S0, including errors that forward apply
        // moved or removed. Its exact original bytes, SDK and classpath define that
        // baseline; S1 is still evaluated for compensation and post-restore currency.
        // Forward apply retains its ordinary diagnostic regression policy.
        if (originalRestorationHash != null && stagedEvaluation.snapshot.hash != originalRestorationHash) {
            return AuthoritativeDiagnosticsGateValidation(listOf(Diagnostic(
                "Protected rollback candidate differs from original snapshot", Diagnostic.Severity.ERROR,
                code = "rollback.preSnapshotMismatch")), provider = provider)
        }
        val baselineDiagnostics = if (originalRestorationHash == null) baselineEvaluation.diagnostics
            else stagedEvaluation.diagnostics
        val regressions = diagnosticsRegression(baselineDiagnostics, stagedEvaluation.diagnostics)
        val unapprovedRegressions = diagnosticsRegression(plan.diagnosticsAfterPreview, regressions)
        if (unapprovedRegressions.isNotEmpty()) {
            return AuthoritativeDiagnosticsGateValidation(
                diagnostics = listOf(Diagnostic(
                    "Diagnostics gate '$gateId' found ${unapprovedRegressions.size} unapproved new error(s): " +
                        unapprovedRegressions.joinToString("; ") { it.message },
                    Diagnostic.Severity.ERROR,
                    code = "diagnostics.regression",
                )),
                provider = provider,
            )
        }

        val observation = validateEngineOwnedSnapshot(snapshot)
        val postProviderDiagnostics = buildList {
            addAll(validateOperationAuthorityLease(
                plan,
                snapshot,
                observation.observedSnapshotSha256,
                observation.observedTrackedFileSha256ByPath,
            ))
            addAll(observation.diagnostics)
            addAll(validateAffectedFilePreconditions(plan.workspaceEdit, snapshot))
        }.map { diagnostic ->
            diagnostic.copy(
                message = "Authoritative diagnostics post-provider live S0 revalidation failed: ${diagnostic.message}",
            )
        }
        if (postProviderDiagnostics.isNotEmpty()) {
            return AuthoritativeDiagnosticsGateValidation(postProviderDiagnostics, provider = provider)
        }

        val stagedWorkspaceEdit = try {
            stageWorkspaceEdit(plan.workspaceEdit)
        } catch (error: Exception) {
            return AuthoritativeDiagnosticsGateValidation(
                diagnostics = listOf(Diagnostic(
                    "Authoritative diagnostics gate '$gateId' cannot render transaction images: ${error.message}",
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.stagedImageUnavailable",
                )),
                provider = provider,
            )
        }
        val imageDiagnostics = validateAuthoritativeStagedImages(
            snapshot,
            stagedCandidate,
            stagedEvaluation.snapshot,
            stagedWorkspaceEdit,
        )
        if (imageDiagnostics.isNotEmpty()) {
            return AuthoritativeDiagnosticsGateValidation(imageDiagnostics, provider = provider)
        }
        return AuthoritativeDiagnosticsGateValidation(
            diagnostics = emptyList(),
            baselineEvaluation = baselineEvaluation,
            stagedCandidate = stagedCandidate,
            stagedEvaluation = stagedEvaluation,
            stagedWorkspaceEdit = stagedWorkspaceEdit,
            provider = provider,
        )
    }

    private fun authoritativeUnavailable(gateId: String, phase: String, error: Exception): Diagnostic = Diagnostic(
        "Authoritative diagnostics gate '$gateId' failed during $phase evaluation: ${error.message}",
        Diagnostic.Severity.ERROR,
        code = "diagnostics.unavailable",
        details = DiagnosticDetails(mapOf("phase" to phase)),
    )

    private fun validateAuthoritativeSnapshotBoundary(
        candidate: ProjectSnapshot,
        authoritative: ProjectSnapshot,
    ): List<Diagnostic> = buildList {
        fun violation(boundary: String, code: String) = Diagnostic(
            "Authoritative diagnostics provider violated $boundary",
            Diagnostic.Severity.ERROR,
            code = code,
            details = DiagnosticDetails(mapOf("violatedBoundary" to boundary)),
        )
        if (candidate.workspace.root.toAbsolutePath().normalize() !=
            authoritative.workspace.root.toAbsolutePath().normalize()
        ) {
            add(violation("normalized workspace root", "authoritative.workspaceRootMismatch"))
        }

        fun normalized(files: List<SourceFile>): List<SourceFile> = files
            .map { it.copy(path = it.path.normalize()) }
            .sortedWith(compareBy<SourceFile> { it.path.toString() }
                .thenBy(SourceFile::languageId)
                .thenBy(SourceFile::content))
        fun normalizedPaths(files: List<SourceFile>): List<Path> =
            files.map { it.path.normalize() }.sortedBy(Path::toString)

        val candidateTracked = normalized(candidate.trackedFiles)
        val authoritativeTracked = normalized(authoritative.trackedFiles)
        if (candidateTracked.map(SourceFile::path) != authoritativeTracked.map(SourceFile::path)) {
            add(violation("tracked path inventory", "authoritative.trackedPathMismatch"))
        } else {
            val sourcePartitionChanged = normalizedPaths(candidate.files) != normalizedPaths(authoritative.files)
            val auxiliaryPartitionChanged = normalizedPaths(candidate.auxiliaryFiles) !=
                normalizedPaths(authoritative.auxiliaryFiles)
            if (sourcePartitionChanged || auxiliaryPartitionChanged) {
                add(violation(
                    "source and auxiliary partition",
                    "authoritative.sourceAuxiliaryPartitionMismatch",
                ))
            }
            if (candidateTracked.map { it.path to it.languageId } !=
                authoritativeTracked.map { it.path to it.languageId }
            ) {
                add(violation("tracked language identity", "authoritative.languageIdMismatch"))
            } else if (candidateTracked != authoritativeTracked) {
                add(violation("tracked content", "authoritative.trackedContentMismatch"))
            }
        }
        if (candidate.sourceExtensions != authoritative.sourceExtensions) {
            add(violation("source extension scope", "authoritative.sourceExtensionsMismatch"))
        }
        if (candidate.ignoredDirectories != authoritative.ignoredDirectories) {
            add(violation("ignored-directory policy", "authoritative.ignoredDirectoriesMismatch"))
        }

        val candidateWorkspace = candidate.workspace.root.toAbsolutePath().normalize()
        fun resolvesInsideCandidateWorkspace(path: Path): Boolean = try {
            val resolved = if (path.isAbsolute) {
                path.toAbsolutePath().normalize()
            } else {
                candidateWorkspace.resolve(path).normalize()
            }
            resolved.startsWith(candidateWorkspace)
        } catch (_: Exception) {
            false
        }
        fun requireContained(boundary: String, code: String, paths: Iterable<Path>) {
            if (paths.any { !resolvesInsideCandidateWorkspace(it) }) {
                add(violation(boundary, code))
            }
        }

        requireContained(
            "normalized workspace containment of Module.root",
            "authoritative.moduleRootOutsideWorkspace",
            authoritative.modules.map(Module::root),
        )
        requireContained(
            "normalized workspace containment of Module.sourceRoots",
            "authoritative.moduleSourceRootsOutsideWorkspace",
            authoritative.modules.flatMap(Module::sourceRoots),
        )
        requireContained(
            "normalized workspace containment of Module.mainSourceRoots",
            "authoritative.moduleMainSourceRootsOutsideWorkspace",
            authoritative.modules.flatMap(Module::mainSourceRoots),
        )
        requireContained(
            "normalized workspace containment of Module.testSourceRoots",
            "authoritative.moduleTestSourceRootsOutsideWorkspace",
            authoritative.modules.flatMap(Module::testSourceRoots),
        )
        requireContained(
            "normalized workspace containment of Module.generatedSourceRoots",
            "authoritative.moduleGeneratedSourceRootsOutsideWorkspace",
            authoritative.modules.flatMap(Module::generatedSourceRoots),
        )
        requireContained(
            "normalized workspace containment of Module.generatedTestSourceRoots",
            "authoritative.moduleGeneratedTestSourceRootsOutsideWorkspace",
            authoritative.modules.flatMap(Module::generatedTestSourceRoots),
        )
        requireContained(
            "normalized workspace containment of Module.mainOutputDirectories",
            "authoritative.moduleMainOutputDirectoriesOutsideWorkspace",
            authoritative.modules.flatMap(Module::mainOutputDirectories),
        )
        requireContained(
            "normalized workspace containment of Module.testOutputDirectories",
            "authoritative.moduleTestOutputDirectoriesOutsideWorkspace",
            authoritative.modules.flatMap(Module::testOutputDirectories),
        )
        requireContained(
            "normalized workspace containment of BuildModule.root",
            "authoritative.buildModuleRootOutsideWorkspace",
            authoritative.buildModels.flatMap(BuildModel::modules).map(BuildModule::root),
        )
        requireContained(
            "normalized workspace containment of BuildSourceSet.sourceRoots",
            "authoritative.buildSourceSetSourceRootsOutsideWorkspace",
            authoritative.buildModels.flatMap(BuildModel::modules)
                .flatMap(BuildModule::sourceSets)
                .flatMap(BuildSourceSet::sourceRoots),
        )
        requireContained(
            "normalized workspace containment of BuildSourceSet.generatedSourceRoots",
            "authoritative.buildSourceSetGeneratedSourceRootsOutsideWorkspace",
            authoritative.buildModels.flatMap(BuildModel::modules)
                .flatMap(BuildModule::sourceSets)
                .flatMap(BuildSourceSet::generatedSourceRoots),
        )
        requireContained(
            "normalized workspace containment of BuildSourceSet.outputDirectories",
            "authoritative.buildSourceSetOutputDirectoriesOutsideWorkspace",
            authoritative.buildModels.flatMap(BuildModel::modules)
                .flatMap(BuildModule::sourceSets)
                .flatMap(BuildSourceSet::outputDirectories),
        )

        val inauthenticExternalEvidence = authoritative.classpathEvidence.any { evidence ->
            if (!evidence.path.isAbsolute) {
                false
            } else {
                runCatching {
                    val absolute = evidence.path.toAbsolutePath().normalize()
                    !absolute.startsWith(candidateWorkspace) &&
                        ClasspathEvidence.fingerprint(absolute, evidence.kind) != evidence.fingerprint
                }.getOrElse { true }
            }
        }
        if (inauthenticExternalEvidence) {
            add(violation(
                "no-follow fingerprint authenticity of classpathEvidence",
                "authoritative.classpathEvidenceAuthenticityMismatch",
            ))
        }
    }

    private fun validateAuthoritativeStagedImages(
        baseline: ProjectSnapshot,
        stagedCandidate: ProjectSnapshot,
        authoritative: ProjectSnapshot,
        staged: StagedWorkspaceEdit,
    ): List<Diagnostic> {
        val paths = staged.preImages.map { it.path.normalize() }
        val postPaths = staged.postImages.map { it.path.normalize() }
        val uniquePaths = paths.distinct()
        val baselineTracked = baseline.trackedFiles.associateBy { it.path.normalize() }
        val candidateTracked = stagedCandidate.trackedFiles.associateBy { it.path.normalize() }
        val authoritativeTracked = authoritative.trackedFiles.associateBy { it.path.normalize() }
        val expectedPre = uniquePaths.associateWith { baselineTracked[it]?.content }
        val expectedCandidatePost = uniquePaths.associateWith { candidateTracked[it]?.content }
        val expectedAuthoritativePost = uniquePaths.associateWith { authoritativeTracked[it]?.content }
        val observedPre = staged.preImages.associate { it.path.normalize() to it.content }
        val observedPost = staged.postImages.associate { it.path.normalize() to it.content }
        val exact = paths.size == uniquePaths.size &&
            postPaths == paths &&
            observedPre == expectedPre &&
            observedPost == expectedCandidatePost &&
            observedPost == expectedAuthoritativePost
        return if (exact) emptyList() else listOf(Diagnostic(
            "Rendered transaction images do not equal the exact tracked C1/S1 image",
            Diagnostic.Severity.ERROR,
            code = "authoritative.stagedImageMismatch",
        ))
    }

    private fun validateDiagnosticsGate(
        snapshot: ProjectSnapshot,
        edit: WorkspaceEdit,
        approvedAfterDiagnostics: List<Diagnostic>,
        gate: DiagnosticsGate,
    ): DiagnosticsGateValidation {
        val provider = gate.provider ?: return DiagnosticsGateValidation(emptyList())
        return try {
            val before = provider(snapshot)
            val stagedSnapshot = WorkspaceEditSimulator.apply(snapshot, edit)
            val after = provider(stagedSnapshot)
            val regressions = diagnosticsRegression(before, after)
            val unapprovedRegressions = diagnosticsRegression(approvedAfterDiagnostics, regressions)
            val diagnostics = if (unapprovedRegressions.isEmpty()) emptyList() else listOf(Diagnostic(
                "Diagnostics gate '${gate.id}' found ${unapprovedRegressions.size} unapproved new error(s): " +
                    unapprovedRegressions.joinToString("; ") { it.message },
                Diagnostic.Severity.ERROR,
                code = "diagnostics.regression",
            ))
            DiagnosticsGateValidation(diagnostics, before, after, stagedSnapshot, provider)
        } catch (error: Exception) {
            DiagnosticsGateValidation(listOf(Diagnostic(
                "Diagnostics gate '${gate.id}' failed: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "diagnostics.unavailable",
            )))
        }
    }

    private fun validatePostApplyDiagnostics(
        baselineSnapshot: ProjectSnapshot,
        transaction: Transaction,
        validation: DiagnosticsGateValidation,
        gateId: String,
    ): ApplyResult {
        val provider = requireNotNull(validation.provider)
        val record = transactionLog.loadRecord(transaction.id)
            ?: return ApplyResult.Refused(listOf(Diagnostic(
                "Post-apply diagnostics cannot load transaction ${transaction.id.value}",
                Diagnostic.Severity.ERROR,
                code = "transaction.journalMissing",
            )))
        val failure = try {
            val expected = requireNotNull(validation.stagedSnapshot)
            val actual = rehydrateSnapshot(expected)
            val postApply = provider(actual)
            val differences = diagnosticsRegression(validation.staged, postApply) +
                diagnosticsRegression(postApply, validation.staged)
            if (differences.isEmpty()) null else Diagnostic(
                "Diagnostics gate '$gateId' observed ${differences.size} post-apply identity mismatch(es)",
                Diagnostic.Severity.ERROR,
                code = "diagnostics.postApplyMismatch",
            )
        } catch (error: Exception) {
            Diagnostic(
                "Diagnostics gate '$gateId' failed after apply: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "diagnostics.postApplyUnavailable",
            )
        }
        if (failure == null) return ApplyResult.Applied(transaction)

        val rollbackDiagnostics = rollbackAppliedRecord(record, "Automatic rollback after post-apply diagnostics failure")
        if (rollbackDiagnostics.isNotEmpty()) return ApplyResult.Refused(listOf(failure) + rollbackDiagnostics)
        val restoredFailure = try {
            val restored = rehydrateSnapshot(baselineSnapshot)
            val rollbackResult = provider(restored)
            val differences = diagnosticsRegression(validation.baseline, rollbackResult) +
                diagnosticsRegression(rollbackResult, validation.baseline)
            if (differences.isEmpty()) null else Diagnostic(
                "Diagnostics gate '$gateId' observed ${differences.size} rollback identity mismatch(es)",
                Diagnostic.Severity.ERROR,
                code = "diagnostics.rollbackMismatch",
            )
        } catch (error: Exception) {
            Diagnostic(
                "Diagnostics gate '$gateId' failed after automatic rollback: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "diagnostics.rollbackUnavailable",
            )
        }
        return ApplyResult.Refused(listOfNotNull(failure, restoredFailure))
    }

    private fun validatePostApplyAuthoritativeDiagnostics(
        baselineSnapshot: ProjectSnapshot,
        transaction: Transaction,
        validation: AuthoritativeDiagnosticsGateValidation,
        gateId: String,
    ): ApplyResult {
        val baselineEvaluation = requireNotNull(validation.baselineEvaluation)
        val stagedEvaluation = requireNotNull(validation.stagedEvaluation)
        val record = transactionLog.loadRecord(transaction.id)
            ?: return ApplyResult.Refused(listOf(Diagnostic(
                "Post-apply authoritative diagnostics cannot load transaction ${transaction.id.value}",
                Diagnostic.Severity.ERROR,
                code = "transaction.journalMissing",
            )))
        val failure = authoritativePostApplyFailure(stagedEvaluation, validation.provider, gateId)
        if (failure == null) return ApplyResult.Applied(transaction, stagedEvaluation.diagnostics)

        val rollbackDiagnostics = rollbackAppliedRecord(
            record,
            "Automatic rollback after post-apply authoritative diagnostics failure",
        )
        if (rollbackDiagnostics.isNotEmpty()) return ApplyResult.Refused(listOf(failure) + rollbackDiagnostics)
        val restoredFailure = authoritativeRestoredFailure(
            baselineSnapshot,
            baselineEvaluation,
            validation.provider,
            gateId,
        )
        return ApplyResult.Refused(listOfNotNull(failure, restoredFailure))
    }

    private fun authoritativePostApplyFailure(
        expected: AuthoritativeDiagnosticsEvaluation,
        provider: AuthoritativeDiagnosticsProvider,
        gateId: String,
    ): Diagnostic? = try {
        val committedCandidate = rehydrateSnapshot(expected.snapshot)
        if (committedCandidate.hash != expected.snapshot.hash) {
            Diagnostic(
                "Authoritative diagnostics gate '$gateId' observed a committed candidate hash different from S1.hash",
                Diagnostic.Severity.ERROR,
                code = "authoritative.postApplySnapshotMismatch",
            )
        } else {
            val committedEvaluation = provider.evaluate(committedCandidate)
            val boundaryDiagnostics = validateAuthoritativeSnapshotBoundary(
                committedCandidate,
                committedEvaluation.snapshot,
            )
            val unitsMatch = compilationUnitsMatch(expected.snapshot, committedEvaluation.snapshot)
            val semanticMismatch = boundaryDiagnostics.isNotEmpty() ||
                committedEvaluation.snapshot.hash != expected.snapshot.hash ||
                !unitsMatch ||
                committedEvaluation.rollbackEmptyDirectories != expected.rollbackEmptyDirectories ||
                committedEvaluation.sourceDirectoryToRetire != expected.sourceDirectoryToRetire
            val diagnosticDifferences = diagnosticMultisetDifferenceCount(
                expected.diagnostics,
                committedEvaluation.diagnostics,
            )
            val liveAfterProvider = rehydrateSnapshot(expected.snapshot)
            when {
                semanticMismatch -> Diagnostic(
                    "Authoritative diagnostics gate '$gateId' observed a post-apply semantic snapshot mismatch" +
                        (boundaryDiagnostics.firstOrNull()?.let { ": ${it.message}" }
                            ?: if (!unitsMatch) ": compilation-unit evidence differs" else ""),
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.postApplySnapshotMismatch",
                )
                diagnosticDifferences != 0 -> Diagnostic(
                    "Authoritative diagnostics gate '$gateId' observed $diagnosticDifferences post-apply " +
                        "diagnostic multiset mismatch(es)",
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.postApplyDiagnosticsMismatch",
                )
                liveAfterProvider.hash != expected.snapshot.hash -> Diagnostic(
                    "Authoritative diagnostics gate '$gateId' observed live workspace mutation after committed evaluation",
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.postApplySnapshotMismatch",
                )
                else -> null
            }
        }
    } catch (error: Exception) {
        Diagnostic(
            "Authoritative diagnostics gate '$gateId' failed after apply: ${error.message}",
            Diagnostic.Severity.ERROR,
            code = "authoritative.postApplyUnavailable",
        )
    }

    private fun authoritativeRestoredFailure(
        baselineSnapshot: ProjectSnapshot,
        expected: AuthoritativeDiagnosticsEvaluation,
        provider: AuthoritativeDiagnosticsProvider,
        gateId: String,
    ): Diagnostic? = try {
        val restoredCandidate = rehydrateSnapshot(baselineSnapshot)
        if (restoredCandidate.hash != baselineSnapshot.hash) {
            Diagnostic(
                "Authoritative diagnostics gate '$gateId' could not restore exact S0 hash",
                Diagnostic.Severity.ERROR,
                code = "authoritative.rollbackSnapshotMismatch",
            )
        } else {
            val restoredEvaluation = provider.evaluate(restoredCandidate)
            val boundaryDiagnostics = validateAuthoritativeSnapshotBoundary(
                restoredCandidate,
                restoredEvaluation.snapshot,
            )
            val unitsMatch = compilationUnitsMatch(expected.snapshot, restoredEvaluation.snapshot)
            val semanticMismatch = boundaryDiagnostics.isNotEmpty() ||
                restoredEvaluation.snapshot.hash != baselineSnapshot.hash ||
                !unitsMatch
            val diagnosticDifferences = diagnosticMultisetDifferenceCount(
                expected.diagnostics,
                restoredEvaluation.diagnostics,
            )
            val liveAfterProvider = rehydrateSnapshot(baselineSnapshot)
            when {
                semanticMismatch -> Diagnostic(
                    if (!unitsMatch) {
                        "Authoritative diagnostics gate '$gateId' did not reproduce baseline compilation-unit evidence after rollback"
                    } else {
                        "Authoritative diagnostics gate '$gateId' did not reproduce exact S0 hash after rollback"
                    },
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.rollbackSnapshotMismatch",
                )
                diagnosticDifferences != 0 -> Diagnostic(
                    "Authoritative diagnostics gate '$gateId' observed $diagnosticDifferences rollback " +
                        "diagnostic multiset mismatch(es)",
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.rollbackDiagnosticsMismatch",
                )
                liveAfterProvider.hash != baselineSnapshot.hash -> Diagnostic(
                    "Authoritative diagnostics gate '$gateId' observed live workspace mutation after restored evaluation",
                    Diagnostic.Severity.ERROR,
                    code = "authoritative.rollbackSnapshotMismatch",
                )
                else -> null
            }
        }
    } catch (error: Exception) {
        Diagnostic(
            "Authoritative diagnostics gate '$gateId' failed after automatic rollback: ${error.message}",
            Diagnostic.Severity.ERROR,
            code = "authoritative.rollbackUnavailable",
        )
    }

    private fun rehydrateSnapshot(expected: ProjectSnapshot): ProjectSnapshot = expected.copy(
        files = expected.files.map { file -> rehydrateTrackedFile(file, "source") },
        auxiliaryFiles = expected.auxiliaryFiles.map { file -> rehydrateTrackedFile(file, "auxiliary") },
    )

    private fun rehydrateTrackedFile(file: SourceFile, kind: String): SourceFile {
        val absolute = resolveInsideWorkspace(file.path)
        require(Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            "Expected $kind file is unavailable after transaction: ${file.path}"
        }
        return file.copy(content = Files.readString(absolute))
    }

    private fun validateClasspathEvidence(snapshot: ProjectSnapshot): List<Diagnostic> {
        val evidenceByKey = snapshot.classpathEvidence.groupBy { it.path.normalize() to it.kind }
        val duplicates = evidenceByKey.filterValues { it.size > 1 }.keys
        if (duplicates.isNotEmpty()) {
            return listOf(Diagnostic(
                "Snapshot contains ${duplicates.size} duplicate classpath evidence key(s)",
                Diagnostic.Severity.ERROR,
                code = "snapshot.scopeInvalid",
            ))
        }

        val entryEvidencePaths = snapshot.classpathEvidence
            .filter { it.kind in setOf(
                ClasspathEvidenceKind.ENTRY,
                ClasspathEvidenceKind.LOCAL_REPOSITORY_ARTIFACT,
                ClasspathEvidenceKind.SYSTEM_PATH_ARTIFACT,
            ) }
            .map { it.path.normalize() }
            .toSet()
        val missingEvidence = snapshot.modules.flatMap(Module::classpathEntries)
            .map(Path::normalize)
            .filterNot(entryEvidencePaths::contains)
            .distinct()
        if (missingEvidence.isNotEmpty()) {
            return listOf(Diagnostic(
                "Snapshot contains ${missingEvidence.size} classpath entry/entries without content evidence",
                Diagnostic.Severity.ERROR,
                code = "snapshot.scopeInvalid",
            ))
        }

        val changed = mutableListOf<Path>()
        try {
            snapshot.classpathEvidence.forEach { evidence ->
                val absolute = if (evidence.path.isAbsolute) evidence.path.toAbsolutePath().normalize()
                    else resolveInsideWorkspace(evidence.path)
                val actual = ClasspathEvidence.fingerprint(absolute, evidence.kind)
                if (actual != evidence.fingerprint) changed.add(evidence.path)
            }
        } catch (_: Exception) {
            return listOf(Diagnostic(
                "Cannot verify classpath evidence under workspace lock; rescan the project",
                Diagnostic.Severity.ERROR,
                code = "snapshot.classpathUnreadable",
            ))
        }
        return if (changed.isEmpty()) emptyList() else listOf(Diagnostic(
            "${changed.distinct().size} classpath/model input(s) changed since the supplied snapshot; rescan and regenerate the plan",
            Diagnostic.Severity.ERROR,
            code = "snapshot.classpathChanged",
        ))
    }

    private fun extensionOf(path: Path): String? = path.fileName?.toString()
        ?.substringAfterLast('.', missingDelimiterValue = "")
        ?.takeIf(String::isNotEmpty)

    private fun validateAffectedFilePreconditions(
        edit: WorkspaceEdit,
        snapshot: ProjectSnapshot,
    ): List<Diagnostic> {
        val expectedFiles = snapshot.trackedFiles.associateBy { resolveInsideWorkspace(it.path) }
        val initialRoles = linkedMapOf<Path, InitialPathRole>()
        edit.edits.forEach { fileEdit ->
            val source = resolveInsideWorkspace(fileEdit.path)
            initialRoles.putIfAbsent(source, when (fileEdit) {
                is FileEdit.Create -> InitialPathRole.MAY_BE_ABSENT
                is FileEdit.Modify, is FileEdit.Delete, is FileEdit.Rename -> InitialPathRole.MUST_BE_SCANNED
            })
            if (fileEdit is FileEdit.Rename) {
                initialRoles.putIfAbsent(resolveInsideWorkspace(fileEdit.newPath), InitialPathRole.MAY_BE_ABSENT)
            }
        }
        return buildList {
            initialRoles.forEach { (path, role) ->
                if (!path.startsWith(normalizedRoot)) return@forEach
                val relative = normalizedRoot.relativize(path)
                if (validateNoSymbolicLinkTraversal(relative) != null) return@forEach
                val expected = expectedFiles[path]
                if (expected != null) {
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        add(Diagnostic(
                            "Affected file changed after the apply snapshot was scanned: $relative",
                            Diagnostic.Severity.ERROR,
                            code = "file.preconditionChanged",
                        ))
                    } else {
                        val actualContent = try {
                            Files.readString(path)
                        } catch (error: Exception) {
                            add(Diagnostic(
                                "Cannot verify affected file precondition for $relative: ${error.message}",
                                Diagnostic.Severity.ERROR,
                                code = "file.preconditionUnreadable",
                            ))
                            return@forEach
                        }
                        if (actualContent != expected.content) {
                            add(Diagnostic(
                                "Affected file changed after the apply snapshot was scanned: $relative",
                                Diagnostic.Severity.ERROR,
                                code = "file.preconditionChanged",
                            ))
                        }
                    }
                } else if (role == InitialPathRole.MUST_BE_SCANNED) {
                    add(Diagnostic(
                        "Affected existing file was not present in the apply snapshot: $relative",
                        Diagnostic.Severity.ERROR,
                        code = "file.preconditionUnavailable",
                    ))
                } else if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                    add(Diagnostic(
                        "Affected path appeared after the apply snapshot was scanned: $relative",
                        Diagnostic.Severity.ERROR,
                        code = "file.preconditionChanged",
                    ))
                }
            }
        }
    }

    private fun validateEdits(edit: WorkspaceEdit): List<Diagnostic> = buildList {
        edit.edits.forEach { fileEdit ->
            validateInsideWorkspace(fileEdit.path)?.let(::add)
            validateNoSymbolicLinkTraversal(fileEdit.path)?.let(::add)
            if (fileEdit is FileEdit.Rename) {
                validateInsideWorkspace(fileEdit.newPath)?.let(::add)
                validateNoSymbolicLinkTraversal(fileEdit.newPath)?.let(::add)
            }
            if (fileEdit is FileEdit.Modify) validateNoOverlaps(fileEdit)?.let(::add)
        }
    }

    private fun applyPrepared(
        plan: PatchPlan,
        snapshot: ProjectSnapshot,
        approval: ApprovalRecord,
        stagedWorkspaceEdit: StagedWorkspaceEdit? = null,
        exactPostSnapshotHash: String? = null,
        rollbackEmptyDirectories: Set<Path> = emptySet(),
        sourceDirectoryToRetire: Path? = null,
    ): ApplyResult {
        val record = try {
            prepareJournalRecord(
                plan, snapshot, approval, stagedWorkspaceEdit, exactPostSnapshotHash, rollbackEmptyDirectories,
                sourceDirectoryToRetire,
            ).also { candidate ->
                require(validateReservedStagingPathsAbsent(candidate).isEmpty()) { "Reserved staging path already exists" }
            }
        } catch (error: Exception) {
            return ApplyResult.Refused(listOf(Diagnostic(
                "Cannot stage transaction before apply: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "transaction.prepareFailed",
            )))
        }

        if (plan.authorityLease?.requiresExactWorkspaceInventory == true) {
            validateTrackedWorkspaceInventory(snapshot)?.let { return ApplyResult.Refused(listOf(it)) }
        }
        if (plan.authorityLease?.requiresEmptyBuildOutputDirectories == true) {
            validateEmptyBuildOutputDirectories(snapshot)?.let { return ApplyResult.Refused(listOf(it)) }
        }
        try {
            transactionLog.prepare(record)
            transactionLog.update(record.copy(state = JournalState.APPLYING))
        } catch (error: Exception) {
            return ApplyResult.Refused(listOf(Diagnostic(
                "Cannot persist write-ahead transaction intent: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "transaction.journalFailed",
            )))
        }

        return try {
            commitPostImages(
                record,
                record.preImages,
                record.postImages,
                record.postImages.associate { it.path to it.posixPermissions },
            )
            RetiredSourceDirectories.retire(normalizedRoot, record, ::forceWorkspaceDirectory)
            transactionLog.update(record.copy(state = JournalState.APPLIED))
            ApplyResult.Applied(record.transaction)
        } catch (error: Exception) {
            val recovered = recoverJournalRecord(record.copy(state = JournalState.APPLYING), "Apply failed: ${error.message}")
            ApplyResult.Refused(listOf(Diagnostic(
                if (recovered) {
                    "Apply failed and the previous workspace state was restored: ${error.message}"
                } else {
                    "Apply failed; durable recovery is required: ${error.message}"
                },
                Diagnostic.Severity.ERROR,
                code = if (!recovered) {
                    "transaction.recoveryRequired"
                } else {
                    (error as? WorkspaceWriteException)?.code ?: "transaction.applyFailedCompensated"
                },
            )))
        }
    }

    private fun validateEmptyBuildOutputDirectories(snapshot: ProjectSnapshot): Diagnostic? = try {
        OwnedSourceInventoryReader.requireEmptyBuildOutputDirectories(snapshot)
        null
    } catch (failure: OwnedSourceCaptureException) {
        Diagnostic(
            "Declared build output directories must remain absent or empty before Apply (" +
                failure.code.name + "); rescan and regenerate the plan",
            Diagnostic.Severity.ERROR,
            code = "snapshot.buildOutputDirectoriesChanged",
        )
    }

    private fun validateTrackedWorkspaceInventory(snapshot: ProjectSnapshot): Diagnostic? {
        val observed = try {
            OwnedSourceInventoryReader.captureWorkspaceFilePaths(snapshot)
        } catch (failure: OwnedSourceCaptureException) {
            return Diagnostic(
                "Workspace file inventory cannot be verified before Apply: ${failure.code.name}",
                Diagnostic.Severity.ERROR,
                code = "snapshot.workspaceInventoryUnavailable",
            )
        }
        val expected = snapshot.trackedFiles.mapTo(hashSetOf()) { it.path.normalize() }
        if (observed == expected) return null
        val added = observed - expected
        val missing = expected - observed
        return Diagnostic(
            "Workspace file inventory changed since preview (${added.size} added, ${missing.size} missing); rescan and regenerate the plan",
            Diagnostic.Severity.ERROR,
            code = "snapshot.workspaceInventoryChanged",
            details = DiagnosticDetails(buildMap {
                added.minByOrNull(ProtocolPath::serialize)?.let { put("firstAddedPath", ProtocolPath.serialize(it)) }
                missing.minByOrNull(ProtocolPath::serialize)?.let { put("firstMissingPath", ProtocolPath.serialize(it)) }
            }),
        )
    }

    private fun prepareJournalRecord(
        plan: PatchPlan,
        snapshot: ProjectSnapshot,
        approval: ApprovalRecord,
        stagedWorkspaceEdit: StagedWorkspaceEdit? = null,
        exactPostSnapshotHash: String? = null,
        rollbackEmptyDirectories: Set<Path> = emptySet(),
        sourceDirectoryToRetire: Path? = null,
    ): TransactionJournalRecord {
        val staged = stagedWorkspaceEdit ?: stageWorkspaceEdit(plan.workspaceEdit)
        val preImages = staged.preImages.map { image ->
            val ownership = readOwnership(image.path)
            image.copy(
                posixPermissions = readPosixPermissions(image.path),
                lastModifiedMillis = readLastModifiedMillis(image.path),
                ownerName = ownership?.first,
                groupName = ownership?.second,
                userDefinedAttributes = readUserDefinedAttributes(image.path),
                aclEntries = readAclEntries(image.path),
            )
        }
        val postPermissions = derivePostPermissions(plan.workspaceEdit)
        val postMetadataSources = derivePostMetadataSources(plan.workspaceEdit, preImages)
        val preImagesByPath = preImages.associateBy(FileImage::path)
        val postImages = staged.postImages.map { image ->
            val sourceImage = image.content?.let { postMetadataSources[image.path] }?.let(preImagesByPath::get)
            image.copy(
                posixPermissions = postPermissions[image.path],
                userDefinedAttributes = sourceImage?.userDefinedAttributes,
                aclEntries = sourceImage?.aclEntries,
            )
        }
        val transaction = Transaction(
            planId = plan.id,
            snapshotHashBefore = plan.snapshotHash,
            rollbackEdit = staged.rollbackEdit,
            approval = approval,
        )
        val createdDirectories = missingParentDirectories(postImages)
        RollbackEmptyDirectories.validateScope(rollbackEmptyDirectories, createdDirectories, postImages)
        require((rollbackEmptyDirectories.isEmpty() && sourceDirectoryToRetire == null) ||
            "rollbackAuthorityProvider" !in plan.authorityLease?.attributes.orEmpty()
        ) {
            "Protected rollback requires its original post-apply directory layout"
        }
        val retiredSource = sourceDirectoryToRetire?.let {
            RetiredSourceDirectories.capture(normalizedRoot, it, transaction.id, preImages, postImages, plan.workspaceEdit)
        }
        return TransactionJournalRecord(
            transaction = transaction,
            operation = plan.operation,
            forwardEdit = plan.workspaceEdit,
            preImages = preImages,
            postImages = postImages,
            createdDirectories = createdDirectories,
            preSnapshotHash = snapshot.hash,
            postSnapshotHash = exactPostSnapshotHash ?: postSnapshotHash(snapshot, postImages),
            state = JournalState.PREPARED,
            authorityAttributes = plan.authorityLease?.attributes.orEmpty().takeIf {
                "rollbackAuthorityProvider" in it || it["retainInTransactionJournal"] == "true"
            }.orEmpty(),
            rollbackEmptyDirectories = rollbackEmptyDirectories,
            retiredSourceDirectory = retiredSource,
            history = listOf(JournalEvent(
                JournalState.PREPARED,
                Instant.now(),
                stagingReservation,
            )),
        )
    }

    private fun stageWorkspaceEdit(workspaceEdit: WorkspaceEdit): StagedWorkspaceEdit {
        val affected = workspaceEdit.affectedFiles()
            .map { normalizedRoot.relativize(resolveInsideWorkspace(it)) }
            .distinct()
        val initial = linkedMapOf<Path, String?>()
        affected.forEach { relative ->
            val absolute = normalizedRoot.resolve(relative)
            initial[relative] = if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) Files.readString(absolute) else null
        }
        val working = initial.toMutableMap()
        val rollbackEdits = mutableListOf<FileEdit>()
        workspaceEdit.edits.forEach { edit ->
            val path = normalizedRoot.relativize(resolveInsideWorkspace(edit.path))
            when (edit) {
                is FileEdit.Create -> {
                    val previous = working[path]
                    working[path] = edit.content
                    rollbackEdits += if (previous == null) FileEdit.Delete(path)
                    else FileEdit.Create(path, previous, overwrite = true)
                }
                is FileEdit.Delete -> {
                    val previous = requireNotNull(working[path]) { "Missing staged source: $path" }
                    working[path] = null
                    rollbackEdits += FileEdit.Create(path, previous, overwrite = true)
                }
                is FileEdit.Rename -> {
                    val target = normalizedRoot.relativize(resolveInsideWorkspace(edit.newPath))
                    val previous = requireNotNull(working[path]) { "Missing staged rename source: $path" }
                    working[path] = null
                    working[target] = previous
                    rollbackEdits += FileEdit.Rename(target, path)
                }
                is FileEdit.Modify -> {
                    val previous = requireNotNull(working[path]) { "Missing staged modify source: $path" }
                    working[path] = TextEdits.apply(previous, edit.textEdits)
                    rollbackEdits += FileEdit.Create(path, previous, overwrite = true)
                }
            }
        }
        return StagedWorkspaceEdit(
            preImages = initial.map { FileImage(it.key, it.value) },
            postImages = working.map { FileImage(it.key, it.value) },
            rollbackEdit = WorkspaceEdit(rollbackEdits.asReversed()),
        )
    }

    private fun postSnapshotHash(snapshot: ProjectSnapshot, postImages: List<FileImage>): String {
        val files = snapshot.files.associateByTo(linkedMapOf()) { it.path.normalize() }
        val auxiliaryFiles = snapshot.auxiliaryFiles.associateByTo(linkedMapOf()) { it.path.normalize() }
        postImages.forEach { image ->
            val path = image.path.normalize()
            if (image.content == null) {
                files.remove(path)
                auxiliaryFiles.remove(path)
            } else {
                val extension = extensionOf(path)
                if (path in files || extension in snapshot.sourceExtensions) {
                    val languageId = files[path]?.languageId ?: requireNotNull(extension)
                    files[path] = SourceFile(path, image.content, languageId)
                    auxiliaryFiles.remove(path)
                } else {
                    val languageId = auxiliaryFiles[path]?.languageId ?: extension ?: "document"
                    auxiliaryFiles[path] = SourceFile(path, image.content, languageId)
                    files.remove(path)
                }
            }
        }
        return ProjectSnapshot.hashSnapshot(
            snapshot.modules,
            files.values.toList(),
            snapshot.sourceExtensions,
            snapshot.ignoredDirectories,
            snapshot.classpathEvidence,
            snapshot.buildModels,
            auxiliaryFiles.values.toList(),
        )
    }

    private fun missingParentDirectories(postImages: List<FileImage>): List<Path> {
        val missing = linkedSetOf<Path>()
        postImages.filter { it.content != null }.forEach { image ->
            var current: Path? = resolveInsideWorkspace(image.path).parent
            while (current != null && current.startsWith(normalizedRoot) &&
                !Files.exists(current, LinkOption.NOFOLLOW_LINKS)
            ) {
                missing.add(normalizedRoot.relativize(current))
                current = current.parent
            }
        }
        return missing.sortedBy { it.nameCount }
    }

    private fun removeCreatedDirectories(directories: List<Path>) {
        directories.sortedByDescending { it.nameCount }.forEach { relative ->
            val directory = resolveInsideWorkspace(relative)
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(directory)
                directory.parent?.let(::forceWorkspaceDirectory)
            }
        }
    }

    private fun readAclEntries(path: Path): List<FileAclEntryImage>? {
        val absolute = resolveInsideWorkspace(path)
        if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) return null
        val view = Files.getFileAttributeView(
            absolute,
            AclFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        ) ?: return null
        return view.acl.map { entry ->
            FileAclEntryImage(
                type = entry.type().name,
                principal = entry.principal().name,
                permissions = entry.permissions().map(AclEntryPermission::name).sorted(),
                flags = entry.flags().map(AclEntryFlag::name).sorted(),
            )
        }
    }

    private fun readUserDefinedAttributes(path: Path): Map<String, String>? {
        val absolute = resolveInsideWorkspace(path)
        if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) return null
        val view = Files.getFileAttributeView(
            absolute,
            UserDefinedFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        ) ?: return null
        return view.list().sorted().associateWith { name ->
            val buffer = ByteBuffer.allocate(view.size(name))
            view.read(name, buffer)
            buffer.flip()
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            Base64.getEncoder().encodeToString(bytes)
        }
    }

    private fun readOwnership(path: Path): Pair<String, String?>? {
        val absolute = resolveInsideWorkspace(path)
        if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) return null
        val owner = Files.getOwner(absolute, LinkOption.NOFOLLOW_LINKS).name
        val posixView = Files.getFileAttributeView(
            absolute,
            PosixFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        val group = posixView?.readAttributes()?.group()?.name
        return owner to group
    }

    private fun readLastModifiedMillis(path: Path): Long? {
        val absolute = resolveInsideWorkspace(path)
        return if (Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            Files.getLastModifiedTime(absolute, LinkOption.NOFOLLOW_LINKS).toMillis()
        } else null
    }

    private fun readPosixPermissions(path: Path): Set<PosixFilePermission>? {
        val absolute = resolveInsideWorkspace(path)
        if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.getFileAttributeView(absolute, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) == null) {
            return null
        }
        return Files.getPosixFilePermissions(absolute, LinkOption.NOFOLLOW_LINKS)
    }

    private fun derivePostMetadataSources(
        workspaceEdit: WorkspaceEdit,
        preImages: List<FileImage>,
    ): Map<Path, Path?> {
        val sources = preImages.associate { image ->
            image.path to image.path.takeIf { image.content != null }
        }.toMutableMap()
        workspaceEdit.edits.forEach { edit ->
            val path = normalizedRoot.relativize(resolveInsideWorkspace(edit.path))
            when (edit) {
                is FileEdit.Create -> sources.putIfAbsent(path, null)
                is FileEdit.Delete -> sources[path] = null
                is FileEdit.Rename -> {
                    val target = normalizedRoot.relativize(resolveInsideWorkspace(edit.newPath))
                    sources[target] = sources[path]
                    sources[path] = null
                }
                is FileEdit.Modify -> Unit
            }
        }
        return sources
    }

    private fun derivePostPermissions(workspaceEdit: WorkspaceEdit): Map<Path, Set<PosixFilePermission>?> {
        val permissions = workspaceEdit.affectedFiles().associate { path ->
            val relative = normalizedRoot.relativize(resolveInsideWorkspace(path))
            val absolute = normalizedRoot.resolve(relative)
            relative to if (
                Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS) &&
                Files.getFileAttributeView(absolute, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) != null
            ) {
                Files.getPosixFilePermissions(absolute, LinkOption.NOFOLLOW_LINKS)
            } else null
        }.toMutableMap()
        workspaceEdit.edits.forEach { edit ->
            val path = normalizedRoot.relativize(resolveInsideWorkspace(edit.path))
            when (edit) {
                is FileEdit.Create -> if (!permissions.containsKey(path)) permissions[path] = null
                is FileEdit.Delete -> permissions[path] = null
                is FileEdit.Rename -> {
                    val target = normalizedRoot.relativize(resolveInsideWorkspace(edit.newPath))
                    permissions[target] = permissions[path]
                    permissions[path] = null
                }
                is FileEdit.Modify -> Unit
            }
        }
        return permissions
    }

    private fun commitPostImages(
        record: TransactionJournalRecord,
        preImages: List<FileImage>,
        postImages: List<FileImage>,
        desiredPermissions: Map<Path, Set<PosixFilePermission>?> = emptyMap(),
    ) {
        val stagedFiles = linkedMapOf<Path, Path>()
        val stagingProofs = linkedMapOf<Path, Pair<String, String>>()
        val reserved = ownsStagingReservation(record)
        if (reserved) transactionLog.writeStagingOwnership(record, emptyMap(), create = true)
        val preByPath = preImages.associateBy { it.path }
        val postByPath = postImages.associateBy { it.path }
        try {
            postImages.filter { it.content != null }.forEachIndexed { index, image ->
                val target = resolveInsideWorkspace(image.path)
                createDirectoriesDurably(requireNotNull(target.parent))
                val temporary = if (ownsStagingReservation(record)) stagingPath(record.transaction.id, image.path)
                    else target.parent.resolve(".refactorkit-stage-${UUID.randomUUID()}.tmp")
                val createdFileKey = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                    val createdKey = stagingFileKey(temporary)
                    val buffer = java.nio.ByteBuffer.wrap(requireNotNull(image.content).toByteArray(Charsets.UTF_8))
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                    createdKey
                }
                applyStagedPermissions(
                    temporary,
                    target,
                    image,
                    desiredPermissions[image.path],
                    preByPath,
                    postByPath,
                )
                FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
                forceWorkspaceDirectory(requireNotNull(temporary.parent))
                stagedFiles[image.path] = temporary
                // On Linux, BasicFileAttributes.creationTime can advance when file contents
                // change (some filesystems expose ctime there). Capture it after all writes
                // and permission changes, while requiring the original CREATE_NEW inode.
                stagingProofs[temporary] = stagingIdentity(temporary, createdFileKey) to
                    sha256(requireNotNull(image.content).toByteArray(Charsets.UTF_8))
                require(safeStagingFile(temporary, listOf(image.content.toByteArray(Charsets.UTF_8)), stagingProofs[temporary])) {
                    "Created staging file changed before its ownership was retained"
                }
                faultInjector.inject(PatchFaultPoint.AFTER_STAGED_FILE_FORCE, image.path, index + 1)
            }
            if (reserved) transactionLog.writeStagingOwnership(record, stagingProofs.mapKeys { (path, _) ->
                normalizedRoot.relativize(path).toString().replace('\\', '/')
            }, create = false)

            postImages.sortedBy { it.content == null }.forEachIndexed { index, image ->
                val target = resolveInsideWorkspace(image.path)
                if (image.content == null) {
                    Files.deleteIfExists(target)
                    target.parent?.let(::forceWorkspaceDirectory)
                } else {
                    val temporary = requireNotNull(stagedFiles.remove(image.path))
                    require(safeStagingFile(temporary, listOf(image.content.toByteArray(Charsets.UTF_8)), stagingProofs[temporary])) {
                        "Staging file changed before atomic replacement"
                    }
                    try {
                        Files.move(
                            temporary,
                            target,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (error: AtomicMoveNotSupportedException) {
                        throw WorkspaceWriteException(
                            "filesystem.atomicMoveUnsupported",
                            "Filesystem does not support atomic replacement for ${image.path}",
                            error,
                        )
                    }
                    target.parent?.let(::forceWorkspaceDirectory)
                }
                faultInjector.inject(PatchFaultPoint.AFTER_COMMITTED_IMAGE, image.path, index + 1)
            }
        } finally {
            stagedFiles.forEach { (imagePath, path) ->
                val bytes = postByPath[imagePath]?.content?.toByteArray(Charsets.UTF_8)
                if (bytes != null && safeStagingFile(path, listOf(bytes), stagingProofs[path])) runCatching {
                    if (Files.deleteIfExists(path)) forceWorkspaceDirectory(requireNotNull(path.parent))
                }
            }
            if (reserved && stagingImages(record).keys.none { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }) {
                transactionLog.deleteStagingOwnership(record)
            }
        }
    }

    private fun applyStagedPermissions(
        temporary: Path,
        target: Path,
        image: FileImage,
        desiredPermissions: Set<PosixFilePermission>?,
        preByPath: Map<Path, FileImage>,
        postByPath: Map<Path, FileImage>,
    ) {
        val lookup = temporary.fileSystem.userPrincipalLookupService
        image.ownerName?.let { owner -> Files.setOwner(temporary, lookup.lookupPrincipalByName(owner)) }
        val posixView = Files.getFileAttributeView(
            temporary,
            PosixFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        if (posixView != null) {
            image.groupName?.let { group -> posixView.setGroup(lookup.lookupPrincipalByGroupName(group)) }
        }
        image.aclEntries?.let { entries ->
            val view = Files.getFileAttributeView(
                temporary,
                AclFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ) ?: throw WorkspaceWriteException(
                "filesystem.aclUnsupported",
                "Filesystem cannot restore ACLs for ${image.path}",
            )
            view.acl = entries.map { entry ->
                AclEntry.newBuilder()
                    .setType(AclEntryType.valueOf(entry.type))
                    .setPrincipal(lookup.lookupPrincipalByName(entry.principal))
                    .setPermissions(entry.permissions.map(AclEntryPermission::valueOf).toSet())
                    .setFlags(entry.flags.map(AclEntryFlag::valueOf).toSet())
                    .build()
            }
        }
        image.userDefinedAttributes?.let { attributes ->
            val view = Files.getFileAttributeView(
                temporary,
                UserDefinedFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ) ?: throw WorkspaceWriteException(
                "filesystem.attributesUnsupported",
                "Filesystem cannot restore user-defined attributes for ${image.path}",
            )
            view.list().forEach(view::delete)
            attributes.toSortedMap().forEach { (name, encoded) ->
                view.write(name, ByteBuffer.wrap(Base64.getDecoder().decode(encoded)))
            }
        }
        image.lastModifiedMillis?.let { millis ->
            Files.setLastModifiedTime(temporary, java.nio.file.attribute.FileTime.fromMillis(millis))
        }
        if (posixView == null) return
        val source = when {
            Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) -> target
            else -> preByPath.values.firstOrNull { candidate ->
                candidate.content == image.content && postByPath[candidate.path]?.content == null
            }?.path?.let(::resolveInsideWorkspace)?.takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
        }
        val permissions = desiredPermissions ?: if (source != null) {
            Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS)
        } else {
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.OTHERS_READ,
            )
        }
        Files.setPosixFilePermissions(temporary, permissions)
    }

    private fun createDirectoriesDurably(directory: Path) {
        val missing = mutableListOf<Path>()
        var current: Path? = directory
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            missing.add(current)
            current = current.parent
        }
        missing.asReversed().forEach { path ->
            Files.createDirectory(path)
            forceWorkspaceDirectory(path)
            path.parent?.let(::forceWorkspaceDirectory)
        }
    }

    private fun forceWorkspaceDirectory(directory: Path) {
        try {
            FilesystemDurability.forceDirectory(directory)
        } catch (error: Exception) {
            throw WorkspaceWriteException(
                "filesystem.directoryForceFailed",
                "Cannot durably flush workspace directory: $directory (${error.message})",
                error,
            )
        }
    }

    private fun recoverIncompleteTransactions(): List<Diagnostic> {
        val records = try {
            transactionLog.cleanupOrphanedTemps()
            transactionLog.listRecords()
        } catch (error: Exception) {
            return listOf(Diagnostic(
                "Cannot inspect transaction journal during startup recovery: ${error.message}",
                Diagnostic.Severity.ERROR,
                code = "transaction.recoveryRequired",
            ))
        }
        return buildList {
            records.forEach { record ->
                try {
                    when (record.state) {
                        JournalState.PREPARED -> transactionLog.update(record.copy(state = JournalState.ROLLED_BACK))
                        JournalState.APPLYING, JournalState.ROLLING_BACK, JournalState.RECOVERY_REQUIRED -> {
                            if (!recoverJournalRecord(record, "Recovered after interrupted ${record.state.name.lowercase()}")) {
                                add(Diagnostic(
                                    "Transaction ${record.transaction.id.value} requires manual recovery",
                                    Diagnostic.Severity.ERROR,
                                    code = "transaction.recoveryRequired",
                                ))
                            }
                        }
                        JournalState.APPLIED, JournalState.ROLLED_BACK -> Unit
                    }
                } catch (error: Exception) {
                    add(Diagnostic(
                        "Transaction ${record.transaction.id.value} recovery failed: ${error.message}",
                        Diagnostic.Severity.ERROR,
                        code = "transaction.recoveryRequired",
                    ))
                }
            }
        }
    }

    private fun recoverJournalRecord(record: TransactionJournalRecord, reason: String): Boolean {
        val pre = record.preImages.associateBy { it.path }
        val post = record.postImages.associateBy { it.path }
        val current = try {
            (pre.keys + post.keys).associateWith(::readImage)
        } catch (error: Exception) {
            markRecoveryRequired(record, "$reason; cannot inspect workspace state: ${error.message}")
            return false
        }
        val compatible = current.all { (path, content) ->
            content == pre[path]?.content || content == post[path]?.content
        }
        if (!compatible) {
            markRecoveryRequired(record, "$reason; workspace state conflicts with journal images")
            return false
        }
        val ownedStages = stagingImages(record)
        val proofs = try {
            if (ownsStagingReservation(record)) transactionLog.readStagingOwnership(record).orEmpty() else emptyMap()
        } catch (error: Exception) {
            markRecoveryRequired(record, "$reason; cannot verify staging ownership: ${error.message}")
            return false
        }
        val allowed = ownedStages.keys.map { normalizedRoot.relativize(it).toString().replace('\\', '/') }.toSet()
        if (!allowed.containsAll(proofs.keys)) {
            markRecoveryRequired(record, "$reason; staging receipt contains paths outside the transaction")
            return false
        }
        val stageConflicts = validateOwnedStagingFiles(ownedStages, proofs)
        if (stageConflicts.isNotEmpty()) {
            markRecoveryRequired(record, "$reason; ${stageConflicts.joinToString("; ") { it.message }}")
            return false
        }
        val interruptedApply = record.state == JournalState.APPLYING ||
            (record.state == JournalState.RECOVERY_REQUIRED &&
                record.history.lastOrNull { it.state != JournalState.RECOVERY_REQUIRED }?.state == JournalState.APPLYING)
        val cleanup = try {
            RollbackEmptyDirectories.validateScope(record.rollbackEmptyDirectories, record.createdDirectories, record.postImages)
            val recorded = record.rollbackEmptyDirectoryIdentities
            require(record.rollbackEmptyDirectories.containsAll(recorded.keys)) { "Rollback cleanup receipt exceeds its authorization" }
            if (interruptedApply && recorded.isEmpty()) {
                RollbackEmptyDirectories.observe(normalizedRoot, record.rollbackEmptyDirectories)
            } else {
                RollbackEmptyDirectories.verifiedRecoveryReceipts(normalizedRoot, recorded)
            }
        } catch (error: Exception) {
            markRecoveryRequired(record, "$reason; cannot verify optional rollback directories: ${error.message}")
            return false
        }
        val directoryConflicts = validateCreatedDirectoryState(
            record, ownedStages.keys + cleanup.keys.map(::resolveInsideWorkspace),
        )
        if (directoryConflicts.isNotEmpty()) {
            markRecoveryRequired(record, "$reason; ${directoryConflicts.joinToString("; ") { it.message }}")
            return false
        }
        val recovering = record.copy(rollbackEmptyDirectoryIdentities = cleanup)
        return try {
            if (cleanup != record.rollbackEmptyDirectoryIdentities) transactionLog.update(recovering)
            RetiredSourceDirectories.restore(normalizedRoot, recovering, ::forceWorkspaceDirectory, recovering = true)
            val restoredCurrent = if (record.retiredSourceDirectory == null) current else current.keys.associateWith { path ->
                require(validateNoSymbolicLinkTraversal(path) == null) { "Recovery path traverses a symbolic link: $path" }
                readImage(path).also { content ->
                    require(content == pre[path]?.content || content == post[path]?.content) {
                        "Recovered source directory conflicts with journal images: $path"
                    }
                }
            }
            RollbackEmptyDirectories.remove(normalizedRoot, cleanup)
            ownedStages.keys.forEach { path ->
                if (Files.deleteIfExists(path)) forceWorkspaceDirectory(requireNotNull(path.parent))
            }
            if (ownsStagingReservation(record)) transactionLog.deleteStagingOwnership(record)
            if (restoredCurrent.any { (path, content) -> content != pre[path]?.content }) {
                commitPostImages(
                    recovering,
                    post.values.toList(),
                    pre.values.toList(),
                    pre.values.associate { it.path to it.posixPermissions },
                )
            }
            removeCreatedDirectories(record.createdDirectories)
            transactionLog.update(recovering.copy(
                state = JournalState.ROLLED_BACK, failure = reason, rollbackEmptyDirectoryIdentities = emptyMap(),
            ))
            true
        } catch (error: Exception) {
            markRecoveryRequired(recovering, "$reason; compensation failed: ${error.message}")
            false
        }
    }

    // Same-directory temporary paths are reserved by the durable transaction identity, not by a broad prefix.
    private fun stagingPath(transactionId: TransactionId, relative: Path): Path {
        val target = resolveInsideWorkspace(relative)
        val key = sha256(relative.normalize().toString().replace('\\', '/').toByteArray(Charsets.UTF_8))
        return requireNotNull(target.parent).resolve(".refactorkit-stage-${transactionId.value}-$key.tmp")
    }

    private fun ownsStagingReservation(record: TransactionJournalRecord): Boolean =
        record.history.firstOrNull()?.let { it.state == JournalState.PREPARED && it.detail == stagingReservation } == true

    private fun stagingImages(record: TransactionJournalRecord): Map<Path, List<ByteArray>> =
        if (!ownsStagingReservation(record)) emptyMap() else (record.preImages + record.postImages).filter { it.content != null }
            .groupBy { stagingPath(record.transaction.id, it.path) }
            .mapValues { (_, images) -> images.map { requireNotNull(it.content).toByteArray(Charsets.UTF_8) } }

    private fun validateReservedStagingPathsAbsent(record: TransactionJournalRecord): List<Diagnostic> =
        stagingImages(record).keys.filter { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }.map {
            Diagnostic("Reserved transaction staging path already exists: ${normalizedRoot.relativize(it)}",
                Diagnostic.Severity.ERROR, code = "rollback.conflict")
        }

    private fun stagingFileKey(path: Path): String {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(attributes.isRegularFile && !attributes.isSymbolicLink)
        return requireNotNull(attributes.fileKey()) { "Filesystem does not expose staging identity" }.toString()
    }

    private fun stagingIdentity(path: Path, expectedFileKey: String? = null): String {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(attributes.isRegularFile && !attributes.isSymbolicLink)
        val fileKey = requireNotNull(attributes.fileKey()) { "Filesystem does not expose staging identity" }.toString()
        require(expectedFileKey == null || fileKey == expectedFileKey) { "Staging file identity changed" }
        return "$fileKey|${attributes.creationTime()}"
    }

    private fun safeStagingFile(path: Path, expected: List<ByteArray>, proof: Pair<String, String>?): Boolean = runCatching {
        requireNotNull(proof) { "No successful creation receipt" }
        require(validateNoSymbolicLinkTraversal(normalizedRoot.relativize(path)) == null)
        require(stagingIdentity(path) == proof.first)
        val maximum = expected.maxOf { it.size }
        require(Files.size(path) <= maximum)
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(maximum + 1) }
        sha256(bytes) == proof.second && expected.any { it.contentEquals(bytes) }
    }.getOrDefault(false)

    private fun validateOwnedStagingFiles(stages: Map<Path, List<ByteArray>>, proofs: Map<String, Pair<String, String>>): List<Diagnostic> =
        stages.filterKeys { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }.mapNotNull { (path, expected) ->
            val key = normalizedRoot.relativize(path).toString().replace('\\', '/')
            if (safeStagingFile(path, expected, proofs[key])) null else Diagnostic(
                "Transaction staging path lacks exact creation and image ownership: $key",
                Diagnostic.Severity.ERROR, code = "rollback.conflict")
        }

    private fun readImage(path: Path): String? {
        val absolute = resolveInsideWorkspace(path)
        return if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) error("Recovery path is not a regular file: $path")
            Files.readString(absolute)
        } else null
    }

    private fun markRecoveryRequired(record: TransactionJournalRecord, failure: String) {
        runCatching { transactionLog.update(record.copy(state = JournalState.RECOVERY_REQUIRED, failure = failure)) }
    }

    private fun validateInsideWorkspace(path: Path): Diagnostic? {
        val absolute = resolveInsideWorkspace(path)
        return if (!absolute.startsWith(normalizedRoot)) {
            Diagnostic(
                "Edit path is outside workspace root: $path",
                Diagnostic.Severity.ERROR, code = "path.outsideWorkspace",
            )
        } else null
    }

    private fun validateNoSymbolicLinkTraversal(path: Path): Diagnostic? {
        val absolute = resolveInsideWorkspace(path)
        if (!absolute.startsWith(normalizedRoot)) return null
        var current = normalizedRoot
        for (component in normalizedRoot.relativize(absolute)) {
            current = current.resolve(component)
            if (Files.isSymbolicLink(current)) {
                return Diagnostic(
                    "Edit path traverses a symbolic link: $path",
                    Diagnostic.Severity.ERROR,
                    code = "path.symbolicLink",
                )
            }
        }
        return null
    }

    /**
     * Simulate file existence/type transitions before the first workspace write.
     * This prevents a predictable later refusal from leaving earlier edits applied.
     */
    private fun validateRuntimeState(edit: WorkspaceEdit): List<Diagnostic> {
        val states = mutableMapOf<Path, VirtualFileState>()
        fun state(path: Path): VirtualFileState {
            val absolute = resolveInsideWorkspace(path)
            if (!absolute.startsWith(normalizedRoot)) return VirtualFileState(false, false)
            return states.getOrPut(absolute) {
                VirtualFileState(
                    exists = Files.exists(absolute, LinkOption.NOFOLLOW_LINKS),
                    regular = Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS),
                )
            }
        }
        val diagnostics = mutableListOf<Diagnostic>()
        edit.edits.forEach { fileEdit ->
            when (fileEdit) {
                is FileEdit.Create -> {
                    val current = state(fileEdit.path)
                    if (current.exists && !fileEdit.overwrite) {
                        diagnostics += Diagnostic(
                            "Refusing to overwrite existing file: ${fileEdit.path}",
                            Diagnostic.Severity.ERROR,
                            code = "file.exists",
                        )
                    } else {
                        current.exists = true
                        current.regular = true
                    }
                }
                is FileEdit.Delete -> {
                    val current = state(fileEdit.path)
                    if (!current.exists) {
                        diagnostics += Diagnostic(
                            "Cannot delete missing file: ${fileEdit.path}",
                            Diagnostic.Severity.ERROR,
                            code = "file.missing",
                        )
                    } else {
                        current.exists = false
                        current.regular = false
                    }
                }
                is FileEdit.Rename -> {
                    val source = state(fileEdit.path)
                    val target = state(fileEdit.newPath)
                    when {
                        !source.exists -> diagnostics += Diagnostic(
                            "Cannot rename missing file: ${fileEdit.path}",
                            Diagnostic.Severity.ERROR,
                            code = "file.missing",
                        )
                        target.exists -> diagnostics += Diagnostic(
                            "Refusing to overwrite rename target: ${fileEdit.newPath}",
                            Diagnostic.Severity.ERROR,
                            code = "file.exists",
                        )
                        else -> {
                            target.exists = true
                            target.regular = source.regular
                            source.exists = false
                            source.regular = false
                        }
                    }
                }
                is FileEdit.Modify -> {
                    val current = state(fileEdit.path)
                    if (!current.exists || !current.regular) {
                        diagnostics += Diagnostic(
                            "Cannot modify missing file: ${fileEdit.path}",
                            Diagnostic.Severity.ERROR,
                            code = "file.missing",
                        )
                    }
                }
            }
        }
        return diagnostics
    }

    private fun validateNoOverlaps(edit: FileEdit.Modify): Diagnostic? {
        val sorted = edit.textEdits.sortedWith(
            compareBy<TextEdit> { it.range.start.line }.thenBy { it.range.start.character },
        )
        val overlap = sorted.zipWithNext().firstOrNull { (a, b) -> a.range.overlaps(b.range) }
        return overlap?.let {
            Diagnostic("Overlapping text edits in ${edit.path}", Diagnostic.Severity.ERROR, code = "edit.overlap")
        }
    }

    private fun resolveInsideWorkspace(path: Path): Path = normalizedRoot.resolve(path).normalize()

    private data class VirtualFileState(
        var exists: Boolean,
        var regular: Boolean,
    )

    private data class StagedWorkspaceEdit(
        val preImages: List<FileImage>,
        val postImages: List<FileImage>,
        val rollbackEdit: WorkspaceEdit,
    )

    private enum class InitialPathRole {
        MAY_BE_ABSENT,
        MUST_BE_SCANNED,
    }
}

enum class RollbackMode {
    NORMAL,
    FORCE,
}

data class WorkspaceFilesystemCapabilities(
    val fileStoreName: String,
    val fileStoreType: String,
    val journalFileStoreName: String,
    val journalFileStoreType: String,
    val journalSharesWorkspaceFileStore: Boolean,
    val atomicMoveSupported: Boolean,
    val durableFileForceSupported: Boolean,
    val durableDirectoryForceSupported: Boolean,
    val replacementStrategy: String,
    val journalStrategy: String = "create-new+file-force+atomic-replace+directory-force",
    val failures: List<String> = emptyList(),
) {
    val supportsDurableAtomicReplacement: Boolean
        get() = atomicMoveSupported && durableFileForceSupported && durableDirectoryForceSupported
}

class WorkspaceWriteException(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

sealed interface ApplyResult {
    data class Applied @JvmOverloads constructor(
        val transaction: Transaction,
        /** Staged diagnostics whose multiset was verified against the committed candidate under the workspace lock. */
        val authoritativeDiagnostics: List<Diagnostic>? = null,
    ) : ApplyResult
    data class Refused(val diagnostics: List<Diagnostic>) : ApplyResult
}

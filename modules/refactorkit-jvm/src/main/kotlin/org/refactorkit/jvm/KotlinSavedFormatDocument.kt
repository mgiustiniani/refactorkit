package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.ExternalSemanticProcessManager
import org.refactorkit.core.FileEdit
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticProcessLimits
import org.refactorkit.core.SemanticProcessSpec
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinSemanticToolchain
import org.refactorkit.kotlin.KotlinStandaloneScriptQuery.FormatOutcome
import org.refactorkit.kotlin.bridge.KotlinFormatAstProof
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

/** KtLint proposes layout in a disposable directory. A separate Kotlin parser proves preserved content. */
object KotlinSavedFormatDocument {
    const val DRAFT_CAPABILITY = "kotlinImmutableEditorOverlayFormat"
    const val DRAFT_PROVIDER_ID = "kotlin-ktlint-draft-format-v1"
    const val PREVIEW_CAPABILITY = "kotlinSavedFormatDocument"
    const val REBIND_CAPABILITY = "kotlinSavedFormatDocumentLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedFormatDocumentVerifiedApply"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestFormatDocument"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestFormatDocumentVerifiedApply"
    const val TEST_ROLLBACK_CAPABILITY = "kotlinSavedTestFormatDocumentRollbackDiagnostics"
    const val TEST_EVIDENCE_ATTRIBUTE = "kotlinFormatDocumentTestSourceEvidence"
    const val LEASE_KIND = "kotlin-saved-format-document-v1"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedFormatDocumentToolchain"
    private const val FORMATTER_ID = "ktlint-cli-1.5.0"
    private const val FORMATTER_SHA256 = "a27854622198800f50971a049dcdba38f2105d47e7e7258786c7d28045c5735d"
    private const val MAX_ARTIFACT_BYTES = 80L * 1024 * 1024
    private const val MAX_STYLE_BYTES = 32 * 1024
    private const val MAX_SOURCE_BYTES = 256 * 1024
    private val layoutRules = listOf("indent", "no-trailing-spaces", "final-newline", "op-spacing", "curly-spacing", "comma-spacing")

    fun preview(
        context: JavaBoundContext,
        path: Path,
        formatterJar: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val snapshot = context.snapshot
        fun refuse(code: String, message: String) = PatchPlan(
            operation = "formatFile", status = PatchStatus.REFUSED, snapshotHash = snapshot.hash,
            confidence = 0.0, requiresUserApproval = false, summary = message, affectedFiles = emptySet(),
            workspaceEdit = WorkspaceEdit(), riskLevel = RiskLevel.LOW, refusalCode = code,
        ) to null

        val source = snapshot.files.singleOrNull { it.path == path && it.languageId == "kotlin" && path.toString().endsWith(".kt") }
        val owners = snapshot.owningBuildSourceRoots(path)
        if (source == null || owners.map { it.root.normalize() }.distinct().size != 1 ||
            owners.any { it.generated || it.modelStatus != BuildModelStatus.AVAILABLE } ||
            '\r' in source.content || source.content.toByteArray(Charsets.UTF_8).size > MAX_SOURCE_BYTES
        ) return refuse("kotlin.formatDocumentSourceUnsupported", "Format Document requires one bounded saved LF .kt file in a non-generated source root")

        val style = style(snapshot, path) ?: return refuse(
            "kotlin.formatDocumentStyleUnsupported", "Provide one captured ancestor .editorconfig with a supported Kotlin layout",
        )
        if (!verifiedFormatter(formatterJar)) return refuse(
            "kotlin.formatDocumentFormatterUnverified", "Provide the qualified KtLint 1.5.0 JAR with the expected SHA-256",
        )
        val testScope = MixedKotlinReadService.isOwnedTestSource(snapshot, path)
        val testDocument = setOf(path).takeIf { testScope }
        fun analyze(candidate: ProjectSnapshot, token: SemanticCancellationToken): Compilation? {
            context.authority.requireCurrent()
            val bound = MixedKotlinReadService.analyzeDraft(context, candidate, path, toolchain, token,
                testEditorDocuments = testDocument)
            context.authority.requireCurrent()
            val available = bound as? MixedKotlinReadResult.Available ?: return null
            val compiler = (available.compiler as? KotlinCompilerDiagnosticsResult.Available)
                ?.takeIf { it.attestation.process != null && it.diagnostics.none { issue -> issue.severity == Diagnostic.Severity.ERROR } }
                ?: return null
            if (testScope && (available.testMainClasses == null || compiler.attestation.ephemeralClasspathHash.isBlank())) return null
            return Compilation(compiler, available.javaEvidence.takeIf { testScope })
        }
        val before = analyze(snapshot, cancellation) ?: return refuse(
            "kotlin.formatDocumentEvidenceUnavailable", "K2 could not validate the saved Kotlin source",
        )
        val formatted = try {
            format(source.content, style, formatterJar, toolchain, cancellation)
        } catch (failure: FormatRefusal) {
            return refuse(failure.code, failure.message.orEmpty())
        }
        if (formatted == source.content) return refuse("kotlin.formatDocumentNoChange", "Kotlin document already matches the qualified style")
        val range = TextEdits.rangeForOffset(source.content, 0, source.content.length)
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, listOf(TextEdit(range, formatted)))))
        val staged = WorkspaceEditSimulator.apply(snapshot, edit)
        val after = analyze(staged, cancellation)?.takeIf { it.sameTestClasspath(before) } ?: return refuse(
            "kotlin.formatDocumentEvidenceUnavailable", "K2 could not validate the proposed Kotlin layout",
        )

        val editHash = WorkspaceEditIdentity.sha256(edit)
        val lease = OperationAuthorityLease(
            kind = LEASE_KIND, operation = "formatFile", snapshotHash = snapshot.hash,
            evidenceHash = hash(listOf(snapshot.hash, context.view.contextHash, style.digest, FORMATTER_SHA256, editHash)
                .joinToString("\u0000").toByteArray(Charsets.UTF_8)),
            workspaceEditSha256 = editHash,
            requiredClasspathEvidence = snapshot.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                "javaContextHash" to context.view.contextHash, "javaContextSchemaVersion" to context.contextSchemaVersion,
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
                "kotlinFormatterId" to FORMATTER_ID, "kotlinFormatterSha256" to FORMATTER_SHA256,
                "kotlinFormatterStylePath" to ProtocolPath.serialize(style.path), "kotlinFormatterStyleSha256" to style.digest,
            ) + (before.testEvidence?.let {
                mapOf(TEST_EVIDENCE_ATTRIBUTE to it.protocolId) +
                    KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(snapshot, before.compiler.diagnostics.isEmpty())
            } ?: emptyMap()),
        )
        val gate = DiagnosticsGate.authoritative(LEASE_KIND, AuthoritativeDiagnosticsProvider { candidate ->
            fun exactInputs() = candidate.hash in setOf(snapshot.hash, staged.hash) &&
                style(candidate, path) == style && verifiedFormatter(formatterJar)
            check(exactInputs()) { "kotlin.formatDocumentEvidenceChanged: source, formatter or style changed after preview" }
            val evidence = checkNotNull(analyze(candidate, SemanticCancellationToken.NONE)?.takeIf {
                it.sameTestClasspath(before) && (before.testEvidence == null ||
                    candidate.hash != snapshot.hash || before.compiler.diagnostics.isNotEmpty() || it.compiler.diagnostics.isEmpty())
            }) {
                "kotlin.formatDocumentEvidenceChanged: the candidate no longer has K2 evidence"
            }
            check(exactInputs()) { "kotlin.formatDocumentEvidenceChanged: formatter or style changed during verification" }
            AuthoritativeDiagnosticsEvaluation(candidate, evidence.compiler.diagnostics)
        })
        return PatchPlan(
            operation = "formatFile", status = PatchStatus.PREVIEW, snapshotHash = snapshot.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Format saved Kotlin document with KtLint and verified Kotlin syntax",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST, authorityLease = lease,
            diagnosticsBefore = before.compiler.diagnostics, diagnosticsAfterPreview = after.compiler.diagnostics,
            warnings = listOf("Kotlin formatting style is bound to ${ProtocolPath.serialize(style.path)}"),
        ) to gate
    }

    fun formatDraft(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        formatterJar: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult {
        val selected = overlay.documents.singleOrNull()?.takeIf { it.path == path }
        val source = overlay.providerSnapshot.files.singleOrNull { it.path == path && it.languageId == "kotlin" }
        val owners = context.snapshot.owningBuildSourceRoots(path)
        if (selected == null || source == null || !path.toString().endsWith(".kt") ||
            owners.map { it.root.normalize() }.distinct().size != 1 ||
            owners.any { it.generated || it.modelStatus != BuildModelStatus.AVAILABLE } ||
            '\r' in source.content || source.content.toByteArray(Charsets.UTF_8).size > MAX_SOURCE_BYTES
        ) return KotlinDraftAssistResult.Refused(
            "kotlin.formatDocumentSourceUnsupported", "Format Document requires one bounded LF Kotlin buffer in a non-generated source root",
        )
        val style = style(context.snapshot, path) ?: return KotlinDraftAssistResult.Refused(
            "kotlin.formatDocumentStyleUnsupported", "Provide one captured ancestor .editorconfig with a supported Kotlin layout",
        )
        if (!verifiedFormatter(formatterJar)) return KotlinDraftAssistResult.Refused(
            "kotlin.formatDocumentFormatterUnverified", "Provide the qualified KtLint 1.5.0 JAR with the expected SHA-256",
        )
        context.authority.requireCurrent()
        val formatted = try {
            format(source.content, style, formatterJar, toolchain, cancellation)
        } catch (failure: FormatRefusal) {
            return KotlinDraftAssistResult.Refused(failure.code, failure.message.orEmpty())
        }
        context.authority.requireCurrent()
        if (style(context.snapshot, path) != style || !verifiedFormatter(formatterJar))
            return KotlinDraftAssistResult.Refused("kotlin.formatDocumentEvidenceChanged", "The Kotlin style or formatter changed during formatting")
        val provenance = hash(listOf(context.view.contextHash, overlay.overlayHash, style.digest, FORMATTER_SHA256,
            hash(formatted.toByteArray(Charsets.UTF_8))).joinToString("\u0000").toByteArray(Charsets.UTF_8))
        return KotlinDraftAssistResult.Ready(KotlinDraftAssistPayload.Format(path, formatted), provenance, null)
    }

    fun formatScript(
        snapshot: ProjectSnapshot,
        path: Path,
        source: String,
        formatterJar: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): FormatOutcome {
        if ('\r' in source) return FormatOutcome.Refused(
            "kotlin.formatDocumentSourceUnsupported", "Script formatting requires LF line endings",
        )
        val style = style(snapshot, path, script = true) ?: return FormatOutcome.Refused(
            "kotlin.formatDocumentStyleUnsupported", "Provide one captured ancestor .editorconfig with a supported Kotlin script layout",
        )
        if (!verifiedFormatter(formatterJar)) return FormatOutcome.Refused(
            "kotlin.formatDocumentFormatterUnverified", "Provide the qualified KtLint 1.5.0 JAR with the expected SHA-256",
        )
        val formatted = try {
            format(source, style, formatterJar, toolchain, cancellation, script = true)
        } catch (failure: FormatRefusal) {
            return FormatOutcome.Refused(failure.code, failure.message.orEmpty())
        }
        if (style(snapshot, path, script = true) != style || !verifiedFormatter(formatterJar)) return FormatOutcome.Refused(
            "kotlin.formatDocumentEvidenceChanged", "The Kotlin style or formatter changed during formatting",
        )
        return FormatOutcome.Verified(formatted, hash(listOf(style.digest, FORMATTER_SHA256,
            hash(formatted.toByteArray(Charsets.UTF_8))).joinToString("\u0000").toByteArray(Charsets.UTF_8)))
    }

    private data class Compilation(
        val compiler: KotlinCompilerDiagnosticsResult.Available,
        val testEvidence: MixedKotlinJavaEvidence?,
    ) {
        fun sameTestClasspath(baseline: Compilation): Boolean =
            baseline.testEvidence == null || testEvidence == baseline.testEvidence &&
                compiler.attestation.ephemeralClasspathHash == baseline.compiler.attestation.ephemeralClasspathHash
    }

    private data class Style(val path: Path, val digest: String, val indentSize: Int, val finalNewline: Boolean)

    private fun style(snapshot: ProjectSnapshot, path: Path, script: Boolean = false): Style? {
        val root = snapshot.workspace.root.toAbsolutePath().normalize()
        val directory = root.resolve(path).normalize().parent
        val file = generateSequence(directory) { it.parent }.takeWhile { it.startsWith(root) }
            .map { it.resolve(".editorconfig") }.filterNot { Files.notExists(it, LinkOption.NOFOLLOW_LINKS) }
            .toList().singleOrNull() ?: return null
        val evidence = snapshot.classpathEvidence.singleOrNull {
            it.kind == ClasspathEvidenceKind.DECLARATION_FILE && root.resolve(it.path).normalize() == file
        } ?: return null
        val bytes = runCatching {
            if (ClasspathEvidence.fingerprint(file, ClasspathEvidenceKind.DECLARATION_FILE) != evidence.fingerprint) return null
            Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_STYLE_BYTES + 1) }
        }.getOrNull() ?: return null
        if (bytes.size > MAX_STYLE_BYTES) return null
        val content = bytes.toString(Charsets.UTF_8)
        if (!content.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return null
        val settings = mutableMapOf<String, String>()
        val sections = if (script) setOf("[*.kts]", "[*.{kt,kts}]") else setOf("[*.kt]", "[*.{kt,kts}]")
        var inKotlinSection = false
        for (line in content.lineSequence().map(String::trim)) {
            if (line.isEmpty() || line.startsWith('#') || line.startsWith(';')) continue
            if (!inKotlinSection && line == "root = true") continue
            if (!inKotlinSection && line in sections) {
                inKotlinSection = true
                continue
            }
            val key = line.substringBefore('=', "").trim()
            val value = line.substringAfter('=', "").trim()
            if (!inKotlinSection || key !in setOf("indent_style", "indent_size", "end_of_line", "insert_final_newline",
                    "charset", "ktlint_code_style", "ij_kotlin_imports_layout") || settings.put(key, value) != null
            ) return null
        }
        val indent = settings["indent_size"]?.toIntOrNull()?.takeIf { it in setOf(2, 4, 8) } ?: return null
        if (settings["indent_style"] != "space" || settings["end_of_line"] != "lf" ||
            settings["charset"]?.let { it != "utf-8" } == true ||
            settings["ktlint_code_style"]?.let { it != "ktlint_official" } == true
        ) return null
        val finalNewline = settings["insert_final_newline"]?.let { it.toBooleanStrictOrNull() ?: return null } ?: true
        return Style(root.relativize(file), hash(bytes), indent, finalNewline)
    }

    private fun format(
        source: String,
        style: Style,
        formatter: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        script: Boolean = false,
    ): String {
        val extension = if (script) "kts" else "kt"
        val scratch = Files.createTempDirectory("rk-kotlin-format-")
        try {
            val input = scratch.resolve("before.$extension")
            val document = scratch.resolve("document.$extension")
            val snapshotJar = scratch.resolve("ktlint.jar")
            Files.writeString(input, source)
            Files.writeString(document, source)
            Files.writeString(scratch.resolve(".editorconfig"), buildString {
                appendLine("root = true")
                appendLine("[*.$extension]")
                appendLine("ktlint_code_style = ktlint_official")
                appendLine("indent_style = space")
                appendLine("indent_size = ${style.indentSize}")
                appendLine("end_of_line = lf")
                appendLine("insert_final_newline = ${style.finalNewline}")
                appendLine("ktlint_standard = disabled")
                layoutRules.forEach { appendLine("ktlint_standard_$it = enabled") }
            })
            Files.newInputStream(formatter, LinkOption.NOFOLLOW_LINKS).use { artifact ->
                Files.newOutputStream(snapshotJar).use { copy ->
                    val buffer = ByteArray(8192)
                    var remaining = MAX_ARTIFACT_BYTES
                    while (true) {
                        val count = artifact.read(buffer)
                        if (count < 0) break
                        remaining -= count
                        if (remaining < 0) throw FormatRefusal(
                            "kotlin.formatDocumentFormatterUnverified", "The KtLint artifact exceeds the expected size",
                        )
                        copy.write(buffer, 0, count)
                    }
                }
            }
            if (!verifiedFormatter(snapshotJar)) throw FormatRefusal(
                "kotlin.formatDocumentFormatterUnverified", "The copied KtLint JAR does not match the expected checksum",
            )
            if (run(toolchain, scratch, listOf("-jar", snapshotJar.toString(), "--format", document.fileName.toString()), cancellation) == null) {
                throw FormatRefusal("kotlin.formatDocumentFormatterFailed", "KtLint could not format the isolated Kotlin file")
            }
            if (!Files.isRegularFile(document, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(document) > MAX_SOURCE_BYTES * 2L || hash(Files.readAllBytes(input)) != hash(source.toByteArray(Charsets.UTF_8))
            ) throw FormatRefusal("kotlin.formatDocumentContentChanged", "The isolated formatter output did not preserve the expected file images")
            val parser = KotlinFormatAstProof::class.java
            val bridge = Path.of(parser.protectionDomain.codeSource.location.toURI())
            val parserClasspath = (listOf(bridge) + toolchain.compilerClasspath).distinct().joinToString(File.pathSeparator)
            val parserArgs = listOf("-cp", parserClasspath, parser.name) + if (script) listOf("--script") else emptyList()
            if (run(toolchain, scratch, parserArgs, cancellation)?.trim() != "verified") {
                throw FormatRefusal("kotlin.formatDocumentContentChanged", "Kotlin parser could not prove identical structure, comments and literals")
            }
            return Files.readString(document)
        } catch (failure: FormatRefusal) {
            throw failure
        } catch (_: Exception) {
            throw FormatRefusal("kotlin.formatDocumentFormatterFailed", "The isolated Kotlin formatting worker was unavailable")
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun run(
        toolchain: KotlinSemanticToolchain,
        scratch: Path,
        args: List<String>,
        cancellation: SemanticCancellationToken,
    ): String? {
        val spec = SemanticProcessSpec(
            id = "kotlin-format-${UUID.randomUUID()}", executable = toolchain.javaExecutable, workingDirectory = scratch,
            arguments = listOf("-Xmx256m", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8", "-Duser.home=$scratch",
                "-Djava.io.tmpdir=$scratch") + args,
            limits = SemanticProcessLimits(maxStdoutBytes = 128 * 1024L, maxStderrBytes = 64 * 1024),
        )
        return ExternalSemanticProcessManager(1).use { manager ->
            if (cancellation.isCancellationRequested()) return null
            manager.launch(spec).use { process ->
                val deadline = System.nanoTime() + 20_000_000_000L
                while (!process.awaitExit(100)) {
                    if (cancellation.isCancellationRequested() || System.nanoTime() >= deadline) return null
                }
                if (process.exitCode != 0 || process.stderrTruncated()) null else process.output.readBytes().toString(Charsets.UTF_8)
            }
        }
    }

    private fun verifiedFormatter(path: Path): Boolean = runCatching {
        if (!path.isAbsolute || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_ARTIFACT_BYTES) return false
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(8192)
            var remaining = MAX_ARTIFACT_BYTES
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                remaining -= count
                if (remaining < 0) return false
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().hex() == FORMATTER_SHA256
    }.getOrDefault(false)

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private class FormatRefusal(val code: String, message: String) : RuntimeException(message)
}

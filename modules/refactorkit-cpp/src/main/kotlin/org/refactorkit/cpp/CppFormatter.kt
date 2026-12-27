package org.refactorkit.cpp

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringPlan
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Preview-only C/C++ formatter powered by `clang-format --assume-filename`.
 * Supports all legacy and modern C/C++ file extensions (`.c`, `.h`, `.cc`,
 * `.cpp`, `.cxx`, `.hh`, `.hpp`, `.hxx`, `.ixx`, `.cppm`, `.ipp`, `.tpp`)
 * and respects project `.clang-format` configuration without writing to disk.
 */
object CppFormatter {
    fun previewFormat(
        toolchain: CppToolchain,
        snapshot: ProjectSnapshot,
        file: SourceFile,
        fallbackStyle: String = "LLVM",
        timeoutMs: Long = CppToolchain.DEFAULT_TIMEOUT_MS,
    ): RefactoringPlan {
        val clangFormat = toolchain.clangFormatExecutable
            ?: return refuse(snapshot, "cpp.clangFormatUnavailable", "clang-format executable is not configured")
        val sourceBytes = file.content.toByteArray(StandardCharsets.UTF_8)
        if (sourceBytes.size > CppToolchain.MAX_SOURCE_BYTES) {
            return refuse(snapshot, "cpp.sourceLimitExceeded", "C/C++ source exceeds ${CppToolchain.MAX_SOURCE_BYTES} byte limit")
        }
        val workspaceRoot = snapshot.workspace.root.toAbsolutePath().normalize()
        val assumedPath = workspaceRoot.resolve(file.path).normalize()
        if (!assumedPath.startsWith(workspaceRoot)) {
            return refuse(snapshot, "cpp.unsafePath", "File path escapes workspace: ${file.path}")
        }
        val builder = ProcessBuilder(
            clangFormat.toString(),
            "--style=file",
            "--fallback-style=$fallbackStyle",
            "--assume-filename=$assumedPath",
        )
        builder.directory(workspaceRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        val process = builder.start()
        var stdoutBytes = ByteArray(0)
        var stderrBytes = ByteArray(0)
        val outThread = Thread { stdoutBytes = readBounded(process.inputStream, CppToolchain.MAX_OUTPUT_BYTES) }
        val errThread = Thread { stderrBytes = readBounded(process.errorStream, CppToolchain.MAX_OUTPUT_BYTES) }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()
        try {
            process.outputStream.use { it.write(sourceBytes) }
        } catch (_: Exception) {
            // Check exit status below.
        }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return refuse(snapshot, "cpp.formatTimeout", "clang-format timed out after ${timeoutMs}ms")
        }
        outThread.join(2_000)
        errThread.join(2_000)
        if (process.exitValue() != 0) {
            val detail = stderrBytes.toString(StandardCharsets.UTF_8).trim().take(1_024)
            return refuse(snapshot, "cpp.formatFailed", detail.ifEmpty { "clang-format exited with code ${process.exitValue()}" })
        }
        val formatted = stdoutBytes.toString(StandardCharsets.UTF_8)
        if (formatted == file.content) {
            return PatchPlan(
                operation = "formatFile",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                requiresUserApproval = false,
                summary = "No formatting changes required for ${file.path}",
                affectedFiles = emptySet(),
                workspaceEdit = WorkspaceEdit(),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.LOW,
                evidence = RefactoringEvidence.STRUCTURAL,
            )
        }
        val edit = FileEdit.Modify(
            path = file.path,
            textEdits = listOf(TextEdit(fullDocumentRange(file.content), formatted)),
        )
        return PatchPlan(
            operation = "formatFile",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Preview clang-format formatting for ${file.path}",
            affectedFiles = setOf(file.path),
            workspaceEdit = WorkspaceEdit(edits = listOf(edit)),
            diagnosticsAfterPreview = emptyList(),
            warnings = emptyList(),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.STRUCTURAL,
        )
    }

    internal fun fullDocumentRange(content: String): SourceRange {
        var line = 0
        var lastLineStart = 0
        for (i in content.indices) {
            if (content[i] == '\n') {
                line += 1
                lastLineStart = i + 1
            }
        }
        return SourceRange(SourcePosition(0, 0), SourcePosition(line, content.length - lastLineStart))
    }

    private fun refuse(snapshot: ProjectSnapshot, code: String, message: String): PatchPlan = PatchPlan(
        operation = "formatFile",
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = message,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        diagnosticsAfterPreview = listOf(Diagnostic(message, Diagnostic.Severity.ERROR, code = code)),
        warnings = emptyList(),
        riskLevel = RiskLevel.HIGH,
        evidence = RefactoringEvidence.STRUCTURAL,
        refusalCode = code,
    )

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            val allowed = minOf(read, limit - total)
            if (allowed > 0) {
                out.write(buf, 0, allowed)
                total += allowed
            }
            if (total >= limit) break
        }
        return out.toByteArray()
    }
}

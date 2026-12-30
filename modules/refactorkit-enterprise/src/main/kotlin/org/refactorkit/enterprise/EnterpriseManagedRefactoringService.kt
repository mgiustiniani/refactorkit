package org.refactorkit.enterprise

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import java.nio.file.Path

/**
 * WAL-gated refactoring planner and `DiagnosticsGate` for `.properties`, `.yml`/`.yaml`,
 * and cross-language Spring Boot / Jakarta EE configuration property bindings.
 */
object EnterpriseManagedRefactoringService {
    private val CONFIG_KEY_PATTERN = Regex("""^[A-Za-z0-9_][A-Za-z0-9_.-]*$""")

    fun isValidConfigKeyInput(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.isNotEmpty() &&
            trimmed.length <= 128 &&
            !trimmed.startsWith(".") &&
            !trimmed.endsWith(".") &&
            !trimmed.contains("..") &&
            CONFIG_KEY_PATTERN.matches(trimmed)
    }

    fun previewRenameConfigProperty(
        snapshot: ProjectSnapshot,
        client: EnterpriseWorkspaceClient,
        relativePath: Path?,
        position: SourcePosition?,
        explicitOldKey: String?,
        rawNewName: String,
    ): PatchPlan {
        val resolved = client.resolveOccurrencesForRename(relativePath, position, explicitOldKey)
            ?: return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "enterprise.configKeyNotFound",
                summary = "Place the cursor on a configuration property key in `.properties`, `.yml`/`.yaml`, or `@Value(\"\${...}\")`.",
            )

        val (oldCanonicalKey, occurrences) = resolved
        val trimmedInput = rawNewName.trim()
        if (!isValidConfigKeyInput(trimmedInput)) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "enterprise.invalidConfigKey",
                summary = "Invalid configuration property key: '$rawNewName'.",
            )
        }

        // Allow passing either a full dotted key (`app.payment.read-timeout`) OR just a new leaf segment (`read-timeout` when editing YAML leaf!)
        val oldParentPrefix = oldCanonicalKey.substringBeforeLast('.', missingDelimiterValue = "")
        val newFullKey = if (!trimmedInput.contains('.') && oldParentPrefix.isNotEmpty()) {
            "$oldParentPrefix.$trimmedInput"
        } else {
            trimmedInput
        }
        val newCanonicalKey = PropertiesSemanticParser.canonicalizeConfigKey(newFullKey)
        if (newCanonicalKey == oldCanonicalKey) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "enterprise.configKeyUnchanged",
                summary = "Configuration property key '$newCanonicalKey' is unchanged.",
            )
        }

        val newParentPrefix = newCanonicalKey.substringBeforeLast('.', missingDelimiterValue = "")
        val newLeafKey = newFullKey.substringAfterLast('.')

        val editsByFile = LinkedHashMap<Path, MutableList<TextEdit>>()
        val warnings = ArrayList<String>()
        warnings.add("Staged YAML/Properties configuration diagnostics gate will validate the workspace before WAL apply.")

        for (occ in occurrences) {
            when (occ.kind) {
                ConfigOccurrenceKind.PROPERTIES_KEY,
                ConfigOccurrenceKind.JAVA_VALUE_REF,
                ConfigOccurrenceKind.PLACEHOLDER_REF -> {
                    editsByFile.getOrPut(occ.file.normalize()) { ArrayList() }
                        .add(TextEdit(occ.range, newFullKey))
                }
                ConfigOccurrenceKind.YAML_LEAF_KEY -> {
                    val yEntry = occ.yamlEntry
                    if (yEntry != null) {
                        val entryParent = PropertiesSemanticParser.canonicalizeConfigKey(
                            yEntry.dottedKey.substringBeforeLast('.', missingDelimiterValue = ""),
                        )
                        val isFlatDottedYamlKey = !yEntry.leafKey.contains(' ') && yEntry.leafKey.contains('.') && entryParent.isEmpty()
                        if (isFlatDottedYamlKey) {
                            editsByFile.getOrPut(occ.file.normalize()) { ArrayList() }
                                .add(TextEdit(occ.range, newFullKey))
                        } else if (entryParent == newParentPrefix) {
                            editsByFile.getOrPut(occ.file.normalize()) { ArrayList() }
                                .add(TextEdit(occ.range, newLeafKey))
                        } else {
                            return refusedPlan(
                                snapshot = snapshot,
                                operation = "renameSymbol",
                                code = "yaml.prefixChangeRequiresBlockMove",
                                summary = "YAML mapping '${yEntry.dottedKey}' in ${ProtocolPath.serialize(occ.file)} is nested under '$entryParent'; keep the same prefix '$entryParent.*' to rename safely across nested YAML.",
                            )
                        }
                    }
                }
                ConfigOccurrenceKind.JAVA_CONFIG_FIELD -> {
                    warnings.add(
                        "Bound @ConfigurationProperties field '${occ.detail}' in ${ProtocolPath.serialize(occ.file)} should also be renamed via Java/Kotlin Refactor Rename if its field identifier changes.",
                    )
                }
            }
        }

        if (editsByFile.isEmpty()) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "enterprise.noConfigFileEdits",
                summary = "No `.properties`, `.yml`/`.yaml`, or `@Value(\"\${...}\")` occurrences were found for '$oldCanonicalKey'.",
            )
        }

        val fileEdits = ArrayList<FileEdit>()
        for ((file, rawEdits) in editsByFile) {
            val sorted = deduplicateAndSortEdits(rawEdits) ?: return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "enterprise.overlappingEdits",
                summary = "Refused overlapping configuration edits in ${ProtocolPath.serialize(file)}.",
            )
            fileEdits.add(FileEdit.Modify(file, sorted))
        }

        return PatchPlan(
            operation = "renameSymbol",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Rename configuration property '$oldCanonicalKey' to '$newFullKey' across ${fileEdits.size} file(s)",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = emptyList(),
            warnings = warnings.distinct(),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    fun previewFormat(
        snapshot: ProjectSnapshot,
        source: SourceFile,
    ): PatchPlan {
        val formatted = when {
            EnterpriseWorkspaceClient.isPropertiesPath(source.path) ->
                PropertiesSemanticParser.formatProperties(source.path, source.content)
            EnterpriseWorkspaceClient.isYamlPath(source.path) ->
                YamlConfigurationParser.formatYaml(source.path, source.content)
            else -> null
        } ?: return refusedPlan(
            snapshot = snapshot,
            operation = "formatFile",
            code = "enterprise.formatSyntaxError",
            summary = "Cannot format ${ProtocolPath.serialize(source.path)} while it contains syntax errors.",
        )

        if (formatted == source.content) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "formatFile",
                code = "enterprise.alreadyFormatted",
                summary = "${ProtocolPath.serialize(source.path)} is already formatted.",
            )
        }

        return fullFilePlan(
            snapshot = snapshot,
            source = source,
            newContent = formatted,
            operation = "formatFile",
            summary = "Format ${ProtocolPath.serialize(source.path)}",
        )
    }

    fun previewOrganize(
        snapshot: ProjectSnapshot,
        source: SourceFile,
    ): PatchPlan {
        val organized = when {
            EnterpriseWorkspaceClient.isPropertiesPath(source.path) ->
                PropertiesSemanticParser.organizePropertiesKeys(source.path, source.content)
            EnterpriseWorkspaceClient.isYamlPath(source.path) ->
                YamlConfigurationParser.formatYaml(source.path, source.content)
            else -> null
        } ?: return refusedPlan(
            snapshot = snapshot,
            operation = "organizeImports",
            code = "enterprise.organizeNoChanges",
            summary = "Keys in ${ProtocolPath.serialize(source.path)} are already organized.",
        )

        if (organized == source.content) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "organizeImports",
                code = "enterprise.organizeNoChanges",
                summary = "Keys in ${ProtocolPath.serialize(source.path)} are already organized.",
            )
        }

        return fullFilePlan(
            snapshot = snapshot,
            source = source,
            newContent = organized,
            operation = "organizeImports",
            summary = "Organize configuration keys in ${ProtocolPath.serialize(source.path)}",
        )
    }

    fun diagnosticsGate(workspaceRoot: Path): DiagnosticsGate =
        DiagnosticsGate("enterprise-config-check") { candidateSnapshot ->
            val _unused = workspaceRoot
            val errors = ArrayList<Diagnostic>()
            for (sf in candidateSnapshot.trackedFiles) {
                if (EnterpriseWorkspaceClient.isPropertiesPath(sf.path)) {
                    errors.addAll(
                        PropertiesSemanticParser.parse(sf.path, sf.content)
                            .parseDiagnostics
                            .filter { it.severity == Diagnostic.Severity.ERROR },
                    )
                } else if (EnterpriseWorkspaceClient.isYamlPath(sf.path)) {
                    errors.addAll(
                        YamlConfigurationParser.parse(sf.path, sf.content)
                            .parseDiagnostics
                            .filter { it.severity == Diagnostic.Severity.ERROR },
                    )
                }
            }
            errors
        }

    private fun deduplicateAndSortEdits(rawEdits: List<TextEdit>): List<TextEdit>? {
        val unique = rawEdits.distinctBy {
            listOf(it.range.start.line, it.range.start.character, it.range.end.line, it.range.end.character, it.newText)
        }
        val sorted = unique.sortedWith(
            compareBy<TextEdit>({ it.range.start.line }, { it.range.start.character }, { it.range.end.line }, { it.range.end.character }),
        )
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1].range
            val curr = sorted[i].range
            val ok = prev.end.line < curr.start.line ||
                (prev.end.line == curr.start.line && prev.end.character <= curr.start.character)
            if (!ok) return null
        }
        return sorted
    }

    private fun fullFilePlan(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        newContent: String,
        operation: String,
        summary: String,
    ): PatchPlan {
        val endPos = ConfigLineIndex(source.content).positionAt(source.content.length)
        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = summary,
            affectedFiles = setOf(source.path),
            workspaceEdit = WorkspaceEdit(
                listOf(FileEdit.Modify(source.path, listOf(TextEdit(SourceRange(SourcePosition(0, 0), endPos), newContent)))),
            ),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Staged YAML/Properties diagnostics gate will run before WAL apply."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private fun refusedPlan(
        snapshot: ProjectSnapshot,
        operation: String,
        code: String,
        summary: String,
    ): PatchPlan = PatchPlan(
        operation = operation,
        status = PatchStatus.REFUSED,
        refusalCode = code,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = true,
        summary = summary,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(emptyList()),
        diagnosticsAfterPreview = emptyList(),
        warnings = emptyList(),
        riskLevel = RiskLevel.LOW,
        evidence = RefactoringEvidence.NATIVE_AST,
    )
}

package org.refactorkit.java

import org.eclipse.jdt.core.dom.Modifier
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

/**
 * Conservative Java Change Signature planner.
 *
 * Supported operations:
 * - rename one JDT-bound method parameter, with exact signed overload selection;
 * - bounded JDT-backed parameter reorder, with call-site evaluation-order guards;
 * - bounded JDT-backed add, remove, and parameter-type rows whose managed
 *   authority is qualified operation-by-operation.
 *
 * Every result is preview-only until explicitly applied through PatchEngine.
 */
class JavaChangeSignaturePlanner(private val adapter: JavaLanguageAdapter) {

    fun previewRenameParameter(
        snapshot: ProjectSnapshot,
        symbolFqnWithMethod: String,
        oldParameterName: String,
        newParameterName: String,
        acceptExternalConsumerRisk: Boolean = false,
    ): PatchPlan {
        val operation = "changeSignature.renameParameter"
        if (!isValidJavaIdentifier(oldParameterName)) return refused(snapshot, operation, "Invalid old parameter name: $oldParameterName")
        if (!isValidJavaIdentifier(newParameterName)) return refused(snapshot, operation, "Invalid new parameter name: $newParameterName")
        if (oldParameterName == newParameterName) return refused(snapshot, operation, "Old and new parameter names are the same: $oldParameterName")
        val hash = symbolFqnWithMethod.indexOf('#')
        if (hash <= 0 || hash == symbolFqnWithMethod.lastIndex) {
            return refused(snapshot, operation, "Symbol must be in the form <FQN>#<method> or <FQN>#<method>(<types>)")
        }
        val ownerFqn = symbolFqnWithMethod.substring(0, hash)
        val selector = symbolFqnWithMethod.substring(hash + 1)
        val constructor = selector.substringBefore('(') == "<init>"

        val analyzer = JdtJavaSemanticAnalyzer()
        val before = analyzer.analyze(snapshot)
        val methodPrefix = "$ownerFqn#${selector.substringBefore('(')}"
        val methods = before.symbols.filter { symbol ->
            symbol.kind == (if (constructor) JdtJavaSemanticSymbolKind.CONSTRUCTOR else JdtJavaSemanticSymbolKind.METHOD) &&
                if ('(' in selector) symbol.qualifiedName == "$ownerFqn#$selector"
                else symbol.qualifiedName.substringBefore('(') == methodPrefix
        }
        if (methods.isEmpty()) return refused(snapshot, operation, "JDT method not found: $symbolFqnWithMethod")
        if (methods.size != 1) {
            return refused(snapshot, operation, "Method selector is overloaded or ambiguous; use the exact signed selector <FQN>#<method>(<types>)")
        }
        val method = methods.single()
        val parameters = before.parameters.filter { it.methodQualifiedName == method.qualifiedName && it.name == oldParameterName }
        if (parameters.size != 1) return refused(snapshot, operation, "JDT parameter '$oldParameterName' is missing or ambiguous in ${method.qualifiedName}")
        val parameter = parameters.single()
        val file = snapshot.files.singleOrNull { it.path == parameter.path }
            ?: return refused(snapshot, operation, "Authoritative parameter source is missing: ${parameter.path}")
        JavaGeneratedSourcePolicy.reason(file)?.let { reason ->
            return refused(snapshot, operation, "Declaration file ${file.path} is generated code ($reason)")
        }
        val methodEvidence = before.methods.singleOrNull { it.qualifiedName == method.qualifiedName }
            ?: return refused(snapshot, operation, "JDT method evidence is missing: ${method.qualifiedName}")
        if (constructor && Modifier.isPublic(methodEvidence.modifiers) && hasKotlinSources(snapshot)) {
            return refused(snapshot, operation, "Public constructor change signature refuses mixed Java/Kotlin workspaces until shared JVM caller evidence is supplied")
        }
        if (constructor && Modifier.isPublic(methodEvidence.modifiers) && !acceptExternalConsumerRisk) {
            return refused(snapshot, operation, "Public constructor change signature requires acceptExternalConsumerRisk=true")
        }
        val uses = before.bindingUses.filter { it.bindingKey == parameter.parameterBindingKey }
        val ranges = listOf(parameter.sourceRange) + uses.map { it.sourceRange }
        if (ranges.any { range ->
                val start = TextEdits.offsetOf(file.content, range.start)
                val end = TextEdits.offsetOf(file.content, range.end)
                file.content.substring(start, end) != oldParameterName
            }) {
            return refused(snapshot, operation, "JDT parameter evidence does not map one-to-one to exact '$oldParameterName' tokens")
        }
        val edits = dedupeAndSort(ranges.map { TextEdit(it, newParameterName) })
        if (edits.size != ranges.size) return refused(snapshot, operation, "JDT parameter evidence contains duplicate ranges")
        val fileEdits = listOf(FileEdit.Modify(file.path, edits))
        val stagedFiles = snapshot.files.map { source ->
            if (source.path == file.path) source.copy(content = TextEdits.apply(source.content, edits)) else source
        }
        val stagedSnapshot = snapshot.copy(files = stagedFiles)
        val staged = analyzer.analyze(stagedSnapshot)
        val baselineWarningCounts = before.warnings.groupingBy(::jdtWarningIdentity).eachCount()
        val stagedWarningCounts = staged.warnings.groupingBy(::jdtWarningIdentity).eachCount()
        val introducedWarnings = stagedWarningCounts.filter { (identity, count) ->
            count > baselineWarningCounts.getOrDefault(identity, 0)
        }
        if (introducedWarnings.isNotEmpty()) {
            val introducedCount = introducedWarnings.entries.sumOf { (identity, count) ->
                count - baselineWarningCounts.getOrDefault(identity, 0)
            }
            return refused(snapshot, operation, "Staged JDT validation introduced $introducedCount error(s)")
        }
        val stagedParameter = staged.parameters.singleOrNull {
            it.methodQualifiedName == method.qualifiedName && it.index == parameter.index && it.name == newParameterName
        } ?: return refused(snapshot, operation, "Staged JDT parameter identity could not be re-established")
        val stagedUses = staged.bindingUses.count { it.bindingKey == stagedParameter.parameterBindingKey }
        if (stagedUses != uses.size) {
            return refused(snapshot, operation, "Staged JDT parameter usage count changed from ${uses.size} to $stagedUses")
        }

        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.98,
            requiresUserApproval = true,
            summary = "Rename JDT-proven parameter '$oldParameterName' → '$newParameterName' in ${method.qualifiedName}. 1 file affected.",
            affectedFiles = setOf(file.path),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf(
                "Declaration plus ${uses.size} parameter use(s) are bound to one exact JDT variable identity.",
                "Reflection, serialization frameworks, dependency injection, and annotation processors may observe parameter names.",
            ),
            riskLevel = if (method.hoverSignature.contains("public ") || method.hoverSignature.contains("protected ")) RiskLevel.HIGH else RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    fun previewChangeParameterType(
        snapshot: ProjectSnapshot,
        symbolFqnWithMethod: String,
        parameterName: String,
        newType: String,
        includeHierarchy: Boolean = false,
        acceptExternalConsumerRisk: Boolean = false,
    ): PatchPlan {
        val operation = "changeSignature.changeParameterType"
        if (!isValidJavaIdentifier(parameterName)) return refused(snapshot, operation, "Invalid parameter name: $parameterName")
        if (!isSupportedParameterType(newType)) return refused(snapshot, operation, "Unsupported or unsafe parameter type: $newType")
        val (selection, selectionRefusal) = selectJdtMethod(snapshot, symbolFqnWithMethod, operation)
        if (selection == null) return selectionRefusal!!
        if (includeHierarchy) {
            if (!acceptExternalConsumerRisk) return refused(snapshot, operation, "Hierarchy change signature requires acceptExternalConsumerRisk=true")
            return previewChangeParameterTypeHierarchy(snapshot, selection, parameterName, newType.trim())
        }
        boundedJdtSignatureRisk(snapshot, selection, operation, acceptExternalConsumerRisk)?.let { return refused(snapshot, operation, it) }
        val parameter = selection.parameters.singleOrNull { it.name == parameterName }
            ?: return refused(snapshot, operation, "JDT parameter '$parameterName' is missing or ambiguous in ${selection.method.qualifiedName}")
        val declarationText = sourceText(selection.file.content, parameter.declarationRange)
        val oldType = sourceText(selection.file.content, parameter.typeRange)
        val requestedType = newType.trim()
        if (oldType == requestedType) return refused(snapshot, operation, "New parameter type is identical to '$oldType'")
        if (declarationText.contains("@") || declarationText.contains("...") ||
            declarationText.contains("[") || declarationText.contains("]")) {
            return refused(snapshot, operation, "Annotated, vararg, and array parameters are outside the bounded type-change row")
        }
        if (selection.invocations.any { it.argumentRanges.size != selection.parameters.size }) {
            return refused(snapshot, operation, "JDT invocation argument evidence is incomplete")
        }

        val edit = FileEdit.Modify(selection.file.path, listOf(TextEdit(parameter.typeRange, requestedType)))
        val fileEdits = listOf(edit)
        val stagedSnapshot = stagedSnapshot(snapshot, fileEdits)
        val staged = analyzeStaged(stagedSnapshot)
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged JDT validation introduced $introduced error(s)")
        val expectedNames = selection.parameters.map { it.name }
        val stagedFile = stagedSnapshot.files.single { it.path == selection.file.path }
        val stagedCandidates = staged.methods.filter { candidate ->
            candidate.qualifiedName.substringBefore('(') == selection.method.qualifiedName.substringBefore('(') &&
                staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }.sortedBy { it.index }.map { it.name } == expectedNames
        }.filter { candidate ->
            val candidateParameter = staged.parameters.singleOrNull {
                it.methodQualifiedName == candidate.qualifiedName && it.index == parameter.index
            }
            candidateParameter != null && sourceText(stagedFile.content, candidateParameter.typeRange) == requestedType
        }
        if (stagedCandidates.size != 1) {
            return refused(snapshot, operation, "Staged JDT changed-method identity is missing or ambiguous")
        }
        val stagedMethod = stagedCandidates.single()
        val beforeCalls = selection.invocations.map(::invocationLocationIdentity).toSet()
        val stagedCalls = staged.invocations.filter { it.methodQualifiedName == stagedMethod.qualifiedName }
        val afterCalls = stagedCalls.map(::invocationLocationIdentity).toSet()
        if (beforeCalls != afterCalls || stagedCalls.any { it.argumentRanges.size != selection.parameters.size }) {
            return refused(snapshot, operation, "Staged JDT call-site binding changed after parameter type replacement")
        }
        val beforeUses = selection.analysis.bindingUses.count { it.bindingKey == parameter.parameterBindingKey }
        val stagedParameter = staged.parameters.single {
            it.methodQualifiedName == stagedMethod.qualifiedName && it.index == parameter.index
        }
        val stagedUses = staged.bindingUses.count { it.bindingKey == stagedParameter.parameterBindingKey }
        if (beforeUses != stagedUses) {
            return refused(snapshot, operation, "Staged JDT parameter body-use count changed from $beforeUses to $stagedUses")
        }

        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.97,
            requiresUserApproval = true,
            summary = "Change JDT-proven parameter '$parameterName' type from '$oldType' to '$requestedType' in ${selection.method.qualifiedName}; ${selection.invocations.size} call site(s) remain bound.",
            affectedFiles = setOf(selection.file.path),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf("Only the exact JDT parameter type range changes; call arguments remain byte-identical."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    fun previewAddParameter(
        snapshot: ProjectSnapshot,
        symbolFqnWithMethod: String,
        parameterType: String,
        parameterName: String,
        defaultExpression: String,
        includeHierarchy: Boolean = false,
        acceptExternalConsumerRisk: Boolean = false,
        migrateFunctionalReferences: Boolean = false,
    ): PatchPlan {
        val operation = "changeSignature.addParameter"
        if (!isSupportedParameterType(parameterType)) return refused(snapshot, operation, "Unsupported or unsafe parameter type: $parameterType")
        if (!isValidJavaIdentifier(parameterName)) return refused(snapshot, operation, "Invalid parameter name: $parameterName")
        if (!isSafeDefaultExpression(defaultExpression)) {
            return refused(snapshot, operation, "Default expression must be a single Java expression without semicolons, newlines, or top-level commas")
        }
        val (selection, selectionRefusal) = selectJdtMethod(snapshot, symbolFqnWithMethod, operation)
        if (selection == null) return selectionRefusal!!
        if (includeHierarchy) {
            if (!acceptExternalConsumerRisk) {
                return refused(snapshot, operation, "Hierarchy change signature requires acceptExternalConsumerRisk=true")
            }
            return previewAddParameterHierarchy(
                snapshot, selection, parameterType.trim(), parameterName, defaultExpression.trim(),
            )
        }
        boundedJdtSignatureRisk(
            snapshot, selection, operation, acceptExternalConsumerRisk,
            allowFunctionalReferences = migrateFunctionalReferences,
        )?.let { return refused(snapshot, operation, it) }
        if (selection.parameters.any { it.name == parameterName }) {
            return refused(snapshot, operation, "Parameter '$parameterName' already exists in ${selection.method.qualifiedName}")
        }
        if (selection.parameters.any { sourceText(selection.file.content, it.declarationRange).contains("...") }) {
            return refused(snapshot, operation, "Cannot add a parameter after an existing varargs parameter")
        }
        if (selection.invocations.any { it.argumentRanges.size != selection.parameters.size }) {
            return refused(snapshot, operation, "JDT invocation argument count is incomplete for ${selection.method.qualifiedName}")
        }
        val functionalReferences = selection.analysis.methodReferences.filter { it.methodBindingKey == selection.method.bindingKey }
        val migratesThis = functionalReferences.any { it.kind == JdtJavaSemanticMethodReferenceKind.PRIVATE_THIS_METHOD }
        if (migrateFunctionalReferences) {
            val methodName = selection.method.qualifiedName.substringAfter('#').substringBefore('(')
            val scoped = scopedFiles(snapshot, selection.method.qualifiedName.substringBefore('#'), methodName, selection.file.path)
            val lexicalReference = if (selection.method.constructor) scoped.any { it.content.contains("::new") }
                else firstMethodReference(scoped, methodName) != null
            val migratedSites = functionalReferences.mapTo(mutableSetOf()) { it.path to it.sourceRange }
            val unsupportedUse = selection.analysis.methodReferenceUses.any {
                it.methodBindingKey == selection.method.bindingKey && (it.path to it.sourceRange) !in migratedSites
            }
            if (unsupportedUse || (lexicalReference && functionalReferences.isEmpty())) {
                return refused(snapshot, operation,
                    "Every reference to the selected method requires a supported JDT binding for migration.",
                    FUNCTIONAL_REFERENCE_UNSUPPORTED)
            }
            if (migratesThis && selection.analysis.warnings.any { it.path == selection.file.path }) {
                return refused(snapshot, operation, "The declaring source requires complete JDT bindings before reference migration.",
                    FUNCTIONAL_REFERENCE_UNSUPPORTED)
            }
        } else if (functionalReferences.isNotEmpty()) {
            return refused(snapshot, operation, "Functional references require migrateFunctionalReferences=true")
        }

        val editsByPath = linkedMapOf<Path, MutableList<TextEdit>>()
        val existingDeclaration = sourceText(selection.file.content, selection.method.parameterListRange).trim()
        val newDeclaration = listOf(existingDeclaration, "${parameterType.trim()} $parameterName")
            .filter(String::isNotEmpty).joinToString(", ")
        editsByPath.getOrPut(selection.file.path) { mutableListOf() } += TextEdit(
            selection.method.parameterListRange,
            newDeclaration,
        )
        val defaultArgument = defaultExpression.trim()
        selection.invocations.forEach { invocation ->
            val source = snapshot.files.singleOrNull { it.path == invocation.path }
                ?: return refused(snapshot, operation, "JDT invocation source is missing: ${invocation.path}")
            val existingArguments = sourceText(source.content, invocation.argumentListRange).trim()
            val newArguments = listOf(existingArguments, defaultArgument).filter(String::isNotEmpty).joinToString(", ")
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(invocation.argumentListRange, newArguments)
        }
        functionalReferences.forEach { reference ->
            val source = snapshot.files.singleOrNull { it.path == reference.path }
                ?: return refused(snapshot, operation, "JDT functional-reference source is missing: ${reference.path}")
            val text = sourceText(source.content, reference.sourceRange)
            val qualifier = text.substringBefore("::").trim()
            val arguments = selection.parameters.indices.map { "arg$it" }
            val invocationArguments = (arguments + defaultArgument).joinToString(", ")
            val target = when (reference.kind) {
                JdtJavaSemanticMethodReferenceKind.STATIC_METHOD -> "$qualifier.${selection.symbol.simpleName}($invocationArguments)"
                JdtJavaSemanticMethodReferenceKind.CONSTRUCTOR -> "new $qualifier($invocationArguments)"
                JdtJavaSemanticMethodReferenceKind.PRIVATE_THIS_METHOD -> {
                    val name = selection.symbol.simpleName
                    if (!text.matches(Regex("this\\s*::\\s*${Regex.escape(name)}"))) {
                        return refused(snapshot, operation, "The this reference requires a plain receiver and method name.",
                            FUNCTIONAL_REFERENCE_UNSUPPORTED)
                    }
                    "this.$name($invocationArguments)"
                }
            }
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(
                reference.sourceRange, "(${arguments.joinToString(", ")}) -> $target",
            )
        }
        val fileEdits = editsByPath.map { (path, edits) -> FileEdit.Modify(path, dedupeAndSort(edits)) }
        val staged = analyzeStaged(stagedSnapshot(snapshot, fileEdits))
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged JDT validation introduced $introduced error(s)")
        val expectedNames = selection.parameters.map { it.name } + parameterName
        val stagedMethod = staged.methods.singleOrNull { candidate ->
            candidate.qualifiedName.substringBefore('(') == selection.method.qualifiedName.substringBefore('(') &&
                staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }.sortedBy { it.index }.map { it.name } == expectedNames
        } ?: return refused(snapshot, operation, "Staged JDT method/new-parameter identity could not be re-established")
        val stagedInvocations = staged.invocations.filter { it.methodQualifiedName == stagedMethod.qualifiedName }
        if (stagedInvocations.size != selection.invocations.size + functionalReferences.size ||
            stagedInvocations.any { it.argumentRanges.size != expectedNames.size } ||
            staged.methodReferenceUses.any { it.methodBindingKey == stagedMethod.bindingKey }
        ) return refused(snapshot, operation, "Staged JDT invocation/reference identity or count changed")
        if (migratesThis && stagedInvocations.any { it.argumentLiteralFlags.lastOrNull() != true }) {
            return refused(snapshot, operation, "A bound this reference requires a literal default argument.",
                FUNCTIONAL_REFERENCE_UNSUPPORTED)
        }

        val affected = fileEdits.map { it.path }.toSet()
        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.97,
            requiresUserApproval = true,
            summary = "Add JDT-proven parameter '${parameterType.trim()} $parameterName' to ${selection.method.qualifiedName} and update ${selection.invocations.size} in-scope call site(s) proven by JDT bindings.",
            affectedFiles = affected,
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf("Declaration and call-site argument lists are exact JDT-bound ranges."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    private fun previewAddParameterHierarchy(
        snapshot: ProjectSnapshot,
        selection: JdtMethodSelection,
        parameterType: String,
        parameterName: String,
        defaultExpression: String,
    ): PatchPlan {
        val operation = "changeSignature.addParameter"
        if (hasKotlinSources(snapshot)) return mixedJvmSignatureRefusal(snapshot, operation)
        val selectedKey = selection.symbol.bindingKey
            ?: return refused(snapshot, operation, "Selected hierarchy method has no JDT binding key")
        val familyKeys = linkedSetOf(selectedKey)
        var changed: Boolean
        do {
            changed = false
            selection.analysis.overrideRelations.forEach { relation ->
                when {
                    relation.overridingBindingKey in familyKeys ->
                        changed = familyKeys.add(relation.overriddenBindingKey) || changed
                    relation.overriddenBindingKey in familyKeys ->
                        changed = familyKeys.add(relation.overridingBindingKey) || changed
                }
            }
        } while (changed)
        val familyMethods = selection.analysis.methods.filter { it.bindingKey in familyKeys }
        if (familyMethods.map { it.bindingKey }.toSet() != familyKeys) {
            return refused(snapshot, operation, "Override family contains a declaration outside the editable source workspace")
        }
        if (familyMethods.size < 2) {
            return refused(snapshot, operation, "includeHierarchy requires at least two JDT-connected source declarations")
        }
        val methodsByName = familyMethods.associateBy { it.qualifiedName }
        val familyParameters = familyMethods.associateWith { method ->
            selection.analysis.parameters.filter { it.methodQualifiedName == method.qualifiedName }.sortedBy { it.index }
        }
        val selectedTypes = methodParameterTypes(selection.method)
        if (familyMethods.any { methodParameterTypes(it) != selectedTypes }) {
            return refused(snapshot, operation, "Override family parameter descriptors are inconsistent")
        }
        if (familyParameters.values.any { parameters -> parameters.any { it.name == parameterName } }) {
            return refused(snapshot, operation, "Parameter '$parameterName' already exists in an override-family declaration")
        }
        val sourceByPath = snapshot.files.associateBy { it.path }
        familyMethods.forEach { method ->
            val source = sourceByPath[method.path]
                ?: return refused(snapshot, operation, "Hierarchy declaration source is missing: ${method.path}")
            JavaGeneratedSourcePolicy.reason(source)?.let { reason ->
                return refused(snapshot, operation, "Hierarchy declaration ${source.path} is generated code ($reason)")
            }
            val listText = sourceText(source.content, method.parameterListRange)
            if (listText.contains("//") || listText.contains("/*") || listText.contains("...")) {
                return refused(snapshot, operation, "Hierarchy parameter lists with comments or varargs are unsupported")
            }
        }
        val methodName = selection.method.qualifiedName.substringAfter('#').substringBefore('(')
        if (firstMethodReference(snapshot.files.filter { it.languageId == "java" }, methodName) != null) {
            return refused(snapshot, operation, "Hierarchy add-parameter refuses Method reference targets")
        }
        firstStringLiteralContaining(snapshot.files.filter { it.languageId == "java" }, methodName)?.let { location ->
            return refused(snapshot, operation, "Hierarchy add-parameter refuses String literal method-name risk at $location")
        }
        val familyNames = methodsByName.keys
        val invocations = selection.analysis.invocations.filter { it.methodQualifiedName in familyNames }
        if (invocations.any { invocation ->
                val method = methodsByName.getValue(invocation.methodQualifiedName)
                invocation.argumentRanges.size != familyParameters.getValue(method).size
            }) return refused(snapshot, operation, "Hierarchy invocation argument evidence is incomplete")

        val editsByPath = linkedMapOf<Path, MutableList<TextEdit>>()
        familyMethods.forEach { method ->
            val source = sourceByPath.getValue(method.path)
            val existing = sourceText(source.content, method.parameterListRange).trim()
            val replacement = listOf(existing, "$parameterType $parameterName")
                .filter(String::isNotEmpty).joinToString(", ")
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(method.parameterListRange, replacement)
        }
        invocations.forEach { invocation ->
            val source = sourceByPath[invocation.path]
                ?: return refused(snapshot, operation, "Hierarchy invocation source is missing: ${invocation.path}")
            val existing = sourceText(source.content, invocation.argumentListRange).trim()
            val replacement = listOf(existing, defaultExpression).filter(String::isNotEmpty).joinToString(", ")
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(invocation.argumentListRange, replacement)
        }
        val fileEdits = editsByPath.map { (path, edits) -> FileEdit.Modify(path, dedupeAndSort(edits)) }
        val stagedSnapshot = stagedSnapshot(snapshot, fileEdits)
        val staged = analyzeStaged(stagedSnapshot)
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged hierarchy validation introduced $introduced error(s)")

        val stagedMethods = familyMethods.map { original ->
            val originalNames = familyParameters.getValue(original).map { it.name } + parameterName
            val candidates = staged.methods.filter { candidate ->
                candidate.qualifiedName.substringBefore('(') == original.qualifiedName.substringBefore('(') &&
                    methodParameterTypes(candidate).dropLast(1) == methodParameterTypes(original) &&
                    staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }
                        .sortedBy { it.index }.map { it.name } == originalNames
            }
            candidates.singleOrNull()
                ?: return refused(snapshot, operation, "Staged hierarchy declaration is missing or ambiguous for ${original.qualifiedName}")
        }
        val stagedKeys = stagedMethods.map { it.bindingKey }.toSet()
        val connected = linkedSetOf(stagedMethods.first().bindingKey)
        do {
            changed = false
            staged.overrideRelations.forEach { relation ->
                if (relation.overridingBindingKey in stagedKeys && relation.overriddenBindingKey in stagedKeys) {
                    when {
                        relation.overridingBindingKey in connected ->
                            changed = connected.add(relation.overriddenBindingKey) || changed
                        relation.overriddenBindingKey in connected ->
                            changed = connected.add(relation.overridingBindingKey) || changed
                    }
                }
            }
        } while (changed)
        if (connected != stagedKeys) {
            return refused(snapshot, operation, "Staged JDT override/implementer family lost connectivity")
        }
        val beforeCallsByPath = invocations.groupingBy { it.path }.eachCount()
        val stagedNames = stagedMethods.map { it.qualifiedName }.toSet()
        val stagedCalls = staged.invocations.filter { it.methodQualifiedName in stagedNames }
        val stagedCallsByPath = stagedCalls.groupingBy { it.path }.eachCount()
        if (beforeCallsByPath != stagedCallsByPath || stagedCalls.any {
                it.argumentRanges.size != selection.parameters.size + 1
            }) return refused(snapshot, operation, "Staged hierarchy call-site bindings changed")

        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.94,
            requiresUserApproval = true,
            summary = "Add parameter '$parameterType $parameterName' to ${familyMethods.size} JDT-connected override/implementer declarations and ${invocations.size} bound call site(s).",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf(
                "Public hierarchy change accepted explicit external-consumer risk; consumers outside this workspace are not editable or validated.",
                "All editable source declarations and call locations remain one connected staged JDT family.",
            ),
            riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    fun previewReorderParameters(
        snapshot: ProjectSnapshot,
        symbolFqnWithMethod: String,
        newOrder: List<String>,
        includeHierarchy: Boolean = false,
        acceptExternalConsumerRisk: Boolean = false,
    ): PatchPlan {
        val operation = "changeSignature.reorderParameters"
        val (selection, selectionRefusal) = selectJdtMethod(snapshot, symbolFqnWithMethod, operation)
        if (selection == null) return selectionRefusal!!
        if (includeHierarchy) {
            if (!acceptExternalConsumerRisk) return refused(snapshot, operation, "Hierarchy change signature requires acceptExternalConsumerRisk=true")
            return previewReorderParameterHierarchy(snapshot, selection, newOrder)
        }
        boundedJdtSignatureRisk(snapshot, selection, operation, acceptExternalConsumerRisk)?.let { return refused(snapshot, operation, it) }
        if (selection.parameters.size < 2) return refused(snapshot, operation, "Method must have at least two parameters to reorder")
        val requested = newOrder.map(String::trim).filter(String::isNotEmpty)
        val existing = selection.parameters.map { it.name }
        if (requested.size != existing.size || requested.toSet() != existing.toSet() || requested.distinct().size != requested.size) {
            return refused(snapshot, operation, "New order must list each existing parameter exactly once: ${existing.joinToString(", ")}")
        }
        if (requested == existing) return refused(snapshot, operation, "New parameter order is identical to the current order")
        val indexByName = existing.withIndex().associate { it.value to it.index }
        val reorderedIndexes = requested.map(indexByName::getValue)
        val varargs = selection.parameters.indexOfFirst {
            sourceText(selection.file.content, it.declarationRange).contains("...")
        }
        if (varargs >= 0 && reorderedIndexes.last() != varargs) {
            return refused(snapshot, operation, "Varargs parameter '${selection.parameters[varargs].name}' must remain last")
        }
        if (selection.invocations.any { it.argumentRanges.size != selection.parameters.size }) {
            return refused(snapshot, operation, "JDT invocation argument count is incomplete for ${selection.method.qualifiedName}")
        }
        if (selection.analysis.methodReferenceUses.any { it.methodBindingKey == selection.method.bindingKey }) {
            return refused(snapshot, operation, "Method-reference evaluation order cannot be preserved by parameter reordering")
        }
        reorderCallSiteRefusal(snapshot, selection.analysis, selection.invocations)?.let {
            return refused(snapshot, operation, it)
        }

        val editsByPath = linkedMapOf<Path, MutableList<TextEdit>>()
        editsByPath.getOrPut(selection.file.path) { mutableListOf() } += TextEdit(
            selection.method.parameterListRange,
            reorderedIndexes.joinToString(", ") {
                sourceText(selection.file.content, selection.parameters[it].declarationRange).trim()
            },
        )
        selection.invocations.forEach { invocation ->
            val source = snapshot.files.singleOrNull { it.path == invocation.path }
                ?: return refused(snapshot, operation, "JDT invocation source is missing: ${invocation.path}")
            val arguments = invocation.argumentRanges.map { sourceText(source.content, it).trim() }
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(
                invocation.argumentListRange,
                reorderedIndexes.joinToString(", ") { arguments[it] },
            )
        }
        val fileEdits = editsByPath.map { (path, edits) -> FileEdit.Modify(path, dedupeAndSort(edits)) }
        val staged = analyzeStaged(stagedSnapshot(snapshot, fileEdits))
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged JDT validation introduced $introduced error(s)")
        val originalTypes = methodParameterTypes(selection.method)
        val expectedTypes = reorderedIndexes.map { originalTypes[it] }
        val stagedMethod = staged.methods.singleOrNull { candidate ->
            candidate.qualifiedName.substringBefore('(') == selection.method.qualifiedName.substringBefore('(') &&
                methodParameterTypes(candidate) == expectedTypes &&
                staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }.sortedBy { it.index }.map { it.name } == requested
        } ?: return refused(snapshot, operation, "Staged JDT method/parameter identity could not be re-established")
        val stagedInvocations = staged.invocations.filter { it.methodQualifiedName == stagedMethod.qualifiedName }
        if (stagedInvocations.size != selection.invocations.size || stagedInvocations.any {
                it.argumentRanges.size != selection.parameters.size
            }) return refused(snapshot, operation, "Staged JDT invocation identity/count changed")

        val affected = fileEdits.map { it.path }.toSet()
        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.97,
            requiresUserApproval = true,
            summary = "Reorder JDT-proven parameters of ${selection.method.qualifiedName} to (${requested.joinToString(", ")}) and update ${selection.invocations.size} bound call site(s).",
            affectedFiles = affected,
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf("Declaration and call-site argument lists are exact JDT-bound ranges."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    fun previewRemoveParameter(
        snapshot: ProjectSnapshot,
        symbolFqnWithMethod: String,
        parameterName: String,
        includeHierarchy: Boolean = false,
        acceptExternalConsumerRisk: Boolean = false,
    ): PatchPlan {
        val operation = "changeSignature.removeParameter"
        if (!isValidJavaIdentifier(parameterName)) return refused(snapshot, operation, "Invalid parameter name: $parameterName")
        val (selection, selectionRefusal) = selectJdtMethod(snapshot, symbolFqnWithMethod, operation)
        if (selection == null) return selectionRefusal!!
        if (includeHierarchy) {
            if (!acceptExternalConsumerRisk) {
                return refused(snapshot, operation, "Hierarchy change signature requires acceptExternalConsumerRisk=true")
            }
            return previewRemoveParameterHierarchy(snapshot, selection, parameterName)
        }
        boundedJdtSignatureRisk(snapshot, selection, operation, acceptExternalConsumerRisk)?.let { return refused(snapshot, operation, it) }
        val removeIndex = selection.parameters.indexOfFirst { it.name == parameterName }
        if (removeIndex < 0) return refused(snapshot, operation, "JDT parameter '$parameterName' not found in ${selection.method.qualifiedName}")
        val parameter = selection.parameters[removeIndex]
        val uses = selection.analysis.bindingUses.filter { it.bindingKey == parameter.parameterBindingKey }
        if (uses.isNotEmpty()) {
            return refused(snapshot, operation, "JDT parameter '$parameterName' is used in the method body (${uses.size} bound use(s))")
        }
        if (selection.invocations.any { it.argumentRanges.size != selection.parameters.size }) {
            return refused(snapshot, operation, "JDT invocation argument count is incomplete for ${selection.method.qualifiedName}")
        }
        removedArgumentRefusal(snapshot, operation, selection.analysis, selection.invocations, removeIndex)?.let { return it }

        val editsByPath = linkedMapOf<Path, MutableList<TextEdit>>()
        val declarationText = selection.parameters.filterIndexed { index, _ -> index != removeIndex }
            .joinToString(", ") { sourceText(selection.file.content, it.declarationRange).trim() }
        editsByPath.getOrPut(selection.file.path) { mutableListOf() } += TextEdit(
            selection.method.parameterListRange,
            declarationText,
        )
        selection.invocations.forEach { invocation ->
            val source = snapshot.files.singleOrNull { it.path == invocation.path }
                ?: return refused(snapshot, operation, "JDT invocation source is missing: ${invocation.path}")
            val arguments = invocation.argumentRanges.map { sourceText(source.content, it).trim() }
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(
                invocation.argumentListRange,
                arguments.filterIndexed { index, _ -> index != removeIndex }.joinToString(", "),
            )
        }
        val fileEdits = editsByPath.map { (path, edits) -> FileEdit.Modify(path, dedupeAndSort(edits)) }
        val stagedSnapshot = stagedSnapshot(snapshot, fileEdits)
        val staged = analyzeStaged(stagedSnapshot)
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged JDT validation introduced $introduced error(s)")
        val expectedNames = selection.parameters.filterIndexed { index, _ -> index != removeIndex }.map { it.name }
        val expectedTypes = methodParameterTypes(selection.method).filterIndexed { index, _ -> index != removeIndex }
        val stagedMethod = staged.methods.singleOrNull { candidate ->
            candidate.qualifiedName.substringBefore('(') == selection.method.qualifiedName.substringBefore('(') &&
                methodParameterTypes(candidate) == expectedTypes &&
                staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }.sortedBy { it.index }.map { it.name } == expectedNames
        } ?: return refused(snapshot, operation, "Staged JDT method identity could not be re-established after parameter removal")
        val stagedInvocations = staged.invocations.filter { it.methodQualifiedName == stagedMethod.qualifiedName }
        if (stagedInvocations.size != selection.invocations.size || stagedInvocations.any {
                it.argumentRanges.size != selection.parameters.size - 1
            }) return refused(snapshot, operation, "Staged JDT invocation identity/count changed")

        val affected = fileEdits.map { it.path }.toSet()
        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.97,
            requiresUserApproval = true,
            summary = "Remove JDT-proven unused parameter '$parameterName' from ${selection.method.qualifiedName} and update ${selection.invocations.size} bound call site(s).",
            affectedFiles = affected,
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf("JDT remove-parameter declaration and call sites are exact bindings; removed arguments must be literals or exact local/parameter reads, while method references and public/hierarchy boundaries remain refused."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    private fun previewChangeParameterTypeHierarchy(snapshot: ProjectSnapshot, selection: JdtMethodSelection, parameterName: String, newType: String): PatchPlan {
        val operation = "changeSignature.changeParameterType"
        if (hasKotlinSources(snapshot)) return mixedJvmSignatureRefusal(snapshot, operation)
        val index = selection.parameters.indexOfFirst { it.name == parameterName }
        if (index < 0) return refused(snapshot, operation, "Selected JDT parameter '$parameterName' was not found")
        val selectedKey = selection.symbol.bindingKey ?: return refused(snapshot, operation, "Selected method has no JDT binding key")
        val keys = linkedSetOf(selectedKey)
        var changed: Boolean
        do {
            changed = false
            selection.analysis.overrideRelations.forEach { relation ->
                if (relation.overridingBindingKey in keys) changed = keys.add(relation.overriddenBindingKey) || changed
                if (relation.overriddenBindingKey in keys) changed = keys.add(relation.overridingBindingKey) || changed
            }
        } while (changed)
        val methods = selection.analysis.methods.filter { it.bindingKey in keys }
        if (methods.size < 2 || methods.map { it.bindingKey }.toSet() != keys) return refused(snapshot, operation, "Override family is incomplete or external")
        val params = methods.associateWith { method -> selection.analysis.parameters.filter { it.methodQualifiedName == method.qualifiedName }.sortedBy { it.index } }
        if (params.values.any { it.size != selection.parameters.size }) return refused(snapshot, operation, "Hierarchy parameter evidence is inconsistent")
        val sources = snapshot.files.associateBy { it.path }
        methods.forEach { method ->
            val source = sources[method.path] ?: return refused(snapshot, operation, "Hierarchy source is missing")
            JavaGeneratedSourcePolicy.reason(source)?.let { return refused(snapshot, operation, "Hierarchy source is generated ($it)") }
            val declaration = sourceText(source.content, params.getValue(method)[index].declarationRange)
            if (declaration.contains("@") || declaration.contains("...") || declaration.contains("[") || declaration.contains("]")) return refused(snapshot, operation, "Annotated, vararg, and array hierarchy parameters are unsupported")
        }
        val names = methods.map { it.qualifiedName }.toSet()
        val calls = selection.analysis.invocations.filter { it.methodQualifiedName in names }
        if (calls.any { it.argumentRanges.size != selection.parameters.size }) return refused(snapshot, operation, "Hierarchy invocation evidence is incomplete")
        val fileEdits = methods.groupBy { it.path }.map { (path, pathMethods) ->
            FileEdit.Modify(path, dedupeAndSort(pathMethods.map { TextEdit(params.getValue(it)[index].typeRange, newType) }))
        }
        val stagedSnapshot = stagedSnapshot(snapshot, fileEdits)
        val staged = analyzeStaged(stagedSnapshot)
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged hierarchy validation introduced $introduced error(s)")
        val stagedFiles = stagedSnapshot.files.associateBy { it.path }
        val stagedMethods = methods.map { original ->
            val expectedNames = params.getValue(original).map { it.name }
            staged.methods.singleOrNull { candidate ->
                candidate.path == original.path && candidate.qualifiedName.substringBefore('(') == original.qualifiedName.substringBefore('(') &&
                    staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }.sortedBy { it.index }.let { values ->
                        values.map { it.name } == expectedNames && values.size > index && sourceText(stagedFiles.getValue(candidate.path).content, values[index].typeRange) == newType
                    }
            } ?: return refused(snapshot, operation, "Staged hierarchy declaration is missing")
        }
        val stagedKeys = stagedMethods.map { it.bindingKey }.toSet()
        val connected = linkedSetOf(stagedMethods.first().bindingKey)
        do {
            changed = false
            staged.overrideRelations.forEach { relation -> if (relation.overridingBindingKey in stagedKeys && relation.overriddenBindingKey in stagedKeys) {
                if (relation.overridingBindingKey in connected) changed = connected.add(relation.overriddenBindingKey) || changed
                if (relation.overriddenBindingKey in connected) changed = connected.add(relation.overridingBindingKey) || changed
            } }
        } while (changed)
        if (connected != stagedKeys) return refused(snapshot, operation, "Staged hierarchy lost connectivity")
        val stagedNames = stagedMethods.map { it.qualifiedName }.toSet()
        val stagedCalls = staged.invocations.filter { it.methodQualifiedName in stagedNames }
        if (calls.map(::invocationLocationIdentity).toSet() != stagedCalls.map(::invocationLocationIdentity).toSet()) return refused(snapshot, operation, "Staged hierarchy call-site bindings changed")
        methods.forEachIndexed { methodIndex, method ->
            val before = selection.analysis.bindingUses.count { it.bindingKey == params.getValue(method)[index].parameterBindingKey }
            val afterParam = staged.parameters.single { it.methodQualifiedName == stagedMethods[methodIndex].qualifiedName && it.index == index }
            if (before != staged.bindingUses.count { it.bindingKey == afterParam.parameterBindingKey }) return refused(snapshot, operation, "Staged parameter body-use count changed")
        }
        return PatchPlan(operation = operation, status = PatchStatus.PREVIEW, snapshotHash = snapshot.hash, confidence = 0.94, requiresUserApproval = true,
            summary = "Change parameter index $index to '$newType' across ${methods.size} JDT-connected declarations; ${calls.size} calls remain bound.",
            affectedFiles = fileEdits.map { it.path }.toSet(), workspaceEdit = WorkspaceEdit(fileEdits), diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf("Public hierarchy change accepted explicit external-consumer risk."), riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.JDT_BINDING)
    }

    private fun previewReorderParameterHierarchy(
        snapshot: ProjectSnapshot,
        selection: JdtMethodSelection,
        newOrder: List<String>,
    ): PatchPlan {
        val operation = "changeSignature.reorderParameters"
        if (hasKotlinSources(snapshot)) return mixedJvmSignatureRefusal(snapshot, operation)
        val requested = newOrder.map(String::trim).filter(String::isNotEmpty)
        val selectedNames = selection.parameters.map { it.name }
        if (requested.size != selectedNames.size || requested.toSet() != selectedNames.toSet() || requested.distinct().size != requested.size) {
            return refused(snapshot, operation, "New order must list each selected parameter exactly once")
        }
        val indexByName = selectedNames.withIndex().associate { it.value to it.index }
        val indexes = requested.map(indexByName::getValue)
        val selectedKey = selection.symbol.bindingKey ?: return refused(snapshot, operation, "Selected method has no JDT binding key")
        val keys = linkedSetOf(selectedKey)
        var changed: Boolean
        do {
            changed = false
            selection.analysis.overrideRelations.forEach { relation ->
                if (relation.overridingBindingKey in keys) changed = keys.add(relation.overriddenBindingKey) || changed
                if (relation.overriddenBindingKey in keys) changed = keys.add(relation.overridingBindingKey) || changed
            }
        } while (changed)
        val methods = selection.analysis.methods.filter { it.bindingKey in keys }
        if (methods.size < 2 || methods.map { it.bindingKey }.toSet() != keys) return refused(snapshot, operation, "Override family is incomplete or external")
        val params = methods.associateWith { method -> selection.analysis.parameters.filter { it.methodQualifiedName == method.qualifiedName }.sortedBy { it.index } }
        if (params.values.any { it.size != indexes.size }) return refused(snapshot, operation, "Hierarchy parameter evidence is inconsistent")
        val sources = snapshot.files.associateBy { it.path }
        methods.forEach { method ->
            val source = sources[method.path] ?: return refused(snapshot, operation, "Hierarchy source is missing")
            JavaGeneratedSourcePolicy.reason(source)?.let { return refused(snapshot, operation, "Hierarchy source is generated ($it)") }
            val text = sourceText(source.content, method.parameterListRange)
            if (text.contains("//") || text.contains("/*") || text.contains("...")) return refused(snapshot, operation, "Comments/varargs are unsupported")
        }
        val names = methods.map { it.qualifiedName }.toSet()
        val calls = selection.analysis.invocations.filter { it.methodQualifiedName in names }
        if (calls.any { it.argumentRanges.size != indexes.size }) return refused(snapshot, operation, "Hierarchy invocation evidence is incomplete")
        val methodKeys = methods.map { it.bindingKey }.toSet()
        if (selection.analysis.methodReferenceUses.any { it.methodBindingKey in methodKeys }) {
            return refused(snapshot, operation, "Hierarchy method-reference evaluation order cannot be preserved by parameter reordering")
        }
        reorderCallSiteRefusal(snapshot, selection.analysis, calls)?.let { return refused(snapshot, operation, it) }
        val edits = linkedMapOf<Path, MutableList<TextEdit>>()
        methods.forEach { method ->
            val source = sources.getValue(method.path)
            edits.getOrPut(source.path) { mutableListOf() } += TextEdit(method.parameterListRange, indexes.joinToString(", ") { sourceText(source.content, params.getValue(method)[it].declarationRange).trim() })
        }
        calls.forEach { call ->
            val source = sources.getValue(call.path)
            val args = call.argumentRanges.map { sourceText(source.content, it).trim() }
            edits.getOrPut(source.path) { mutableListOf() } += TextEdit(call.argumentListRange, indexes.joinToString(", ") { args[it] })
        }
        val fileEdits = edits.map { (path, values) -> FileEdit.Modify(path, dedupeAndSort(values)) }
        val staged = analyzeStaged(stagedSnapshot(snapshot, fileEdits))
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged hierarchy validation introduced $introduced error(s)")
        val stagedMethods = methods.map { original ->
            val expectedNames = indexes.map { params.getValue(original)[it].name }
            val expectedTypes = indexes.map { methodParameterTypes(original)[it] }
            staged.methods.singleOrNull { candidate ->
                candidate.qualifiedName.substringBefore('(') == original.qualifiedName.substringBefore('(') && methodParameterTypes(candidate) == expectedTypes &&
                    staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }.sortedBy { it.index }.map { it.name } == expectedNames
            } ?: return refused(snapshot, operation, "Staged hierarchy declaration is missing")
        }
        val stagedKeys = stagedMethods.map { it.bindingKey }.toSet()
        val connected = linkedSetOf(stagedMethods.first().bindingKey)
        do {
            changed = false
            staged.overrideRelations.forEach { relation ->
                if (relation.overridingBindingKey in stagedKeys && relation.overriddenBindingKey in stagedKeys) {
                    if (relation.overridingBindingKey in connected) changed = connected.add(relation.overriddenBindingKey) || changed
                    if (relation.overriddenBindingKey in connected) changed = connected.add(relation.overridingBindingKey) || changed
                }
            }
        } while (changed)
        if (connected != stagedKeys) return refused(snapshot, operation, "Staged hierarchy lost connectivity")
        val stagedNames = stagedMethods.map { it.qualifiedName }.toSet()
        val stagedCalls = staged.invocations.filter { it.methodQualifiedName in stagedNames }
        if (calls.groupingBy { it.path }.eachCount() != stagedCalls.groupingBy { it.path }.eachCount()) return refused(snapshot, operation, "Staged call bindings changed")
        return PatchPlan(operation = operation, status = PatchStatus.PREVIEW, snapshotHash = snapshot.hash, confidence = 0.94,
            requiresUserApproval = true, summary = "Reorder ${methods.size} JDT-connected declarations and ${calls.size} bound call site(s).",
            affectedFiles = fileEdits.map { it.path }.toSet(), workspaceEdit = WorkspaceEdit(fileEdits), diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf("Public hierarchy change accepted explicit external-consumer risk."), riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.JDT_BINDING)
    }

    private fun previewRemoveParameterHierarchy(
        snapshot: ProjectSnapshot,
        selection: JdtMethodSelection,
        selectedParameterName: String,
    ): PatchPlan {
        val operation = "changeSignature.removeParameter"
        if (hasKotlinSources(snapshot)) return mixedJvmSignatureRefusal(snapshot, operation)
        val selectedIndex = selection.parameters.indexOfFirst { it.name == selectedParameterName }
        if (selectedIndex < 0) return refused(snapshot, operation, "Selected JDT parameter '$selectedParameterName' was not found")
        val selectedKey = selection.symbol.bindingKey
            ?: return refused(snapshot, operation, "Selected hierarchy method has no JDT binding key")
        val familyKeys = linkedSetOf(selectedKey)
        var changed: Boolean
        do {
            changed = false
            selection.analysis.overrideRelations.forEach { relation ->
                when {
                    relation.overridingBindingKey in familyKeys -> changed = familyKeys.add(relation.overriddenBindingKey) || changed
                    relation.overriddenBindingKey in familyKeys -> changed = familyKeys.add(relation.overridingBindingKey) || changed
                }
            }
        } while (changed)
        val familyMethods = selection.analysis.methods.filter { it.bindingKey in familyKeys }
        if (familyMethods.map { it.bindingKey }.toSet() != familyKeys || familyMethods.size < 2) {
            return refused(snapshot, operation, "Override family is incomplete or contains a declaration outside the editable source workspace")
        }
        val parametersByMethod = familyMethods.associateWith { method ->
            selection.analysis.parameters.filter { it.methodQualifiedName == method.qualifiedName }.sortedBy { it.index }
        }
        if (parametersByMethod.values.any { it.size != selection.parameters.size }) {
            return refused(snapshot, operation, "Override family parameter evidence is inconsistent")
        }
        val removedParameters = parametersByMethod.values.map { it[selectedIndex] }
        if (removedParameters.any { parameter ->
                selection.analysis.bindingUses.any { it.bindingKey == parameter.parameterBindingKey }
            }) return refused(snapshot, operation, "A hierarchy parameter at index $selectedIndex is used in an implementation body")
        val sources = snapshot.files.associateBy { it.path }
        familyMethods.forEach { method ->
            val source = sources[method.path] ?: return refused(snapshot, operation, "Hierarchy source is missing: ${method.path}")
            JavaGeneratedSourcePolicy.reason(source)?.let { return refused(snapshot, operation, "Hierarchy source is generated code ($it)") }
            val text = sourceText(source.content, method.parameterListRange)
            if (text.contains("//") || text.contains("/*") || text.contains("...")) {
                return refused(snapshot, operation, "Hierarchy parameter lists with comments or varargs are unsupported")
            }
        }
        val methodName = selection.method.qualifiedName.substringAfter('#').substringBefore('(')
        if (firstMethodReference(snapshot.files.filter { it.languageId == "java" }, methodName) != null) {
            return refused(snapshot, operation, "Hierarchy remove-parameter refuses Method reference targets")
        }
        val familyNames = familyMethods.map { it.qualifiedName }.toSet()
        val invocations = selection.analysis.invocations.filter { it.methodQualifiedName in familyNames }
        if (invocations.any { it.argumentRanges.size != selection.parameters.size }) {
            return refused(snapshot, operation, "Hierarchy invocation evidence is incomplete")
        }
        removedArgumentRefusal(snapshot, operation, selection.analysis, invocations, selectedIndex)?.let { return it }
        val editsByPath = linkedMapOf<Path, MutableList<TextEdit>>()
        familyMethods.forEach { method ->
            val source = sources.getValue(method.path)
            val parameters = parametersByMethod.getValue(method)
            val replacement = parameters.filterIndexed { index, _ -> index != selectedIndex }
                .joinToString(", ") { sourceText(source.content, it.declarationRange).trim() }
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(method.parameterListRange, replacement)
        }
        invocations.forEach { invocation ->
            val source = sources[invocation.path] ?: return refused(snapshot, operation, "Hierarchy invocation source is missing")
            val arguments = invocation.argumentRanges.map { sourceText(source.content, it).trim() }
            editsByPath.getOrPut(source.path) { mutableListOf() } += TextEdit(
                invocation.argumentListRange,
                arguments.filterIndexed { index, _ -> index != selectedIndex }.joinToString(", "),
            )
        }
        val fileEdits = editsByPath.map { (path, edits) -> FileEdit.Modify(path, dedupeAndSort(edits)) }
        val stagedSnapshot = stagedSnapshot(snapshot, fileEdits)
        val staged = analyzeStaged(stagedSnapshot)
        val introduced = introducedJdtWarningCount(selection.analysis, staged)
        if (introduced > 0) return refused(snapshot, operation, "Staged hierarchy validation introduced $introduced error(s)")
        val stagedMethods = familyMethods.map { original ->
            val oldParameters = parametersByMethod.getValue(original)
            val expectedNames = oldParameters.filterIndexed { index, _ -> index != selectedIndex }.map { it.name }
            val expectedTypes = methodParameterTypes(original).filterIndexed { index, _ -> index != selectedIndex }
            staged.methods.singleOrNull { candidate ->
                candidate.qualifiedName.substringBefore('(') == original.qualifiedName.substringBefore('(') &&
                    methodParameterTypes(candidate) == expectedTypes &&
                    staged.parameters.filter { it.methodQualifiedName == candidate.qualifiedName }.sortedBy { it.index }.map { it.name } == expectedNames
            } ?: return refused(snapshot, operation, "Staged hierarchy declaration is missing for ${original.qualifiedName}")
        }
        val stagedKeys = stagedMethods.map { it.bindingKey }.toSet()
        val connected = linkedSetOf(stagedMethods.first().bindingKey)
        do {
            changed = false
            staged.overrideRelations.forEach { relation ->
                if (relation.overridingBindingKey in stagedKeys && relation.overriddenBindingKey in stagedKeys) {
                    if (relation.overridingBindingKey in connected) changed = connected.add(relation.overriddenBindingKey) || changed
                    if (relation.overriddenBindingKey in connected) changed = connected.add(relation.overridingBindingKey) || changed
                }
            }
        } while (changed)
        if (connected != stagedKeys) return refused(snapshot, operation, "Staged JDT hierarchy lost connectivity")
        val stagedNames = stagedMethods.map { it.qualifiedName }.toSet()
        val stagedCalls = staged.invocations.filter { it.methodQualifiedName in stagedNames }
        if (invocations.groupingBy { it.path }.eachCount() != stagedCalls.groupingBy { it.path }.eachCount() ||
            stagedCalls.any { it.argumentRanges.size != selection.parameters.size - 1 }) {
            return refused(snapshot, operation, "Staged hierarchy call-site bindings changed")
        }
        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.94,
            requiresUserApproval = true,
            summary = "Remove unused parameter index $selectedIndex from ${familyMethods.size} JDT-connected declarations and ${invocations.size} bound call site(s).",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = diagnosticsAfter(snapshot, fileEdits),
            warnings = listOf("Public hierarchy change accepted explicit external-consumer risk."),
            riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.JDT_BINDING,
        )
    }

    private data class JdtMethodSelection(
        val analysis: JdtJavaSemanticAnalysisResult,
        val method: JdtJavaSemanticMethod,
        val symbol: JdtJavaSemanticSymbol,
        val file: org.refactorkit.core.SourceFile,
        val parameters: List<JdtJavaSemanticParameter>,
        val invocations: List<JdtJavaSemanticInvocation>,
    )

    private fun selectJdtMethod(
        snapshot: ProjectSnapshot,
        selectorText: String,
        operation: String,
    ): Pair<JdtMethodSelection?, PatchPlan?> {
        val hash = selectorText.indexOf('#')
        if (hash <= 0 || hash == selectorText.lastIndex) {
            return null to refused(snapshot, operation, "Symbol must be <FQN>#<method> or <FQN>#<method>(<types>)")
        }
        val owner = selectorText.substring(0, hash)
        val selector = selectorText.substring(hash + 1)
        val prefix = "$owner#${selector.substringBefore('(')}"
        val analysis = JdtJavaSemanticAnalyzer().analyze(snapshot)
        val methods = analysis.methods.filter {
            if ('(' in selector) it.qualifiedName == "$owner#$selector"
            else it.qualifiedName.substringBefore('(') == prefix
        }
        if (methods.isEmpty()) return null to refused(snapshot, operation, "JDT method not found: $selectorText")
        if (methods.size != 1) return null to refused(
            snapshot,
            operation,
            "Method selector is overloaded or ambiguous; use exact signed selector <FQN>#<method>(<types>)",
        )
        val method = methods.single()
        val expectedKind = if (method.constructor) JdtJavaSemanticSymbolKind.CONSTRUCTOR else JdtJavaSemanticSymbolKind.METHOD
        val symbol = analysis.symbols.singleOrNull {
            it.kind == expectedKind && it.qualifiedName == method.qualifiedName
        } ?: return null to refused(snapshot, operation, "JDT method symbol is missing or ambiguous: ${method.qualifiedName}")
        val file = snapshot.files.singleOrNull { it.path == method.path }
            ?: return null to refused(snapshot, operation, "Authoritative method source is missing: ${method.path}")
        JavaGeneratedSourcePolicy.reason(file)?.let { reason ->
            return null to refused(snapshot, operation, "Declaration file ${file.path} is generated code ($reason)")
        }
        val parameters = analysis.parameters.filter { it.methodQualifiedName == method.qualifiedName }.sortedBy { it.index }
        val invocations = analysis.invocations.filter { it.methodQualifiedName == method.qualifiedName }
        return JdtMethodSelection(analysis, method, symbol, file, parameters, invocations) to null
    }

    private fun reorderCallSiteRefusal(
        snapshot: ProjectSnapshot,
        analysis: JdtJavaSemanticAnalysisResult,
        invocations: List<JdtJavaSemanticInvocation>,
    ): String? {
        for (invocation in invocations) {
            if (invocation.evidence != JdtJavaSemanticEvidence.JDT_BINDING) {
                return "Call-site evaluation order is not backed by complete JDT bindings"
            }
            val source = snapshot.files.singleOrNull { it.path == invocation.path }
                ?: return "Call-site evaluation order is unknown because a bound source file is missing"
            val argumentList = sourceText(source.content, invocation.argumentListRange)
            if (argumentList.contains("//") || argumentList.contains("/*")) {
                return "Call-site argument comments cannot be preserved by the bounded parameter reorder"
            }
            if (invocation.argumentRanges.withIndex().any { (index, range) ->
                    !isOrderIndependentReorderArgument(
                        source,
                        range,
                        analysis,
                        invocation.argumentLiteralFlags.getOrNull(index) == true,
                    )
                }) {
                return "Call-site evaluation order could change for an argument expression; only literals and exact JDT-bound local/parameter reads are supported"
            }
        }
        return null
    }

    private fun removedArgumentRefusal(
        snapshot: ProjectSnapshot,
        operation: String,
        analysis: JdtJavaSemanticAnalysisResult,
        invocations: List<JdtJavaSemanticInvocation>,
        removedIndex: Int,
    ): PatchPlan? {
        for (invocation in invocations) {
            if (invocation.evidence != JdtJavaSemanticEvidence.JDT_BINDING) {
                return refused(snapshot, operation, "Removed call-site argument is not backed by complete JDT bindings")
            }
            val source = snapshot.files.singleOrNull { it.path == invocation.path }
                ?: return refused(snapshot, operation, "Removed call-site argument is unknown because a bound source file is missing")
            val argumentList = sourceText(source.content, invocation.argumentListRange)
            if (argumentList.contains("//") || argumentList.contains("/*")) {
                return refused(snapshot, operation, "Call-site argument comments cannot be preserved by bounded parameter removal")
            }
            val range = invocation.argumentRanges.getOrNull(removedIndex)
                ?: return refused(snapshot, operation, "JDT invocation does not contain the selected argument at index $removedIndex")
            if (!isOrderIndependentReorderArgument(
                    source,
                    range,
                    analysis,
                    invocation.argumentLiteralFlags.getOrNull(removedIndex) == true,
                )
            ) {
                return refused(
                    snapshot, operation,
                    "Removed call-site argument may have observable effects; " +
                        "only literals and exact JDT-bound local/parameter reads are supported",
                    code = "java.changeSignature.removedArgumentMayHaveEffects",
                )
            }
        }
        return null
    }

    private fun isOrderIndependentReorderArgument(
        source: org.refactorkit.core.SourceFile,
        range: org.refactorkit.core.SourceRange,
        analysis: JdtJavaSemanticAnalysisResult,
        sideEffectFreeLiteral: Boolean,
    ): Boolean {
        if (sideEffectFreeLiteral) return true
        val expression = sourceText(source.content, range).trim()
        if (!expression.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*"))) return false
        val use = analysis.bindingUses.singleOrNull {
            it.path == source.path && it.sourceRange == range && !it.isImport
        } ?: return false
        return use.evidence == JdtJavaSemanticEvidence.JDT_BINDING && !use.recovered &&
            use.symbolQualifiedName == null && use.jvmIdentity == null
    }

    private fun boundedJdtSignatureRisk(
        snapshot: ProjectSnapshot,
        selection: JdtMethodSelection,
        operation: String,
        acceptExternalConsumerRisk: Boolean = false,
        allowFunctionalReferences: Boolean = false,
    ): String? {
        val ownerName = selection.method.qualifiedName.substringBefore('#')
        val owner = selection.analysis.symbols.singleOrNull {
            it.qualifiedName == ownerName && it.kind in setOf(
                JdtJavaSemanticSymbolKind.CLASS,
                JdtJavaSemanticSymbolKind.INTERFACE,
                JdtJavaSemanticSymbolKind.ENUM,
                JdtJavaSemanticSymbolKind.RECORD,
            )
        }
        if (owner?.kind == JdtJavaSemanticSymbolKind.INTERFACE) {
            return "$operation refuses interface methods until the complete implementer hierarchy is selected"
        }
        if (selection.method.constructor && Modifier.isPublic(selection.method.modifiers) && hasKotlinSources(snapshot)) {
            return "$operation refuses mixed Java/Kotlin workspaces until shared JVM caller evidence is supplied"
        }
        if (Modifier.isPublic(selection.method.modifiers) || Modifier.isProtected(selection.method.modifiers)) {
            if (!(selection.method.constructor && acceptExternalConsumerRisk)) {
                return "$operation refuses public method or protected method until external-consumer risk and hierarchy evidence are complete"
            }
        }
        if (selection.analysis.overrideRelations.any {
                it.overridingSymbolQualifiedName == selection.method.qualifiedName ||
                    it.overriddenSymbolQualifiedName == selection.method.qualifiedName
            }) return "$operation refuses @Override/implementer families until every hierarchy declaration is selected"
        val methodName = selection.method.qualifiedName.substringAfter('#').substringBefore('(')
        val scoped = scopedFiles(snapshot, ownerName, methodName, selection.file.path)
        if (!allowFunctionalReferences && selection.method.constructor && scoped.any { it.content.contains("::new") }) {
            return "$operation refuses constructor references until functional signatures are updated"
        }
        if (!allowFunctionalReferences && !selection.method.constructor && firstMethodReference(scoped, methodName) != null) {
            return "$operation refuses Method reference targets until functional signatures are updated"
        }
        firstStringLiteralContaining(scoped, methodName)?.let { location ->
            return "$operation refuses String literal method-name risk at $location"
        }
        val parameterList = sourceText(selection.file.content, selection.method.parameterListRange)
        if (parameterList.contains("//") || parameterList.contains("/*")) {
            return "$operation refuses comments inside the bounded parameter list"
        }
        return null
    }

    private fun analyzeStaged(snapshot: ProjectSnapshot): JdtJavaSemanticAnalysisResult {
        val temporaryRoot = Files.createTempDirectory("refactorkit-jdt-staged-")
        try {
            snapshot.files.forEach { file ->
                require(!file.path.isAbsolute && !file.path.normalize().startsWith("..")) {
                    "staged JDT source path must remain workspace-relative: ${file.path}"
                }
                val target = temporaryRoot.resolve(file.path).normalize()
                require(target.startsWith(temporaryRoot)) { "staged JDT source escapes disposable root" }
                Files.createDirectories(target.parent)
                Files.writeString(target, file.content, Charsets.UTF_8)
            }
            return JdtJavaSemanticAnalyzer().analyze(
                snapshot.copy(workspace = snapshot.workspace.copy(root = temporaryRoot)),
            )
        } finally {
            if (Files.exists(temporaryRoot)) {
                Files.walk(temporaryRoot).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        }
    }

    private fun stagedSnapshot(snapshot: ProjectSnapshot, fileEdits: List<FileEdit>): ProjectSnapshot {
        val edits = fileEdits.filterIsInstance<FileEdit.Modify>().associateBy { it.path }
        return snapshot.copy(files = snapshot.files.map { file ->
            val edit = edits[file.path]
            if (edit == null) file else file.copy(content = TextEdits.apply(file.content, edit.textEdits))
        })
    }

    private fun invocationLocationIdentity(invocation: JdtJavaSemanticInvocation): String =
        "${invocation.path}|${invocation.nameRange.start.line}:${invocation.nameRange.start.character}|" +
            "${invocation.nameRange.end.line}:${invocation.nameRange.end.character}"

    private fun methodParameterTypes(method: JdtJavaSemanticMethod): List<String> {
        val signature = method.signature
        val open = signature.indexOf('(')
        val close = signature.lastIndexOf(')')
        if (open < 0 || close < open) return emptyList()
        return splitTopLevelCommas(signature.substring(open + 1, close)).map(String::trim).filter(String::isNotEmpty)
    }

    private fun sourceText(content: String, range: org.refactorkit.core.SourceRange): String = content.substring(
        TextEdits.offsetOf(content, range.start),
        TextEdits.offsetOf(content, range.end),
    )

    private fun introducedJdtWarningCount(
        before: JdtJavaSemanticAnalysisResult,
        staged: JdtJavaSemanticAnalysisResult,
    ): Int {
        val baseline = before.warnings.groupingBy(::jdtWarningIdentity).eachCount()
        return staged.warnings.groupingBy(::jdtWarningIdentity).eachCount().entries.sumOf { (identity, count) ->
            (count - baseline.getOrDefault(identity, 0)).coerceAtLeast(0)
        }
    }

    private var lastRefusal: PatchPlan? = null

    private data class ResolvedMethod(
        val ownerFqn: String,
        val methodName: String,
        val owner: Symbol,
        val file: org.refactorkit.core.SourceFile,
        val method: MethodDecl,
    )

    private fun resolveSingleMethod(snapshot: ProjectSnapshot, symbolFqnWithMethod: String, operation: String): ResolvedMethod? {
        lastRefusal = null
        val parsed = parseMemberSymbol(symbolFqnWithMethod)
            ?: return refuseResolve(snapshot, operation, "Symbol must be in the form <FQN>#<method> — got: $symbolFqnWithMethod")
        val (ownerFqn, methodName) = parsed

        val index = adapter.buildSymbols(snapshot)
        val owner = index.symbols.find { it.id.value == ownerFqn && it.kind in TYPE_KINDS }
            ?: return refuseResolve(snapshot, operation, "Owner type not found: $ownerFqn")
        val file = snapshot.files.find { it.path == owner.location.path }
            ?: return refuseResolve(snapshot, operation, "Declaration file not found: ${owner.location.path}")

        val methods = findMethodDeclarations(file.content, methodName)
        if (methods.isEmpty()) return refuseResolve(snapshot, operation, "Method '$methodName' not found in $ownerFqn")
        if (methods.size > 1) return refuseResolve(snapshot, operation, "Method '$methodName' is overloaded or ambiguous in $ownerFqn; overload-aware change signature is not supported yet")

        return ResolvedMethod(ownerFqn, methodName, owner, file, methods.single())
    }

    private fun refuseResolve(snapshot: ProjectSnapshot, operation: String, reason: String): Nothing? {
        lastRefusal = refused(snapshot, operation, reason)
        return null
    }

    private data class MethodDecl(
        val nameStart: Int,
        val paramsStart: Int,
        val paramsEnd: Int,
        val bodyStart: Int,
        val bodyEnd: Int,
    )

    private data class MethodInvocation(
        val nameStart: Int,
        val argsStart: Int,
        val argsEnd: Int,
    )

    private data class ChangeSignatureRisk(
        val riskLevel: RiskLevel,
        val warnings: List<String>,
    )

    private data class ParameterDecl(
        val name: String,
        val text: String,
    )

    private fun parseParameters(content: String, start: Int, end: Int): List<ParameterDecl> =
        splitTopLevelCommas(content.substring(start, end))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { segment ->
                val name = Regex("""([A-Za-z_$][\w$]*)\s*$""").find(segment)?.groupValues?.get(1)
                if (name == null) null else ParameterDecl(name, segment)
            }

    private fun scopedFiles(
        snapshot: ProjectSnapshot,
        ownerFqn: String,
        methodName: String,
        declarationPath: Path,
    ): List<org.refactorkit.core.SourceFile> {
        val ownerPkg = JavaPackageUtil.packageOf(ownerFqn)
        val ownerSimple = JavaPackageUtil.simpleName(ownerFqn)
        val ownerPkgStar = "import ${ownerPkg}.*;"
        val staticImport = "import static $ownerFqn.$methodName;"
        val staticStarImport = "import static $ownerFqn.*;"
        return snapshot.files.filter { sourceFile ->
            sourceFile.languageId == "java" && (
                sourceFile.path == declarationPath ||
                    sourceFile.content.contains("import $ownerFqn;") ||
                    (ownerPkg.isNotEmpty() && sourceFile.content.contains(ownerPkgStar)) ||
                    sourceFile.content.contains(staticImport) ||
                    sourceFile.content.contains(staticStarImport) ||
                    sourceFile.content.contains(ownerFqn) ||
                    sourceFile.content.contains(ownerSimple)
                )
        }
    }

    private fun firstMethodReference(files: List<org.refactorkit.core.SourceFile>, methodName: String): String? {
        for (file in files) {
            val offset = JavaLexer.findOccurrences(file.content, methodName)
                .firstOrNull { isMethodReferenceAt(file.content, it.first) }
                ?: continue
            val line = TextEdits.positionForOffset(file.content, offset.first).line + 1
            return "${file.path}:$line"
        }
        return null
    }

    private fun isMethodReferenceAt(content: String, nameStart: Int): Boolean {
        val colon2 = previousNonWhitespace(content, nameStart - 1) ?: return false
        val colon1 = previousNonWhitespace(content, colon2 - 1) ?: return false
        return content.getOrNull(colon2) == ':' && content.getOrNull(colon1) == ':'
    }

    private fun blockingSignatureDeclarationRisk(
        declarationFile: org.refactorkit.core.SourceFile,
        method: MethodDecl,
        owner: Symbol,
        operation: String,
    ): String? {
        if (owner.kind == Symbol.Kind.INTERFACE) {
            return "Cannot $operation method '${owner.id.value}' in an interface; implementer updates require compiler-backed hierarchy analysis."
        }
        if (hasOverrideAnnotation(declarationFile.content, method)) {
            return "Cannot $operation an @Override method in ${owner.id.value}; override/interface hierarchy updates require compiler-backed analysis."
        }
        val visibility = methodVisibility(declarationFile.content, method)
        if (visibility == "public" || visibility == "protected") {
            return "Cannot $operation $visibility method ${owner.id.value}; external callers outside this workspace require compiler-backed analysis."
        }
        return null
    }

    private fun hasOverrideAnnotation(content: String, method: MethodDecl): Boolean {
        val prefixStart = content.lastIndexOf('\n', method.nameStart).let { lineStart ->
            var line = lineStart
            var count = 0
            while (line > 0 && count < 6) {
                line = content.lastIndexOf('\n', line - 1)
                count++
                if (line < 0) return@let 0
            }
            line + 1
        }
        val prefix = content.substring(prefixStart, method.nameStart)
        return Regex("""@(?:[\w.]+\.)?Override\b""").containsMatchIn(prefix)
    }

    private fun diagnosticsAfter(snapshot: ProjectSnapshot, fileEdits: List<FileEdit>): List<org.refactorkit.core.Diagnostic> {
        val modifiedByPath = fileEdits.filterIsInstance<FileEdit.Modify>().associateBy { it.path }
        if (modifiedByPath.isEmpty()) return emptyList()
        val files = snapshot.files.map { file ->
            val edit = modifiedByPath[file.path]
            if (edit == null) file else file.copy(content = TextEdits.apply(file.content, edit.textEdits))
        }
        val previewSnapshot = snapshot.copy(files = files)
        return adapter.diagnostics(previewSnapshot)
    }

    private fun blockingChangeSignatureRisk(
        declarationFile: org.refactorkit.core.SourceFile,
        scopedFiles: List<org.refactorkit.core.SourceFile>,
        methodName: String,
    ): String? {
        JavaGeneratedSourcePolicy.reason(declarationFile)?.let { reason ->
            return "Declaration file ${declarationFile.path} is generated code ($reason); change-signature refuses generated declarations."
        }
        firstStringLiteralContaining(scopedFiles, methodName)?.let { location ->
            return "String literal containing method name '$methodName' found at $location. This may be reflection/framework configuration; change-signature refuses until reviewed."
        }
        return null
    }

    private fun assessChangeSignatureRisk(
        declarationFile: org.refactorkit.core.SourceFile,
        method: MethodDecl,
        ownerFqn: String,
        operation: String,
    ): ChangeSignatureRisk {
        val warnings = mutableListOf<String>()
        var risk = RiskLevel.MEDIUM

        val visibility = methodVisibility(declarationFile.content, method)
        if (visibility == "public" || visibility == "protected") {
            risk = RiskLevel.HIGH
            warnings += "${visibility.replaceFirstChar { it.uppercaseChar() }} method $ownerFqn may have external callers outside this workspace."
        }

        val frameworkAssessment = JavaFrameworkDetector.assess(declarationFile)
        if (frameworkAssessment.hasFindings) {
            risk = RiskLevel.HIGH
            warnings += frameworkAssessment.warnings("changeSignature.$operation")
        }

        return ChangeSignatureRisk(risk, warnings)
    }

    private fun methodVisibility(content: String, method: MethodDecl): String {
        val headerStart = content.lastIndexOf('\n', method.nameStart).let { if (it < 0) 0 else it + 1 }
        val headerPrefix = content.substring(headerStart, method.nameStart)
        return when {
            Regex("""\bpublic\b""").containsMatchIn(headerPrefix) -> "public"
            Regex("""\bprotected\b""").containsMatchIn(headerPrefix) -> "protected"
            Regex("""\bprivate\b""").containsMatchIn(headerPrefix) -> "private"
            else -> "package-private"
        }
    }

    private fun isLikelyTargetInvocation(
        file: org.refactorkit.core.SourceFile,
        invocation: MethodInvocation,
        declarationPath: Path,
        ownerFqn: String,
        methodName: String,
    ): Boolean {
        val content = file.content
        val before = previousNonWhitespace(content, invocation.nameStart - 1)
        val staticImported = content.contains("import static $ownerFqn.$methodName;") || content.contains("import static $ownerFqn.*;")
        if (before == null || content.getOrNull(before) != '.') {
            return file.path == declarationPath || staticImported
        }

        val qualifier = readQualifiedTokenBefore(content, before - 1) ?: return false
        val ownerSimple = JavaPackageUtil.simpleName(ownerFqn)
        if (qualifier == ownerFqn || qualifier == ownerSimple) return true
        if (file.path == declarationPath && (qualifier == "this" || qualifier == "super")) return true
        return qualifier in likelyOwnerVariables(content, ownerFqn)
    }

    private fun likelyOwnerVariables(content: String, ownerFqn: String): Set<String> {
        val ownerSimple = Regex.escape(JavaPackageUtil.simpleName(ownerFqn))
        val ownerQualified = Regex.escape(ownerFqn)
        val typePattern = "(?:$ownerQualified|$ownerSimple)(?:\\s*<[^;=(){}]+>)?(?:\\s*\\[\\s*])?"
        val regex = Regex("""(?:^|[^A-Za-z0-9_$])(?:final\s+)?$typePattern\s+([A-Za-z_$][\w$]*)\b""")
        return regex.findAll(content).mapNotNull { match ->
            val name = match.groupValues[1]
            val after = nextNonWhitespace(content, match.range.last + 1)
            if (after != null && content.getOrNull(after) == '(') null else name
        }.toSet()
    }

    private fun readQualifiedTokenBefore(content: String, endInclusive: Int): String? {
        var end = endInclusive
        while (end >= 0 && content[end].isWhitespace()) end--
        var start = end
        while (start >= 0 && (JavaLexer.isIdentChar(content[start]) || content[start] == '.')) start--
        if (start == end) return null
        return content.substring(start + 1, end + 1).takeIf { it.isNotBlank() }
    }

    private fun firstStringLiteralContaining(files: List<org.refactorkit.core.SourceFile>, needle: String): String? {
        for (file in files) {
            val offset = firstStringLiteralContaining(file.content, needle) ?: continue
            val line = TextEdits.positionForOffset(file.content, offset).line + 1
            return "${file.path}:$line"
        }
        return null
    }

    private fun firstStringLiteralContaining(content: String, needle: String): Int? {
        var i = 0
        while (i < content.length) {
            when {
                content[i] == '/' && content.getOrNull(i + 1) == '/' -> i = content.indexOf('\n', i).takeIf { it >= 0 } ?: content.length
                content[i] == '/' && content.getOrNull(i + 1) == '*' -> i = content.indexOf("*/", i + 2).takeIf { it >= 0 }?.plus(2) ?: content.length
                content[i] == '\'' -> i = skipChar(content, i) + 1
                content[i] == '"' -> {
                    val start = i
                    val end = skipString(content, i).coerceAtMost(content.length - 1)
                    if (content.substring(start, end + 1).contains(needle)) return start
                    i = end + 1
                }
                else -> i++
            }
        }
        return null
    }

    private fun previousNonWhitespace(content: String, start: Int): Int? {
        var i = start
        while (i >= 0) {
            if (!content[i].isWhitespace()) return i
            i--
        }
        return null
    }

    private fun findMethodDeclarations(content: String, methodName: String): List<MethodDecl> {
        val results = mutableListOf<MethodDecl>()
        val nameRegex = Regex("""\b${Regex.escape(methodName)}\s*\(""")
        for (match in nameRegex.findAll(content)) {
            val nameStart = match.range.first
            if (nameStart > 0 && content[nameStart - 1] == '.') continue // call site
            val beforeLine = content.substring(content.lastIndexOf('\n', nameStart).let { if (it < 0) 0 else it + 1 }, nameStart)
            if (Regex("""\b(if|for|while|switch|catch|new)\s*\(?\s*$""").containsMatchIn(beforeLine)) continue

            val paramsStart = content.indexOf('(', nameStart)
            val paramsEnd = findMatching(content, paramsStart, '(', ')') ?: continue
            val bodyStart = findMethodBodyStart(content, paramsEnd) ?: continue
            val bodyEnd = findMatching(content, bodyStart, '{', '}') ?: continue
            results += MethodDecl(nameStart, paramsStart, paramsEnd, bodyStart, bodyEnd)
        }
        return results.distinctBy { it.nameStart }
    }

    private fun findMethodInvocations(content: String, methodName: String): List<MethodInvocation> {
        val results = mutableListOf<MethodInvocation>()
        for (range in JavaLexer.findOccurrences(content, methodName)) {
            val afterName = nextNonWhitespace(content, range.last + 1) ?: continue
            if (content.getOrNull(afterName) != '(') continue
            val argsEnd = findMatching(content, afterName, '(', ')') ?: continue
            results += MethodInvocation(range.first, afterName, argsEnd)
        }
        return results.distinctBy { it.nameStart }
    }

    private fun findMethodBodyStart(content: String, paramsEnd: Int): Int? {
        var i = paramsEnd + 1
        while (i < content.length) {
            when (content[i]) {
                '{' -> return i
                ';' -> return null
                '\n', '\r', '\t', ' ' -> i++
                else -> {
                    // Skip throws clause / annotations between parameter list and body.
                    i++
                }
            }
        }
        return null
    }

    private fun findParameterNameRange(content: String, start: Int, end: Int, paramName: String): IntRange? {
        val params = content.substring(start, end)
        val segments = splitTopLevelCommas(params)
        var offset = start
        for (segment in segments) {
            val trimmed = segment.trim()
            if (trimmed.isNotBlank()) {
                val nameMatch = Regex("""([A-Za-z_$][\w$]*)\s*$""").find(trimmed)
                if (nameMatch?.groupValues?.get(1) == paramName) {
                    val inSegment = segment.lastIndexOf(paramName)
                    val abs = offset + inSegment
                    return abs until abs + paramName.length
                }
            }
            offset += segment.length + 1
        }
        return null
    }

    private fun splitTopLevelCommas(params: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = 0
        var i = 0
        while (i < params.length) {
            when (params[i]) {
                '"' -> i = skipString(params, i)
                '\'' -> i = skipChar(params, i)
                '<', '(', '[', '{' -> depth++
                '>', ')', ']', '}' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    result += params.substring(start, i)
                    start = i + 1
                }
            }
            i++
        }
        result += params.substring(start)
        return result
    }

    private fun findMatching(content: String, openOffset: Int, open: Char, close: Char): Int? {
        if (openOffset !in content.indices || content[openOffset] != open) return null
        var depth = 0
        var i = openOffset
        while (i < content.length) {
            val c = content[i]
            when {
                c == '/' && content.getOrNull(i + 1) == '/' -> i = content.indexOf('\n', i).takeIf { it >= 0 } ?: content.length
                c == '/' && content.getOrNull(i + 1) == '*' -> i = content.indexOf("*/", i + 2).takeIf { it >= 0 }?.plus(1) ?: content.length
                c == '"' -> i = skipString(content, i)
                c == '\'' -> i = skipChar(content, i)
                c == open -> depth++
                c == close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

    private fun nextNonWhitespace(content: String, start: Int): Int? {
        var i = start
        while (i < content.length) {
            if (!content[i].isWhitespace()) return i
            i++
        }
        return null
    }

    private fun skipString(content: String, quote: Int): Int {
        // text block: """
        if (quote + 2 < content.length && content[quote + 1] == '"' && content[quote + 2] == '"') {
            var i = quote + 3
            while (i + 2 < content.length) {
                if (content[i] == '"' && content[i + 1] == '"' && content[i + 2] == '"') return i + 2
                i++
            }
            return content.length
        }
        var i = quote + 1
        while (i < content.length && content[i] != '\n') {
            if (content[i] == '\\') i += 2
            else if (content[i] == '"') return i
            else i++
        }
        return i
    }

    private fun skipChar(content: String, quote: Int): Int {
        var i = quote + 1
        while (i < content.length && content[i] != '\n') {
            if (content[i] == '\\') i += 2
            else if (content[i] == '\'') return i
            else i++
        }
        return i
    }

    private fun parseMemberSymbol(symbol: String): Pair<String, String>? {
        val hash = symbol.indexOf('#')
        if (hash < 0) return null
        val selector = symbol.substring(hash + 1)
        return symbol.substring(0, hash) to selector.substringBefore('(')
    }

    private fun hasKotlinSources(snapshot: ProjectSnapshot): Boolean =
        snapshot.files.any { it.languageId == "kotlin" || it.path.toString().endsWith(".kt") }

    private fun mixedJvmSignatureRefusal(snapshot: ProjectSnapshot, operation: String): PatchPlan =
        refused(snapshot, operation, "Mixed Java/Kotlin change signature requires shared JVM caller identity and is not authorized by JDT-only evidence")

    private fun refused(snapshot: ProjectSnapshot, operation: String, reason: String, code: String? = null) = PatchPlan(
        operation = operation,
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = reason,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        warnings = listOf(reason),
        riskLevel = RiskLevel.HIGH,
        refusalCode = code,
    )

    private fun jdtWarningIdentity(warning: JdtJavaSemanticWarning): String = listOf(
        warning.path.normalize().toString().replace('\\', '/'),
        warning.problemId.toString(),
        warning.category.name,
        warning.sourceRange.start.line.toString(),
        warning.sourceRange.start.character.toString(),
        warning.sourceRange.end.line.toString(),
        warning.sourceRange.end.character.toString(),
        warning.message,
    ).joinToString("\u0000")

    private fun dedupeAndSort(edits: List<TextEdit>): List<TextEdit> = edits
        .distinctBy { "${it.range.start.line}:${it.range.start.character}:${it.range.end.line}:${it.range.end.character}:${it.newText}" }
        .sortedWith(compareBy({ it.range.start.line }, { it.range.start.character }, { it.range.end.line }, { it.range.end.character }))

    private fun isSupportedParameterType(type: String): Boolean {
        val trimmed = type.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it == ';' || it == '{' || it == '}' || it == '(' || it == ')' || it == '\n' || it == '\r' }) return false
        return trimmed.any { it.isLetter() } && trimmed.all { it.isLetterOrDigit() || it.isWhitespace() || it in "_$.<>?[],@&" }
    }

    private fun isSafeDefaultExpression(expression: String): Boolean {
        val trimmed = expression.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it == ';' || it == '\n' || it == '\r' }) return false
        return balanced(trimmed) && !hasTopLevelComma(trimmed)
    }

    private fun balanced(text: String): Boolean {
        val stack = ArrayDeque<Char>()
        var i = 0
        while (i < text.length) {
            when (val c = text[i]) {
                '"' -> i = skipString(text, i)
                '\'' -> i = skipChar(text, i)
                '(', '[', '{' -> stack.addLast(c)
                ')' -> if (stack.removeLastOrNull() != '(') return false
                ']' -> if (stack.removeLastOrNull() != '[') return false
                '}' -> if (stack.removeLastOrNull() != '{') return false
            }
            i++
        }
        return stack.isEmpty()
    }

    private fun hasTopLevelComma(text: String): Boolean {
        var depth = 0
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '"' -> i = skipString(text, i)
                '\'' -> i = skipChar(text, i)
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (depth > 0) depth--
                ',' -> if (depth == 0) return true
            }
            i++
        }
        return false
    }

    private fun isValidJavaIdentifier(name: String): Boolean {
        if (name.isEmpty()) return false
        if (!name[0].isLetter() && name[0] != '_' && name[0] != '$') return false
        return name.all { JavaLexer.isIdentChar(it) } && name !in JAVA_KEYWORDS
    }

    companion object {
        private const val FUNCTIONAL_REFERENCE_UNSUPPORTED = "java.changeSignature.functionalReferenceUnsupported"
        private val TYPE_KINDS = setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM, Symbol.Kind.RECORD, Symbol.Kind.ANNOTATION)
        private val JAVA_KEYWORDS = setOf(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp", "super",
            "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void", "volatile", "while",
            "true", "false", "null", "var", "yield", "record", "sealed", "permits", "non-sealed",
        )
    }
}

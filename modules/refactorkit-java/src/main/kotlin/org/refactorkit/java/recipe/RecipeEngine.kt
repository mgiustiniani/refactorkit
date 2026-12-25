package org.refactorkit.java.recipe

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.PlanReferenceCompleteness
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaBoundContextResolution
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaContextPreview
import org.refactorkit.java.JavaCreateMavenModulePlanner
import org.refactorkit.java.JavaExtractMethodPreview
import org.refactorkit.java.JavaGeneratedSourcePolicy
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaMoveAcrossMavenModulesPlanner
import org.refactorkit.java.JavaMoveClassLexicalFallbackReviewEnvelope
import org.refactorkit.java.JavaMoveClassOperationDispatcher
import org.refactorkit.java.JavaMoveClassOperationOutcome
import org.refactorkit.java.JavaMoveClassPromotionAttemptMetadata
import org.refactorkit.java.JavaMovePackagePlanner
import org.refactorkit.java.JavaOrganizeImportsPlanner
import org.refactorkit.java.JavaProjectApplyDiagnostics
import org.refactorkit.java.JavaProjectContextRequest
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.java.JavaRenameMavenModulePlanner
import java.nio.file.Path
import java.nio.file.Paths

sealed interface RecipeResult {
    val stepPlans: List<StepResult>
    val recipePlan: PatchPlan?

    data class Preview(
        override val stepPlans: List<StepResult>,
        override val recipePlan: PatchPlan,
        val summary: String,
    ) : RecipeResult

    data class Applied(
        override val stepPlans: List<StepResult>,
        override val recipePlan: PatchPlan,
        val transactionIds: List<String>,
        val summary: String,
    ) : RecipeResult

    data class Failed(
        override val stepPlans: List<StepResult>,
        val reason: String,
        override val recipePlan: PatchPlan? = null,
    ) : RecipeResult

    class NonManaged(
        stepPlans: List<StepResult>,
        val envelope: JavaMoveClassLexicalFallbackReviewEnvelope,
    ) : RecipeResult {
        override val stepPlans: List<StepResult> =
            java.util.Collections.unmodifiableList(ArrayList(stepPlans))
        override val recipePlan: PatchPlan? = null

        init {
            require(this.stepPlans.all { it.plan == null }) {
                "non-managed recipe results cannot carry step plans"
            }
        }
    }
}

data class DiagnosticDelta(
    val baselineErrors: Int,
    val stagedErrors: Int,
    val introducedErrors: Int,
    val resolvedErrors: Int,
    val unchangedErrors: Int,
)

data class StepResult(
    val stepType: String,
    val plan: PatchPlan?,
    val diagnostics: List<Diagnostic> = emptyList(),
    val message: String = "",
    val diagnosticDelta: DiagnosticDelta? = null,
)

/**
 * Executes a [RecipeDefinition] against a Java project.
 *
 * Supports dry-run (preview-only) and apply mode. Every step is evaluated
 * against one evolving in-memory snapshot. An operation with its own authority
 * keeps its exact plan and diagnostics gate when committed by [PatchEngine].
 */
class RecipeEngine(
    private val adapter: JavaLanguageAdapter = JavaLanguageAdapter(),
    private val scanner: JavaProjectScanner = JavaProjectScanner(),
    private val diagnosticsProvider: ((ProjectSnapshot) -> List<Diagnostic>)? = null,
) {
    private val javaAdapters = LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(adapter)))
    private data class RetainedMutation(val plan: PatchPlan, val diagnostics: DiagnosticsGate?)

    fun run(
        recipe: RecipeDefinition,
        params: Map<String, String>,
        workspaceRoot: Path,
        dryRun: Boolean = true,
        managedContext: ManagedRecipeContext? = null,
    ): RecipeResult = runRecipe(recipe, params, workspaceRoot, dryRun, managedContext, sdkHome = null)

    /** Run a recipe whose single package mutation needs an explicitly configured Java SDK. */
    fun runWithJavaSdk(
        recipe: RecipeDefinition,
        params: Map<String, String>,
        workspaceRoot: Path,
        sdkHome: Path,
        dryRun: Boolean = true,
    ): RecipeResult {
        if (!sdkHome.isAbsolute) return RecipeResult.Failed(emptyList(),
            "java.context.sdkRequired: Configure an absolute Java SDK path.")
        return runRecipe(recipe, params, workspaceRoot, dryRun, managedContext = null, sdkHome = sdkHome)
    }

    private fun runRecipe(
        recipe: RecipeDefinition,
        params: Map<String, String>,
        workspaceRoot: Path,
        dryRun: Boolean,
        managedContext: ManagedRecipeContext?,
        sdkHome: Path?,
    ): RecipeResult {
        validateRecipe(recipe)
        val resolvedParams = resolveParams(recipe, params)
        validateParams(recipe, resolvedParams)
        if (sdkHome != null) {
            if (recipe.language != "java") return RecipeResult.Failed(emptyList(),
                "recipe.languageMismatch: An explicit Java SDK requires a Java recipe.")
            val mutations = recipe.steps.filterNot { it.type in setOf("runDiagnostics", "summarizePatch") }
            if (mutations.singleOrNull()?.type != JavaMovePackagePlanner.OPERATION) {
                return RecipeResult.Failed(emptyList(),
                    "recipe.childAuthorityCompositionUnsupported: An SDK-bound recipe requires one movePackage mutation.")
            }
        }
        if (recipe.language in setOf("typescript", "javascript")) {
            val context = managedContext ?: return RecipeResult.Failed(emptyList(),
                "recipe.semanticContextRequired: Open the owning TypeScript semantic session before preview")
            if (context.snapshot.workspace.root.toAbsolutePath().normalize() != workspaceRoot.toAbsolutePath().normalize()) {
                return RecipeResult.Failed(emptyList(), "recipe.contextMismatch: Recipe and semantic workspace roots differ")
            }
            if (!dryRun) return RecipeResult.Failed(emptyList(),
                "recipe.retainedPlanApplyRequired: Apply the retained child plan through its owning semantic session and PatchEngine")
            return try {
                ManagedRecipePlanner().preview(recipe, resolvedParams, context)
            } catch (failure: Exception) {
                RecipeResult.Failed(emptyList(), "recipe.previewFailed: ${failure.message}")
            }
        }

        val scan = { scanner.scan(workspaceRoot) }
        val scanned = scan()
        val sdkRequest = sdkHome?.let { JavaProjectContextRequest(scanned.hash, it) }
        val sdkContext = sdkRequest?.let { request ->
            when (val acquired = JavaBoundContext.acquire(request, scan)) {
                is JavaBoundContextResolution.Available -> acquired.context
                is JavaBoundContextResolution.Refused -> return RecipeResult.Failed(emptyList(),
                    "${acquired.code}: ${acquired.message}")
            }
        }
        val evaluateDiagnostics = sdkContext?.diagnosticsGate()?.provider ?: ::diagnostics
        val initialSnapshot = sdkContext?.snapshot ?: scanned
        var stagedSnapshot = initialSnapshot
        val stepResults = mutableListOf<StepResult>()
        val touchedPaths = linkedSetOf<Path>()
        var retainedMutation: RetainedMutation? = null
        var stagedMutation = false

        for ((index, stepDef) in recipe.steps.withIndex()) {
            val step = stepDef.substitute(resolvedParams)
            if ((retainedMutation != null && step.type !in setOf("runDiagnostics", "summarizePatch")) ||
                (stagedMutation && JavaProjectApplyDiagnostics.ownsOperation("java.${step.type}"))
            ) {
                return authorityCompositionRefused(stepResults)
            }
            var sdkPreview: JavaContextPreview? = null
            val result = try {
                if (step.type == JavaMovePackagePlanner.OPERATION && sdkContext != null) {
                    val preview = previewSdkBoundPackageMove(step, sdkContext, scan)
                    sdkPreview = preview
                    StepResult(step.type, preview.plan, message = preview.plan.summary)
                } else if (step.type == "moveClass") {
                    val symbol = step.params["symbol"] ?: error("moveClass step requires 'symbol'")
                    val targetPackage = step.params["to"] ?: error("moveClass step requires 'to'")
                    when (val outcome = JavaMoveClassOperationDispatcher(adapter).preview(
                        stagedSnapshot,
                        symbol,
                        targetPackage,
                        promotionAttempt(step.params),
                    )) {
                        is JavaMoveClassOperationOutcome.Plan -> StepResult("moveClass", outcome.preview.plan)
                        is JavaMoveClassOperationOutcome.Guidance -> {
                            val completed = stepResults + StepResult(
                                "moveClass",
                                null,
                                message = outcome.guidance.resultType.name,
                            )
                            return RecipeResult.Failed(
                                completed,
                                "Step ${index + 1} 'moveClass' returned non-managed " +
                                    outcome.guidance.resultType.name,
                            )
                        }
                        is JavaMoveClassOperationOutcome.LexicalReview -> {
                            val completed = stepResults.map { it.copy(plan = null) } + StepResult(
                                "moveClass",
                                null,
                                message = outcome.envelope.resultType.name,
                            )
                            return RecipeResult.NonManaged(completed, outcome.envelope)
                        }
                    }
                } else {
                    executeStep(step, initialSnapshot, stagedSnapshot, touchedPaths, evaluateDiagnostics)
                }
            } catch (e: Exception) {
                if (sdkContext != null && e is JavaContextAuthorityException) {
                    return RecipeResult.Failed(stepResults, "${e.code}: ${e.message}")
                }
                return RecipeResult.Failed(stepResults, "Step ${index + 1} '${step.type}' failed: ${e.message}")
            }
            stepResults += result

            if (result.plan?.status == PatchStatus.REFUSED) {
                val code = sdkPreview?.plan?.refusalCode?.let { "$it: " }.orEmpty()
                return RecipeResult.Failed(
                    stepResults,
                    "Step ${index + 1} '${step.type}' refused: $code${result.plan.summary}",
                )
            }
            val plan = result.plan
            if (plan?.status == PatchStatus.PREVIEW && plan.workspaceEdit.edits.isNotEmpty()) {
                val ownedDiagnostics = sdkPreview?.diagnosticsGate ?: JavaProjectApplyDiagnostics.forPlan(plan) { candidate ->
                    JavaMoveAcrossMavenModulesPlanner(adapter).diagnostics(candidate)
                }
                val ownsAuthority = plan.authorityLease != null || ownedDiagnostics != null
                if (ownsAuthority && (stagedMutation || plan.snapshotHash != initialSnapshot.hash)) {
                    return authorityCompositionRefused(stepResults)
                }
                if (ownsAuthority) retainedMutation = RetainedMutation(plan, ownedDiagnostics)
                stagedMutation = true
                stagedSnapshot = try {
                    WorkspaceEditSimulator.apply(stagedSnapshot, plan.workspaceEdit)
                } catch (e: Exception) {
                    return RecipeResult.Failed(
                        stepResults,
                        "Step ${index + 1} '${step.type}' could not be staged: ${e.message}",
                    )
                }
                touchedPaths += plan.affectedFiles.map(Path::normalize)
            }
        }

        val recipePlan = retainedMutation?.plan ?: composeRecipePlan(recipe, initialSnapshot, stagedSnapshot, stepResults)
        val transactionCount = if (recipePlan.workspaceEdit.edits.isEmpty()) 0 else 1
        val summary = "Recipe '${recipe.name}' ${if (dryRun) "preview" else "applied"}: " +
            "${stepResults.size} step(s), ${recipePlan.affectedFiles.size} file(s) affected, " +
            "$transactionCount transaction(s)."

        if (dryRun) return RecipeResult.Preview(stepResults, recipePlan, summary)
        if (transactionCount == 0) return RecipeResult.Applied(stepResults, recipePlan, emptyList(), summary)
        val applySnapshot = if (sdkContext != null) {
            try {
                val verifiedRequest = requireNotNull(sdkRequest).copy(expectedContextHash = sdkContext.view.contextHash)
                JavaBoundContext.validateApply(recipePlan, verifiedRequest, scan)
            } catch (failure: JavaContextAuthorityException) {
                return RecipeResult.Failed(stepResults, "${failure.code}: ${failure.message}", recipePlan)
            }
            scan()
        } else initialSnapshot
        return when (val apply = PatchEngine(workspaceRoot).apply(
            recipePlan,
            applySnapshot,
            ApplyAuthorization.explicit("recipe-engine"),
            retainedMutation?.diagnostics ?: DiagnosticsGate.enabled("java-jdt", ::diagnostics),
        )) {
            is ApplyResult.Applied -> RecipeResult.Applied(
                stepResults,
                recipePlan,
                listOf(apply.transaction.id.value),
                summary,
            )
            is ApplyResult.Refused -> RecipeResult.Failed(
                stepResults,
                "Recipe-wide apply refused: ${apply.diagnostics.joinToString("; ") { it.message }}",
                recipePlan,
            )
        }
    }

    // ── step execution ────────────────────────────────────────────────────────

    private fun previewSdkBoundPackageMove(
        step: StepDef,
        context: JavaBoundContext,
        scan: () -> ProjectSnapshot,
    ): JavaContextPreview {
        context.admitOperation(step.type)
        val registry = LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(context.adapter)))
        val request = RefactoringRequest(
            operation = step.type,
            arguments = mapOf("fromPackage" to step.required("from"), "toPackage" to step.required("to")),
            snapshot = context.snapshot,
        )
        return context.attestPreview(registry.applyRefactoring("java", request), scan)
    }

    private fun executeStep(
        step: StepDef,
        initial: ProjectSnapshot,
        snap: ProjectSnapshot,
        touchedPaths: Set<Path>,
        evaluateDiagnostics: (ProjectSnapshot) -> List<Diagnostic>,
    ): StepResult {
        return when (step.type) {
            "renameClass", "renameMember" -> {
                val request = RefactoringRequest(
                    operation = step.type,
                    symbolId = SymbolId(step.required("symbol")),
                    arguments = mapOf("newName" to step.required("newName")),
                    snapshot = snap,
                )
                val plan = javaAdapters.previewRefactoringWithLexicalReview("java", request)
                StepResult(step.type, plan)
            }

            "movePackage" -> {
                val plan = registeredPreview(
                    snap, step.type, mapOf("fromPackage" to step.required("from"), "toPackage" to step.required("to")),
                )
                StepResult("movePackage", plan, message = plan.summary)
            }

            "organizeImports" -> {
                val fileArg = step.params["file"]
                val paths = if (fileArg != null) {
                    listOf(Paths.get(fileArg))
                } else {
                    val initialByPath = initial.files.associateBy { it.path.normalize() }
                    snap.files.filter { file ->
                        val original = initialByPath[file.path.normalize()]
                        file.languageId == "java" &&
                            file.path.normalize() in touchedPaths &&
                            JavaGeneratedSourcePolicy.reason(file) == null &&
                            (original == null || importSurface(original.content) != importSurface(file.content))
                    }.map { it.path }
                }
                // This selection comes from the staged recipe, including a valid empty selection.
                val request = RefactoringRequest(operation = step.type, snapshot = snap)
                val plan = javaAdapters.previewRefactoring("java", request) {
                    JavaOrganizeImportsPlanner().preview(snap, paths)
                }
                StepResult("organizeImports", plan)
            }

            "safeDelete" -> {
                val force = step.params["force"]?.toBoolean() ?: false
                val request = RefactoringRequest(
                    operation = step.type,
                    symbolId = SymbolId(step.required("symbol")),
                    arguments = mapOf("force" to force.toString()),
                    snapshot = snap,
                )
                val plan = javaAdapters.previewRefactoringWithLexicalReview("java", request)
                StepResult("safeDelete", plan)
            }

            "extractMethod" -> {
                val file = step.params["file"]?.let(Paths::get) ?: error("extractMethod step requires 'file'")
                val startLine = step.params["startLine"]?.toInt() ?: error("extractMethod step requires 'startLine'")
                val endLine = step.params["endLine"]?.toInt() ?: error("extractMethod step requires 'endLine'")
                val methodName = step.params["methodName"] ?: error("extractMethod step requires 'methodName'")
                val plan = JavaExtractMethodPreview.preview(javaAdapters, snap, file, startLine, endLine, methodName)
                StepResult("extractMethod", plan)
            }

            "changeSignature" -> StepResult(step.type, previewSignatureChange(step, snap))

            "formatFile" -> {
                val plan = registeredPreview(snap, step.type, mapOf("file" to step.required("file")))
                StepResult("formatFile", plan)
            }

            "moveSourceRoot" -> {
                val plan = registeredPreview(
                    snap, step.type, mapOf("from" to step.required("from"), "to" to step.required("to")),
                )
                StepResult("moveSourceRoot", plan)
            }

            "moveAcrossMavenModules" -> {
                val from = step.params["from"]?.let(Paths::get) ?: error("moveAcrossMavenModules step requires 'from'")
                val to = step.params["to"]?.let(Paths::get) ?: error("moveAcrossMavenModules step requires 'to'")
                val plan = JavaMoveAcrossMavenModulesPlanner(adapter).preview(snap, from, to, emptyList())
                StepResult("moveAcrossMavenModules", plan)
            }

            "importExternalClass" -> error(
                "importExternalClass step requires CLI integration (refactorkit-web-importer). " +
                "Use: refactorkit java import-class --target-package <pkg> (--stdin|--file <path>)"
            )

            "changeParameterType" -> {
                val plan = registeredPreview(
                    snap,
                    JavaAdapterRegistration.canonicalOperation(step.type),
                    parameterTypeArguments(step),
                    SymbolId(step.required("symbol")),
                )
                StepResult("changeParameterType", plan)
            }
            "createMavenModule" -> {
                val moduleName = step.params["moduleName"] ?: error("createMavenModule step requires 'moduleName'")
                val parentPom = step.params["parentPom"]?.let(Paths::get) ?: error("createMavenModule step requires 'parentPom'")
                val plan = JavaCreateMavenModulePlanner().preview(snap, moduleName, parentPom)
                StepResult("createMavenModule", plan)
            }
            "renameMavenModule" -> {
                val oldModuleDir = step.params["oldModuleDir"] ?: error("renameMavenModule step requires 'oldModuleDir'")
                val newModuleDir = step.params["newModuleDir"] ?: error("renameMavenModule step requires 'newModuleDir'")
                val newArtifactId = step.params["newArtifactId"]
                val plan = JavaRenameMavenModulePlanner().preview(snap, oldModuleDir, newModuleDir, newArtifactId)
                StepResult("renameMavenModule", plan)
            }

            "runDiagnostics" -> {
                val baseline = evaluateDiagnostics(initial)
                val staged = evaluateDiagnostics(snap)
                val delta = diagnosticDelta(baseline, staged)
                val strict = step.params["strict"]?.let { value ->
                    value.toBooleanStrictOrNull() ?: error("runDiagnostics 'strict' must be true or false")
                } ?: false
                val refuses = delta.introducedErrors > 0 || (strict && delta.stagedErrors > 0)
                val policy = if (strict) "strict" else "introduced-error"
                val message = "Diagnostics ($policy): baseline=${delta.baselineErrors}, " +
                    "staged=${delta.stagedErrors}, introduced=${delta.introducedErrors}, " +
                    "resolved=${delta.resolvedErrors}, unchanged=${delta.unchangedErrors}."
                if (refuses) {
                    val plan = refusedPlan("runDiagnostics", message, snap)
                    StepResult("runDiagnostics", plan, diagnostics = staged, message = message, diagnosticDelta = delta)
                } else {
                    StepResult("runDiagnostics", null, diagnostics = staged, message = message, diagnosticDelta = delta)
                }
            }

            "summarizePatch" -> StepResult("summarizePatch", null, message = "Summary step (no-op).")

            else -> error("Unknown recipe step type: '${step.type}'")
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private fun registeredPreview(
        snapshot: ProjectSnapshot,
        operation: String,
        arguments: Map<String, String>,
        symbolId: SymbolId? = null,
    ): PatchPlan = javaAdapters.applyRefactoring(
        "java", RefactoringRequest(operation = operation, symbolId = symbolId, arguments = arguments, snapshot = snapshot),
    )

    private fun previewSignatureChange(step: StepDef, snapshot: ProjectSnapshot): PatchPlan {
        val symbol = SymbolId(step.required("symbol"))
        val operation = step.required("operation")
        val (capability, arguments) = when (operation) {
            "rename-parameter" -> "changeSignature.renameParameter" to mapOf(
                "oldName" to step.required("name"), "newName" to step.required("newName"),
            )
            "add-parameter" -> "changeSignature.addParameter" to
                (parameterTypeArguments(step) + ("default" to step.required("default")))
            "change-parameter-type" -> "changeSignature.changeParameterType" to parameterTypeArguments(step)
            "remove-parameter" -> "changeSignature.removeParameter" to mapOf("name" to step.required("name"))
            "reorder-parameters" -> "changeSignature.reorderParameters" to mapOf("order" to step.required("order"))
            else -> error("Unknown changeSignature operation: '$operation'")
        }
        return registeredPreview(snapshot, capability, arguments, symbol)
    }

    private fun parameterTypeArguments(step: StepDef): Map<String, String> = mapOf(
        "name" to step.required("name"),
        "type" to (step.params["type"] ?: step.required("parameterType")),
    )

    private fun StepDef.required(parameter: String): String =
        params[parameter] ?: error("$type step requires '$parameter'")

    private fun authorityCompositionRefused(steps: List<StepResult>) = RecipeResult.Failed(
        steps.map { step ->
            step.copy(plan = null, message = step.message.ifBlank { step.plan?.summary.orEmpty() })
        },
        "recipe.childAuthorityCompositionUnsupported: An authority-owning mutation requires the original snapshot and no other mutation.",
    )

    private fun importSurface(content: String): List<String> =
        content.lineSequence()
            .map(String::trim)
            .filter { it.startsWith("package ") || it.startsWith("import ") }
            .toList()

    private fun promotionAttempt(params: Map<String, String>): JavaMoveClassPromotionAttemptMetadata =
        JavaMoveClassPromotionAttemptMetadata.fromRaw(
            approval = params["approval"],
            warningAcknowledgement = params["warningAcknowledgement"],
            confidence = params["confidence"],
            force = params["force"],
        )

    private fun diagnostics(snapshot: ProjectSnapshot): List<Diagnostic> =
        diagnosticsProvider?.invoke(snapshot) ?: adapter.diagnostics(snapshot)

    private fun diagnosticDelta(
        baselineDiagnostics: List<Diagnostic>,
        stagedDiagnostics: List<Diagnostic>,
    ): DiagnosticDelta {
        fun counts(diagnostics: List<Diagnostic>) = diagnostics
            .filter { it.severity == Diagnostic.Severity.ERROR }
            .groupingBy(::diagnosticIdentity)
            .eachCount()
        val baseline = counts(baselineDiagnostics)
        val staged = counts(stagedDiagnostics)
        val identities = baseline.keys + staged.keys
        val unchanged = identities.sumOf { minOf(baseline[it] ?: 0, staged[it] ?: 0) }
        return DiagnosticDelta(
            baselineErrors = baseline.values.sum(),
            stagedErrors = staged.values.sum(),
            introducedErrors = identities.sumOf { maxOf(0, (staged[it] ?: 0) - (baseline[it] ?: 0)) },
            resolvedErrors = identities.sumOf { maxOf(0, (baseline[it] ?: 0) - (staged[it] ?: 0)) },
            unchangedErrors = unchanged,
        )
    }

    private fun diagnosticIdentity(diagnostic: Diagnostic): String {
        val location = diagnostic.location
        return listOf(
            diagnostic.severity.name,
            diagnostic.code.orEmpty(),
            diagnostic.evidence?.name.orEmpty(),
            diagnostic.category?.name.orEmpty(),
            diagnostic.locationPrecision.name,
            location?.path?.normalize()?.toString()?.replace('\\', '/').orEmpty(),
            location?.range?.start?.line?.toString().orEmpty(),
            location?.range?.start?.character?.toString().orEmpty(),
            location?.range?.end?.line?.toString().orEmpty(),
            location?.range?.end?.character?.toString().orEmpty(),
            diagnostic.message,
        ).joinToString("\u0000")
    }

    private fun composeRecipePlan(
        recipe: RecipeDefinition,
        initial: ProjectSnapshot,
        staged: ProjectSnapshot,
        steps: List<StepResult>,
    ): PatchPlan {
        val plans = steps.mapNotNull(StepResult::plan)
        val mutations = plans.filter { it.workspaceEdit.edits.isNotEmpty() }
        val workspaceEdit = workspaceDelta(initial, staged, plans.flatMap { it.workspaceEdit.edits })
        return PatchPlan(
            operation = "recipe:${recipe.id}",
            snapshotHash = initial.hash,
            confidence = plans.minOfOrNull(PatchPlan::confidence) ?: 1.0,
            requiresUserApproval = plans.any(PatchPlan::requiresUserApproval),
            summary = "Execute recipe '${recipe.name}' as one staged transaction.",
            affectedFiles = workspaceEdit.affectedFiles(),
            workspaceEdit = workspaceEdit,
            diagnosticsBefore = plans.flatMap(PatchPlan::diagnosticsBefore),
            diagnosticsAfterPreview = plans.flatMap(PatchPlan::diagnosticsAfterPreview),
            warnings = plans.flatMap(PatchPlan::warnings).distinct(),
            riskLevel = plans.map(PatchPlan::riskLevel).maxByOrNull { it.ordinal }
                ?: org.refactorkit.core.RiskLevel.LOW,
            evidence = if (mutations.any { it.evidence == RefactoringEvidence.LEXICAL_FALLBACK }) {
                RefactoringEvidence.LEXICAL_FALLBACK
            } else {
                plans.maxByOrNull { it.evidence.ordinal }?.evidence ?: RefactoringEvidence.STRUCTURAL
            },
            managedWriteEligible = mutations.all { plan ->
                plan.managedWriteEligible && plan.referenceAnalysis?.let {
                    it.completeProject && it.completeness == PlanReferenceCompleteness.COMPLETE
                } != false
            },
        )
    }

    private fun workspaceDelta(
        initial: ProjectSnapshot,
        staged: ProjectSnapshot,
        stagedEdits: List<FileEdit>,
    ): WorkspaceEdit {
        val initialFiles = initial.trackedFiles.associateBy { it.path.normalize() }
        val stagedFiles = staged.trackedFiles.associateBy { it.path.normalize() }
        val currentOrigins = initialFiles.keys.associateWith { it }.toMutableMap()
        stagedEdits.forEach { edit ->
            val path = edit.path.normalize()
            when (edit) {
                is FileEdit.Create -> if (!edit.overwrite) currentOrigins.remove(path)
                is FileEdit.Delete -> currentOrigins.remove(path)
                is FileEdit.Rename -> currentOrigins.remove(path)?.let { origin ->
                    currentOrigins[edit.newPath.normalize()] = origin
                }
                is FileEdit.Modify -> Unit
            }
        }
        val renamed = currentOrigins.entries
            .filter { (current, origin) -> current != origin && current in stagedFiles && origin in initialFiles }
            .associate { (current, origin) -> origin to current }
        val survivingOrigins = currentOrigins.values.toSet()
        val deleted: List<FileEdit> = (initialFiles.keys - survivingOrigins)
            .sortedBy(Path::toString)
            .map { path -> FileEdit.Delete(path) }
        val renames: List<FileEdit> = renamed.entries.sortedBy { it.key.toString() }
            .map { (origin, target) -> FileEdit.Rename(origin, target) }
        val created: List<FileEdit> = (stagedFiles.keys - currentOrigins.keys)
            .sortedBy(Path::toString)
            .map { path -> FileEdit.Create(path, stagedFiles.getValue(path).content) }
        val commonModified: List<FileEdit> = currentOrigins.entries
            .filter { (current, origin) -> current == origin && current in stagedFiles }
            .sortedBy { it.key.toString() }
            .mapNotNull { (path, _) ->
                fullFileReplacement(path, initialFiles.getValue(path).content, stagedFiles.getValue(path).content)
            }
        val renamedModified: List<FileEdit> = renamed.entries.sortedBy { it.value.toString() }
            .mapNotNull { (origin, target) ->
                fullFileReplacement(target, initialFiles.getValue(origin).content, stagedFiles.getValue(target).content)
            }
        return WorkspaceEdit(deleted + renames + created + commonModified + renamedModified)
    }

    private fun fullFileReplacement(path: Path, before: String, after: String): FileEdit.Modify? =
        if (before == after) null else FileEdit.Modify(
            path,
            listOf(TextEdit(
                SourceRange(SourcePosition(0, 0), TextEdits.positionForOffset(before, before.length)),
                after,
            )),
        )

    private fun refusedPlan(operation: String, reason: String, snap: ProjectSnapshot) = PatchPlan(
        operation = operation,
        status = PatchStatus.REFUSED,
        snapshotHash = snap.hash,
        confidence = 0.0,
        summary = reason,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        warnings = listOf(reason),
    )

    private fun validateRecipe(recipe: RecipeDefinition) {
        require(recipe.id.isNotBlank()) { "Recipe id must not be blank" }
        require(recipe.steps.isNotEmpty()) { "Recipe '${recipe.id}' must contain at least one step" }
        if (recipe.language !in setOf("java", "typescript", "javascript")) error("Unsupported recipe language '${recipe.language}'.")
    }

    private fun resolveParams(recipe: RecipeDefinition, provided: Map<String, String>): Map<String, String> {
        val resolved = linkedMapOf<String, String>()
        recipe.parameters.forEach { (name, def) ->
            def.default?.let { resolved[name] = it }
        }
        resolved.putAll(provided)
        return resolved
    }

    private fun validateParams(recipe: RecipeDefinition, provided: Map<String, String>) {
        recipe.parameters.forEach { (name, def) ->
            if (name !in provided && def.default == null) {
                error("Recipe '${recipe.id}' requires parameter '$name' (${def.type})")
            }
            provided[name]?.let { validateParamType(recipe, name, def.type, it) }
        }
    }

    private fun validateParamType(recipe: RecipeDefinition, name: String, type: String, value: String) {
        when (type) {
            "string" -> Unit
            "boolean" -> value.toBooleanStrictOrNull()
                ?: error("Recipe '${recipe.id}' parameter '$name' must be boolean")
            "integer", "int" -> value.toIntOrNull()
                ?: error("Recipe '${recipe.id}' parameter '$name' must be integer")
            else -> error("Recipe '${recipe.id}' parameter '$name' has unsupported type '$type'")
        }
    }
}

package org.refactorkit.jvm

import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdits
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaJdtDefinitionProjection
import org.refactorkit.java.JavaJdtReferencesProjection
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JdtJavaAnalysisCache
import org.refactorkit.java.JdtJavaAnalysisCancelledException
import org.refactorkit.java.JdtJavaInvocationReceiverKind
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticInvocation
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import org.refactorkit.kotlin.KotlinToolchainDiscoverer
import org.refactorkit.kotlin.KotlinToolchainDiscovery
import org.refactorkit.kotlin.KotlinToolchainRequest
import java.io.IOException
import java.nio.file.Path

sealed interface KotlinSavedJavaJvmStaticDefinition {
    data class Ready(
        val location: SourceLocation,
        val identity: JdtJavaJvmIdentity,
        val bridgeIdentity: JdtJavaJvmIdentity,
        val provenanceHash: String,
        val references: List<SourceLocation> = emptyList(),
        val providerSnapshotHash: String = "",
    ) : KotlinSavedJavaJvmStaticDefinition

    data class Refused(val code: String, val message: String) : KotlinSavedJavaJvmStaticDefinition
}

/** Joins saved JVM calls through a compiler-proven companion method and its emitted static bridge. */
object KotlinSavedJavaJvmStaticDefinitionService {
    fun resolve(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedJavaJvmStaticDefinition? = resolve(context, cursor, request, cancellation, null)

    fun resolve(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay?,
    ): KotlinSavedJavaJvmStaticDefinition? {
        val toolchain = discover(request) ?: return null
        return resolve(context, cursor, toolchain, cancellation, overlay, references = false)
    }

    data class NamedFunctionDefinition(
        val location: SourceLocation,
        val sourceName: String,
        val identity: JdtJavaJvmIdentity,
        val provenanceHash: String,
        val references: List<SourceLocation>,
        val providerSnapshotHash: String,
    )

    data class SavedDefinitions(
        val companionOrRefusal: KotlinSavedJavaJvmStaticDefinition?,
        val namedFunction: NamedFunctionDefinition?,
    )

    fun savedDefinitions(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): SavedDefinitions {
        val toolchain = discover(request) ?: return SavedDefinitions(null, null)
        return savedNamedNavigation(context, cursor, toolchain, cancellation, references = false)
    }

    fun kotlinNamedReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): SavedDefinitions = savedNamedNavigation(context, cursor, toolchain, cancellation, references = true)

    private fun savedNamedNavigation(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        references: Boolean,
    ): SavedDefinitions {
        var named = SavedDefinitions(null, null)
        val companion = resolve(context, cursor, toolchain, cancellation, overlay = null, references = references,
            onNamedFunction = { scoped, analysis, compiler, javaOutputHash, stagedClasses ->
                named = proveNamedFunction(context, cursor, scoped, analysis, compiler, javaOutputHash, stagedClasses, references)
            },
        )
        return companion?.let { SavedDefinitions(it, null) } ?: named
    }

    private val noNamedDefinition = SavedDefinitions(null, null)
    private val directCall = Regex("""\s*\(""")

    private fun proveNamedFunction(
        context: JavaBoundContext,
        cursor: SourceLocation,
        scoped: ProjectSnapshot,
        analysis: JdtJavaSemanticAnalysisResult,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        javaOutputHash: String,
        stagedClasses: Map<String, String>,
        references: Boolean,
        requireMatch: Boolean = true,
    ): SavedDefinitions {
        val files = scoped.files.associateBy { it.path }
        fun selected(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val kotlinSelection = files[cursor.path]?.languageId == "kotlin"
        val binding = if (kotlinSelection) null else {
            val use = analysis.invocations.singleOrNull { selected(SourceLocation(it.path, it.nameRange)) }
                ?: return noNamedDefinition
            directJavaBinding(analysis, use)?.takeIf { it.kotlinBinary } ?: return noNamedDefinition
        }
        val selectedIds = if (kotlinSelection) compiler.usages.filter { selected(it.location) }.map { it.targetId }.toSet()
            else emptySet()
        val target = compiler.symbols?.symbols.orEmpty().singleOrNull { symbol ->
            val proof = compiler.declarations[symbol.id]
            symbol.kind == Symbol.Kind.FUNCTION && proof?.hasJvmNameEffect == true &&
                if (kotlinSelection) selected(symbol.location) || symbol.id in selectedIds
                else binding != null && proof.jvmOwner == binding.bridge.ownerBinaryName &&
                    proof.jvmName == binding.bridge.memberName && proof.jvmDescriptor == binding.bridge.descriptor
        } ?: return noNamedDefinition
        val proof = compiler.declarations.getValue(target.id)
        val text = files[target.location.path]?.takeIf { it.languageId == "kotlin" }?.content ?: return noNamedDefinition
        if (!KotlinSavedPrivateRename.fixedJvmNameFunction(target, proof, text, KotlinDeclarationVisibility.PUBLIC)) {
            return noNamedDefinition
        }
        val identity = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, proof.jvmOwner, proof.jvmName, proof.jvmDescriptor)
        val competing = runCatching {
            KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(scoped, identity.ownerBinaryName)
        }.getOrDefault(true)
        if (competing) return SavedDefinitions(KotlinSavedJavaJvmStaticDefinition.Refused(
            "java.definitionKotlinBinaryAmbiguous", "More than one binary origin can supply the Kotlin method",
        ), null)
        val entry = identity.ownerBinaryName.replace('.', '/') + ".class"
        val binaryHash = stagedClasses[entry] ?: return noNamedDefinition
        verifyBridgeOutputs(scoped, mapOf(entry to binaryHash), requireMatch = requireMatch)?.let {
            return SavedDefinitions(it.copy(message = "The Kotlin method cannot be mapped to a unique current class output"), null)
        }
        val locations = if (references) {
            val kotlinUses = compiler.usages.filter { it.targetId == target.id }.mapNotNull { use ->
                val location = use.location
                val source = files[location.path]?.takeIf { it.languageId == "kotlin" }?.content
                    ?: return@mapNotNull null
                val start = TextEdits.offsetOf(source, location.range.start)
                val end = TextEdits.offsetOf(source, location.range.end)
                location.takeIf { source.substring(start, end) == target.name && directCall.matchesAt(source, end) }
            }
            if (kotlinSelection && !selected(target.location) && kotlinUses.none(::selected)) return noNamedDefinition
            val javaUses = analysis.invocations.filter { it.methodJvmIdentity == identity }.mapNotNull { use ->
                SourceLocation(use.path, use.nameRange).takeIf { directJavaBinding(analysis, use)?.kotlinBinary == true }
            }
            (kotlinUses + javaUses).distinct()
        } else emptyList()
        context.authority.requireCurrent()
        val provenance = KotlinDraftAssist.hash(listOf(context.view.contextHash, scoped.hash,
            compiler.attestation.toolchainProjectionHash, compiler.attestation.buildProjectionHash,
            javaOutputHash, binding?.bindingKey.orEmpty(), identity.toString(), target.name, target.location.toString(),
            binaryHash) + locations.map(SourceLocation::toString))
        return SavedDefinitions(null, NamedFunctionDefinition(target.location, target.name, identity, provenance, locations, scoped.hash))
    }

    fun selectsNamedFunction(compiler: KotlinCompilerDiagnosticsResult.Available, cursor: SourceLocation): Boolean {
        fun selected(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val ids = compiler.usages.filter { selected(it.location) }.map { it.targetId }.toSet()
        return compiler.symbols?.symbols?.any { symbol ->
            symbol.kind == Symbol.Kind.FUNCTION && (selected(symbol.location) || symbol.id in ids) &&
                compiler.declarations[symbol.id]?.let { it.hasJvmNameEffect && it.isTopLevelFunction } == true
        } == true
    }

    fun references(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedJavaJvmStaticDefinition? = discover(request)?.let {
        references(context, cursor, it, cancellation)
    }

    fun references(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedJavaJvmStaticDefinition? =
        resolve(context, cursor, toolchain, cancellation, overlay = null, references = true)

    fun kotlinLocalJavaMethodReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
        kotlinDraft: ImmutableEditorOverlay? = null,
    ): KotlinDraftAssistResult? {
        var result: KotlinDraftAssistResult.Ready? = null
        val proof = resolve(context, cursor, toolchain, cancellation, overlay = null, references = true, kotlinDraft = kotlinDraft,
            onKotlinJavaMethod = { snapshot, compiler, analysis, javaOutputHash ->
                result = KotlinDraftAssist.localJavaMethodReferences(context, kotlinDraft, cursor, snapshot,
                    compiler, analysis, javaOutputHash, includeDeclaration, limit)
            })
        return if (proof is KotlinSavedJavaJvmStaticDefinition.Refused) {
            KotlinDraftAssistResult.Refused(proof.code, proof.message)
        } else result
    }

    fun javaDownstreamMethodReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
    ): KotlinDraftAssistResult.Ready? {
        val analysis = context.view.analysis?.analysis ?: return null
        fun selected(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val methods = analysis.symbols.filter {
            it.kind == JdtJavaSemanticSymbolKind.METHOD && !it.recovered &&
                it.evidence == JdtJavaSemanticEvidence.JDT_BINDING
        }
        val identities = methods.filter { selected(SourceLocation(it.path, it.sourceRange)) }.mapNotNull { it.jvmIdentity } +
            analysis.invocations.filter { !it.methodBindingRecovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING &&
                selected(SourceLocation(it.path, it.nameRange))
            }.mapNotNull { it.methodJvmIdentity }
        val identity = identities.distinct().singleOrNull() ?: return null
        val declaration = methods.filter { it.jvmIdentity == identity }
            .map { SourceLocation(it.path, it.sourceRange) }.distinct().singleOrNull() ?: return null
        val toolchain = discover(request) ?: return null
        return KotlinDownstreamPublicTypeRename.javaMethodReferences(context, cursor,
            KotlinUpstreamDefinition.Available(declaration, identity), toolchain, cancellation, includeDeclaration, limit)
    }

    data class JavaSavedReferences(
        val companion: KotlinSavedJavaJvmStaticDefinition?,
        val localJavaMethod: KotlinDraftAssistResult.Ready?,
        val namedFunction: NamedFunctionDefinition? = null,
    )

    fun javaSavedReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
        includeNamedFunction: Boolean = false,
        includeKotlinCallers: Boolean = true,
    ): JavaSavedReferences {
        val toolchain = discover(request) ?: return JavaSavedReferences(null, null)
        var localJavaMethod: KotlinDraftAssistResult.Ready? = null
        var named = noNamedDefinition
        val onNamed: ((ProjectSnapshot, JdtJavaSemanticAnalysisResult, KotlinCompilerDiagnosticsResult.Available, String, Map<String, String>) -> Unit)? =
            if (includeNamedFunction) { snapshot, analysis, compiler, javaOutputHash, stagedClasses ->
                named = proveNamedFunction(context, cursor, snapshot, analysis, compiler, javaOutputHash, stagedClasses, references = true)
            } else null
        val companion = resolve(context, cursor, toolchain, cancellation, overlay = null, references = true,
            reportJavaBinaryCollision = true, onNamedFunction = onNamed,
        ) { snapshot, analysis, compiler, javaOutputHash ->
            if (includeKotlinCallers) {
                localJavaMethod = KotlinDraftAssist.localJavaMethodReferences(context, null, cursor, snapshot,
                    compiler, analysis, javaOutputHash, includeDeclaration, limit, javaCursor = true)
            }
        }
        return JavaSavedReferences(companion ?: named.companionOrRefusal, localJavaMethod, named.namedFunction)
    }

    fun javaSavedWorkspaceMethodReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
    ): JavaSavedReferences? {
        val toolchain = discover(request) ?: return null
        val workspace = productionLocalJavaReferences(context, null, cursor, toolchain, cancellation, includeDeclaration, limit)
            ?: return null
        return JavaSavedReferences(workspace.refusal, workspace.references)
    }

    fun javaDraftReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedJavaJvmStaticDefinition? = discover(request)?.let {
        resolve(context, cursor, it, cancellation, overlay, references = true)
    }

    data class JavaMixedDraftDefinition(
        val companion: KotlinSavedJavaJvmStaticDefinition?,
        val ordinary: JavaJdtDefinitionProjection.Available?,
        val namedFunction: NamedFunctionDefinition? = null,
    )

    fun javaMixedDraftDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeNamedFunction: Boolean = false,
    ): JavaMixedDraftDefinition {
        val toolchain = discover(request) ?: return JavaMixedDraftDefinition(null, null)
        var ordinary: JavaJdtDefinitionProjection.Available? = null
        var named = noNamedDefinition
        val onNamed: ((ProjectSnapshot, JdtJavaSemanticAnalysisResult, KotlinCompilerDiagnosticsResult.Available, String, Map<String, String>) -> Unit)? =
            if (includeNamedFunction) { snapshot, analysis, compiler, javaOutputHash, stagedClasses ->
                named = proveNamedFunction(context, cursor, snapshot, analysis, compiler, javaOutputHash, stagedClasses,
                    references = false, requireMatch = false)
            } else null
        val proof = resolve(context, cursor, toolchain, cancellation, overlay, references = false, kotlinJavaDraft = true,
            onNamedFunction = onNamed,
        ) {
            snapshot, analysis, _, _ ->
            ordinary = (capturedJavaAdapter(analysis).semanticDefinition(snapshot, cursor, cancellation)
                as? JavaJdtDefinitionProjection.Available)?.takeIf { it.location != null }
        }
        return JavaMixedDraftDefinition(proof ?: named.companionOrRefusal, ordinary, named.namedFunction)
    }

    data class JavaMixedDraftReferences(
        val companion: KotlinSavedJavaJvmStaticDefinition?,
        val ordinary: JavaJdtReferencesProjection.Available?,
        val localJavaMethod: KotlinDraftAssistResult.Ready? = null,
        val namedFunction: NamedFunctionDefinition? = null,
    )

    fun javaMixedDraftReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
        includeSameModuleKotlinCallers: Boolean = false,
        includeNamedFunction: Boolean = false,
    ): JavaMixedDraftReferences {
        val toolchain = discover(request) ?: return JavaMixedDraftReferences(null, null)
        var ordinary: JavaJdtReferencesProjection.Available? = null
        var localJavaMethod: KotlinDraftAssistResult.Ready? = null
        var named = noNamedDefinition
        val onNamed = draftNamedFunctionCallback(context, cursor, includeNamedFunction) { named = it }
        val proof = resolve(context, cursor, toolchain, cancellation, overlay, references = true, kotlinJavaDraft = true,
            reportJavaBinaryCollision = includeSameModuleKotlinCallers || includeNamedFunction,
            onNamedFunction = onNamed,
        ) { snapshot, analysis, compiler, javaOutputHash ->
            if (includeSameModuleKotlinCallers) {
                localJavaMethod = KotlinDraftAssist.localJavaMethodReferences(context, overlay, cursor, snapshot,
                    compiler, analysis, javaOutputHash, includeDeclaration, limit, javaCursor = true)
            }
            val adapter = capturedJavaAdapter(analysis)
            val target = adapter.semanticDefinition(snapshot, cursor, cancellation)
            if (target is JavaJdtDefinitionProjection.Available && target.location != null) {
                ordinary = adapter.semanticReferences(snapshot, cursor, includeDeclaration, limit, cancellation)
                    as? JavaJdtReferencesProjection.Available
            }
        }
        val existing = proof ?: named.companionOrRefusal
        if (includeSameModuleKotlinCallers && localJavaMethod == null && named.namedFunction == null &&
            (existing == null || existing is KotlinSavedJavaJvmStaticDefinition.Refused &&
                existing.code == "java.overlay.jvmStaticScopeUnavailable")
        ) {
            val workspace = productionLocalJavaReferences(context, overlay, cursor, toolchain, cancellation, includeDeclaration, limit)
            if (workspace != null) {
                return JavaMixedDraftReferences(workspace.refusal, ordinary, workspace.references)
            }
        }
        return JavaMixedDraftReferences(existing, ordinary, localJavaMethod, named.namedFunction)
    }

    private data class ProductionLocalJavaReferences(
        val references: KotlinDraftAssistResult.Ready? = null,
        val refusal: KotlinSavedJavaJvmStaticDefinition.Refused? = null,
    )

    private fun productionLocalJavaReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay?,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
    ): ProductionLocalJavaReferences? {
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        if (overlay != null && (overlay.baseSnapshotHash != context.snapshot.hash || overlay.document(cursor.path) == null)) {
            return null
        }
        val snapshot = KotlinJvmBuildModelIntegration.attach(overlay?.providerSnapshot ?: context.snapshot, toolchain)
        val kotlinPath = javaSelectionScope(context, snapshot, cursor.path) ?: return null
        val documents = overlay?.documents.orEmpty().map { it.path }.toSet()
        return try {
            KotlinDownstreamPublicTypeRename.withProductionLocalJavaNavigation(
                context, snapshot, kotlinPath, documents, toolchain, cancellation,
            ) { view, compiler, analysis, javaHash ->
                KotlinDraftAssist.localJavaMethodReferences(context, overlay, cursor, view,
                    compiler, analysis, javaHash, includeDeclaration, limit, javaCursor = true)
                    ?.let { ProductionLocalJavaReferences(references = it) }
            }
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code !in setOf("intelligence.cancelled", "kotlin.mixedJavaBinaryAmbiguous")) throw failure
            ProductionLocalJavaReferences(refusal = KotlinSavedJavaJvmStaticDefinition.Refused(failure.code, failure.message.orEmpty()))
        } catch (_: JdtJavaAnalysisCancelledException) {
            ProductionLocalJavaReferences(refusal = cancelled())
        }
    }

    private fun capturedJavaAdapter(analysis: JdtJavaSemanticAnalysisResult) =
        JavaLanguageAdapter(JdtJavaAnalysisCache(analyze = { candidate, _ -> analysis.copy(snapshotHash = candidate.hash) }))

    internal fun kotlinJavaDraftReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeNamedFunction: Boolean,
        onJavaMethod: (ProjectSnapshot, KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, String) -> Unit,
    ): SavedDefinitions {
        if (context.snapshot.files.none { it.path == cursor.path && it.languageId == "kotlin" }) {
            return SavedDefinitions(overlayScopeUnavailable(), null)
        }
        var named = noNamedDefinition
        val onNamed = draftNamedFunctionCallback(context, cursor, includeNamedFunction) { named = it }
        val companion = resolve(context, cursor, toolchain, cancellation, overlay, references = true, kotlinJavaDraft = true,
            onKotlinJavaMethod = onJavaMethod, onNamedFunction = onNamed,
            reportJavaBinaryCollision = includeNamedFunction)
        return companion?.let { SavedDefinitions(it, null) } ?: named
    }

    private fun draftNamedFunctionCallback(
        context: JavaBoundContext, cursor: SourceLocation, enabled: Boolean, consume: (SavedDefinitions) -> Unit,
    ): ((ProjectSnapshot, JdtJavaSemanticAnalysisResult, KotlinCompilerDiagnosticsResult.Available, String, Map<String, String>) -> Unit)? =
        if (enabled) { snapshot, analysis, compiler, javaOutputHash, stagedClasses ->
            consume(proveNamedFunction(context, cursor, snapshot, analysis, compiler, javaOutputHash, stagedClasses,
                references = true, requireMatch = false))
        } else null

    internal data class DraftJavaCallers(val locations: List<SourceLocation>, val provenanceHash: String)

    internal fun draftJavaCallers(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        declaration: SourceLocation,
        identity: JdtJavaJvmIdentity,
        bridge: JdtJavaJvmIdentity,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): DraftJavaCallers? {
        if (overlay.baseSnapshotHash != context.snapshot.hash) return null
        val saved = context.snapshot.files.singleOrNull {
            it.path == declaration.path && it.languageId == "kotlin"
        } ?: return null
        if (overlay.document(declaration.path)?.content?.let { it != saved.content } == true) return null
        val proven = resolve(context, declaration, toolchain, cancellation, overlay = null,
            references = true, kotlinDraft = overlay) as? KotlinSavedJavaJvmStaticDefinition.Ready ?: return null
        if (proven.location != declaration || proven.identity != identity || proven.bridgeIdentity != bridge) return null
        val savedJava = context.snapshot.files.asSequence().filter { it.languageId == "java" }.map { it.path }.toSet()
        return DraftJavaCallers(proven.references.filter { it.path in savedJava }, proven.provenanceHash)
    }

    fun selectsCompanionBridge(compiler: KotlinCompilerDiagnosticsResult.Available, cursor: SourceLocation): Boolean {
        fun selected(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        fun intBridge(id: org.refactorkit.core.SymbolId) = compiler.declarations[id]?.let {
            it.jvmStaticBridgeOwner != null && it.jvmDescriptor == "(I)I"
        } == true
        return compiler.symbols?.symbols.orEmpty().any { selected(it.location) && intBridge(it.id) } ||
            compiler.usages.any { selected(it.location) && intBridge(it.targetId) }
    }

    fun javaTestNavigation(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay? = null,
        references: Boolean = false,
        includeDeclaration: Boolean = false,
        limit: Int = 1,
    ): MixedKotlinReadResult? {
        val toolchain = discover(request) ?: return null
        val selected = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        val kotlinPath = javaSelectionScope(context, selected, cursor.path, SourceSetKind.TEST) ?: return null
        if (overlay != null && (overlay.baseSnapshotHash != context.snapshot.hash || overlay.document(cursor.path) == null)) {
            return MixedKotlinReadResult.Refused("kotlin.testDraftScopeUnavailable",
                "The selected Java TEST file must belong to the current editor capture")
        }
        return MixedKotlinReadService.testLocalJavaNavigation(context, cursor, toolchain, cancellation,
            overlay, references, includeDeclaration, limit, kotlinPath)
    }

    internal fun testKotlinDefinitionIdentity(
        cursor: SourceLocation,
        analysis: JdtJavaSemanticAnalysisResult,
    ): JdtJavaJvmIdentity? {
        val invocation = analysis.invocations.singleOrNull { use ->
            use.path == cursor.path && use.nameRange.start <= cursor.range.start && cursor.range.start < use.nameRange.end
        } ?: return null
        return directJavaBinding(analysis, invocation)?.takeIf { it.kotlinBinary }?.bridge
    }

    private fun discover(request: KotlinToolchainRequest): KotlinSemanticToolchain? =
        (KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available)?.toolchain

    internal fun javaSelectionScope(
        context: JavaBoundContext, snapshot: ProjectSnapshot, path: Path, kind: SourceSetKind = SourceSetKind.MAIN,
    ): Path? {
        val javaOwner = context.snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") &&
                it.modelStatus == BuildModelStatus.AVAILABLE && it.sourceSet.kind == kind && !it.generated
        } ?: return null
        val kotlinSetIds = javaOwner.module.sourceSets.asSequence().filter { set ->
            set.id == javaOwner.sourceSet.id ||
                javaOwner.providerId == "maven-effective-v1" && set.kind == SourceSetKind.CUSTOM &&
                set.attributes["visibility"] == (if (kind == SourceSetKind.TEST) "test" else "main") &&
                    set.outputDirectories.isNotEmpty() &&
                set.outputDirectories.toSet() == javaOwner.sourceSet.outputDirectories.toSet()
        }.map { it.id }.toSet()
        val kotlinSources = snapshot.files.asSequence()
            .filter { it.languageId == "kotlin" && it.path.toString().endsWith(".kt") }
            .mapNotNull { file ->
                val owner = snapshot.owningBuildSourceRoots(file.path).singleOrNull {
                    it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && !it.generated &&
                        it.modelStatus == BuildModelStatus.AVAILABLE &&
                        it.module.attributes["baseModelProvider"] == javaOwner.providerId &&
                        it.module.attributes["baseModuleId"] == javaOwner.module.id &&
                        it.sourceSet.id in kotlinSetIds
                }
                owner?.sourceSet?.id?.let { it to file.path }
            }.distinctBy { it.first }.toList()
        return kotlinSources.singleOrNull()?.second
    }

    private fun resolve(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay?,
        references: Boolean,
        kotlinDraft: ImmutableEditorOverlay? = null,
        kotlinJavaDraft: Boolean = false,
        onKotlinJavaMethod: ((ProjectSnapshot, KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, String) -> Unit)? = null,
        reportJavaBinaryCollision: Boolean = false,
        onNamedFunction: ((ProjectSnapshot, JdtJavaSemanticAnalysisResult, KotlinCompilerDiagnosticsResult.Available, String, Map<String, String>) -> Unit)? = null,
        onOrdinaryJavaTarget: ((ProjectSnapshot, JdtJavaSemanticAnalysisResult, KotlinCompilerDiagnosticsResult.Available, String) -> Unit)? = null,
    ): KotlinSavedJavaJvmStaticDefinition? {
        if (overlay != null && (overlay.baseSnapshotHash != context.snapshot.hash || overlay.document(cursor.path) == null)) {
            return overlayScopeUnavailable()
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        val source = context.snapshot.files.singleOrNull { it.path == cursor.path } ?: return null
        val kotlinSelection = references && source.languageId == "kotlin"
        val snapshot = KotlinJvmBuildModelIntegration.attach(kotlinDraft?.providerSnapshot ?: context.snapshot, toolchain)
        val kotlinPath = if (kotlinSelection) cursor.path else javaSelectionScope(context, snapshot, cursor.path)
            ?: return if (kotlinJavaDraft) overlayScopeUnavailable() else null
        val scoped = KotlinSavedPublicJvmRename.scopedMain(snapshot, kotlinPath)
            ?: return if (kotlinJavaDraft) overlayScopeUnavailable() else null
        if (scoped.files.none { it.path == cursor.path }) return null
        if (kotlinDraft != null) {
            val scopedKotlin = scoped.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
            if (kotlinDraft.documents.any { it.path !in scopedKotlin }) return null
        }

        val moduleName = if (references || onNamedFunction != null) evaluatedKotlinModuleName(scoped, kotlinPath) else null
        val scopedJava = scoped.files.filter { it.languageId == "java" }.map { it.path }.toSet()
        val overlayPaths = if (kotlinJavaDraft) scopedJava + scoped.files.filter { it.languageId == "kotlin" }.map { it.path }
            else scopedJava
        if (overlay != null && overlay.documents.any { it.path !in overlayPaths }) return overlayScopeUnavailable()
        val overlaySnapshot = if (overlay == null) scoped else scoped.copy(files = scoped.files.map { source ->
            overlay.document(source.path)?.let { source.copy(content = it.content) } ?: source
        })
        val usesClosedCapture = overlay != null && (references || kotlinJavaDraft)
        val compilerSnapshot = if (usesClosedCapture) overlaySnapshot else scoped
        var javaAnalysis: JdtJavaSemanticAnalysisResult? = null
        var stagedClasses = emptyMap<String, String>()
        val evaluation = try {
            KotlinSavedJvmCompiler.evaluate(context, compilerSnapshot, kotlinPath, toolchain, cancellation) { kotlin ->
                val analyzeJava: (Path) -> Unit = { output ->
                    val analyzer = JdtJavaSemanticAnalyzer()
                    javaAnalysis = if (overlay == null) analyzer.analyze(scoped, cancellation, listOf(output))
                    else JavaLanguageAdapter().withDiagnosticsOverlay(overlaySnapshot) { staged ->
                        analyzer.analyze(staged, cancellation, listOf(output))
                    }
                    if (references || kotlinJavaDraft || onNamedFunction != null) stagedClasses = MixedKotlinReferences.fingerprints(output)
                }
                if (moduleName == null) kotlin.compilerDiagnosticsWithOutput(compilerSnapshot, analyzeJava)
                else kotlin.compilerDiagnosticsWithNamedModuleOutput(compilerSnapshot, moduleName, analyzeJava)
            }
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code == "intelligence.cancelled") return cancelled()
            if ((onKotlinJavaMethod != null || reportJavaBinaryCollision) && failure.code == "kotlin.mixedJavaBinaryAmbiguous") {
                return KotlinSavedJavaJvmStaticDefinition.Refused(failure.code, failure.message.orEmpty())
            }
            return null
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val compiler = evaluation.value as? KotlinCompilerDiagnosticsResult.Available ?: return null
        val javaOutputHash = evaluation.javaOutputHash ?: return null
        if (compiler.symbolFailure != null || compiler.attestation.process == null ||
            compiler.attestation.snapshotHash != compilerSnapshot.hash ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return null
        val analysis = javaAnalysis ?: return null
        fun ordinaryJavaTarget(): KotlinSavedJavaJvmStaticDefinition? {
            onOrdinaryJavaTarget?.invoke(compilerSnapshot, analysis, compiler, javaOutputHash)
            onNamedFunction?.invoke(compilerSnapshot, analysis, compiler, javaOutputHash, stagedClasses)
            return null
        }
        val point = cursor.range.start
        fun selected(location: SourceLocation) =
            location.path == cursor.path && point >= location.range.start && point < location.range.end
        val binding = if (kotlinSelection) null else {
            val selectedCall = analysis.invocations.singleOrNull { selected(SourceLocation(it.path, it.nameRange)) }
                ?: return ordinaryJavaTarget()
            javaBridgeBinding(analysis, selectedCall, usesClosedCapture) ?: return ordinaryJavaTarget()
        }
        val selectedIds = if (kotlinSelection) compiler.usages.filter { selected(it.location) }.map { it.targetId }.toSet()
            else emptySet()
        val declarations = compiler.symbols?.symbols.orEmpty().mapNotNull { symbol ->
            if (symbol.kind != Symbol.Kind.FUNCTION) return@mapNotNull null
            val evidence = compiler.declarations[symbol.id] ?: return@mapNotNull null
            val owner = evidence.jvmStaticBridgeOwner ?: return@mapNotNull null
            if (!supportedBridgeDescriptor(evidence.jvmDescriptor, usesClosedCapture) ||
                !KotlinDraftAssist.isOwnedCompanionFunction(
                    compilerSnapshot, compiler, symbol, evidence, allowJvmStatic = true, allowJavaDraftBridgeOverloads = usesClosedCapture,
                )
            ) return@mapNotNull null
            val bridge = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, evidence.jvmName, evidence.jvmDescriptor)
            if (kotlinSelection && symbol.id !in selectedIds && !selected(symbol.location)) return@mapNotNull null
            if (!kotlinSelection && bridge != binding?.bridge) return@mapNotNull null
            Triple(symbol, bridge.copy(ownerBinaryName = evidence.jvmOwner), bridge)
        }
        if (declarations.isEmpty()) {
            if (kotlinSelection) onKotlinJavaMethod?.invoke(compilerSnapshot, compiler, analysis, javaOutputHash)
            return ordinaryJavaTarget()
        }
        val (symbol, identity, bridge) = declarations.singleOrNull() ?: return ambiguous()
        if (kotlinJavaDraft && references) {
            val captured = overlay?.document(symbol.location.path)
            val saved = scoped.files.singleOrNull { it.path == symbol.location.path && it.languageId == "kotlin" }
                ?: return overlayScopeUnavailable()
            if (captured != null && captured.content != saved.content) return KotlinSavedJavaJvmStaticDefinition.Refused(
                "kotlin.draftSavedKotlinDivergent", "The Kotlin declaration file must match the saved source bytes",
            )
        }
        try {
            if (listOf(identity, bridge).any { KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(scoped, it.ownerBinaryName) }) {
                return ambiguous()
            }
        } catch (_: IOException) {
            return ambiguous()
        }
        if (binding?.kotlinBinary == false) return if (references || kotlinJavaDraft) ambiguous() else null
        val location = symbol.location
        val classEntries = listOf(identity, bridge).map { it.ownerBinaryName.replace('.', '/') + ".class" }
        val binaryDigests = if (references || kotlinJavaDraft)
            classEntries.associateWith { stagedClasses[it] ?: return stale() } else emptyMap()
        if (binaryDigests.isNotEmpty()) {
            verifyBridgeOutputs(scoped, binaryDigests, requireMatch = references)?.let { return it }
        }
        val uses = if (references) {
            val kotlinUses = compiler.usages.filter { it.targetId == symbol.id }.map { it.location }
            val javaUses = analysis.invocations.filter { it.methodJvmIdentity == bridge }.mapNotNull { use ->
                val bound = javaBridgeBinding(analysis, use, usesClosedCapture) ?: return@mapNotNull null
                if (!bound.kotlinBinary) return ambiguous()
                SourceLocation(use.path, use.nameRange)
            }
            (kotlinUses + javaUses).distinct()
        } else emptyList()
        val provenance = KotlinDraftAssist.hash(buildList {
            addAll(listOf(context.view.contextHash, context.snapshot.hash, compilerSnapshot.hash, compiler.attestation.buildProjectionHash,
                toolchain.provenance.projectionHash, evaluation.javaOutputHash, identity.toString(),
                bridge.toString(), location.toString()))
            binding?.let { add(it.bindingKey) }
            binaryDigests.forEach { (entry, digest) -> add(entry); add(digest) }
            uses.forEach { add(it.toString()) }
            if (overlay != null) add(overlay.overlayHash)
            if (kotlinDraft != null) add(kotlinDraft.overlayHash)
        })
        return KotlinSavedJavaJvmStaticDefinition.Ready(location, identity, bridge, provenance, uses, compilerSnapshot.hash)
    }

    private fun evaluatedKotlinModuleName(snapshot: ProjectSnapshot, kotlinPath: Path): String? {
        val owner = snapshot.owningBuildSourceRoots(kotlinPath).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID
        } ?: return null
        val model = snapshot.buildModels.singleOrNull { it.providerId == owner.module.attributes["baseModelProvider"] }
            ?: return null
        val module = model.modules.singleOrNull { it.id == owner.module.attributes["baseModuleId"] } ?: return null
        val name = if (model.providerId == "maven-effective-v1") module.attributes["java.maven.artifactId"]
            else module.sourceSets.singleOrNull { it.id == owner.sourceSet.id }?.attributes?.get("kotlin.moduleName")
        return name?.takeIf { it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")) }
    }

    private fun verifyBridgeOutputs(
        scoped: ProjectSnapshot,
        stagedClasses: Map<String, String>,
        requireMatch: Boolean,
    ): KotlinSavedJavaJvmStaticDefinition.Refused? {
        val root = scoped.workspace.root
        val outputs = scoped.buildModels.flatMap { model ->
            model.modules.flatMap { module -> module.sourceSets.flatMap { it.outputDirectories } }
        }.map { root.resolve(it).normalize() }.distinct()
        val observed = runCatching {
            stagedClasses.keys.associateWith { name -> outputs.mapNotNull { MixedKotlinReferences.classHash(it, name) } }
        }.getOrElse { return stale() }
        if (observed.values.any { it.size > 1 }) return ambiguous()
        if (!requireMatch || observed.values.all { it.isEmpty() }) return null
        if (stagedClasses.any { (name, sha) -> observed.getValue(name).singleOrNull() != sha }) return stale()
        return null
    }

    private data class JavaBridgeBinding(val bridge: JdtJavaJvmIdentity, val kotlinBinary: Boolean, val bindingKey: String)

    private fun javaBridgeBinding(
        analysis: JdtJavaSemanticAnalysisResult,
        use: JdtJavaSemanticInvocation,
        allowDraftOverloads: Boolean,
    ): JavaBridgeBinding? = directJavaBinding(analysis, use)
        ?.takeIf { supportedBridgeDescriptor(it.bridge.descriptor, allowDraftOverloads) }

    private fun directJavaBinding(
        analysis: JdtJavaSemanticAnalysisResult, use: JdtJavaSemanticInvocation,
    ): JavaBridgeBinding? {
        val identity = use.methodJvmIdentity ?: return null
        if (use.methodBindingRecovered || use.receiverKind != JdtJavaInvocationReceiverKind.EXPLICIT ||
            use.evidence != JdtJavaSemanticEvidence.JDT_BINDING ||
            identity.kind != JdtJavaJvmIdentityKind.CALLABLE
        ) return null
        val binding = analysis.bindingUses.singleOrNull {
            it.path == use.path && it.sourceRange == use.nameRange && it.jvmIdentity == identity &&
                it.bindingKey == use.methodBindingKey && !it.recovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING
        } ?: return null
        return JavaBridgeBinding(identity, binding.isKotlinBinaryOwner, binding.bindingKey)
    }

    private fun supportedBridgeDescriptor(descriptor: String, allowDraftOverloads: Boolean) =
        descriptor == "(I)I" || allowDraftOverloads && descriptor in setOf("(J)I", "(Ljava/lang/String;)I")

    private fun stale() = KotlinSavedJavaJvmStaticDefinition.Refused(
        "java.definitionKotlinBinaryDrift", "The Kotlin companion or its static bridge differs from the saved sources",
    )

    private fun overlayScopeUnavailable() = KotlinSavedJavaJvmStaticDefinition.Refused(
        "java.overlay.jvmStaticScopeUnavailable", "Every overlay document must belong to the selected evaluated Java MAIN source set",
    )

    private fun ambiguous() = KotlinSavedJavaJvmStaticDefinition.Refused(
        "java.definitionKotlinBinaryAmbiguous", "More than one binary origin can supply the Kotlin companion or its static bridge",
    )

    private fun cancelled() = KotlinSavedJavaJvmStaticDefinition.Refused(
        "intelligence.cancelled", "Interactive semantic query was cancelled",
    )
}

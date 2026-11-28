package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaJdtDefinitionProjection
import org.refactorkit.java.JavaJdtReferencesProjection
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JdtJavaAnalysisCache
import org.refactorkit.java.JdtJavaInvocationReceiverKind
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticInvocation
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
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

    data class JavaSavedReferences(
        val companion: KotlinSavedJavaJvmStaticDefinition?,
        val localJavaMethod: KotlinDraftAssistResult.Ready?,
    )

    fun javaSavedReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
    ): JavaSavedReferences {
        val toolchain = discover(request) ?: return JavaSavedReferences(null, null)
        var localJavaMethod: KotlinDraftAssistResult.Ready? = null
        val companion = resolve(context, cursor, toolchain, cancellation, overlay = null, references = true,
            reportJavaBinaryCollision = true,
        ) { snapshot, analysis, compiler, javaOutputHash ->
            localJavaMethod = KotlinDraftAssist.localJavaMethodReferences(context, null, cursor, snapshot,
                compiler, analysis, javaOutputHash, includeDeclaration, limit, javaCursor = true)
        }
        return JavaSavedReferences(companion, localJavaMethod)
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
    )

    fun javaMixedDraftDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): JavaMixedDraftDefinition {
        val toolchain = discover(request) ?: return JavaMixedDraftDefinition(null, null)
        var ordinary: JavaJdtDefinitionProjection.Available? = null
        val proof = resolve(context, cursor, toolchain, cancellation, overlay, references = false, kotlinJavaDraft = true) {
            snapshot, analysis, _, _ ->
            ordinary = (capturedJavaAdapter(analysis).semanticDefinition(snapshot, cursor, cancellation)
                as? JavaJdtDefinitionProjection.Available)?.takeIf { it.location != null }
        }
        return JavaMixedDraftDefinition(proof, ordinary)
    }

    data class JavaMixedDraftReferences(
        val companion: KotlinSavedJavaJvmStaticDefinition?,
        val ordinary: JavaJdtReferencesProjection.Available?,
        val localJavaMethod: KotlinDraftAssistResult.Ready? = null,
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
    ): JavaMixedDraftReferences {
        val toolchain = discover(request) ?: return JavaMixedDraftReferences(null, null)
        var ordinary: JavaJdtReferencesProjection.Available? = null
        var localJavaMethod: KotlinDraftAssistResult.Ready? = null
        val proof = resolve(context, cursor, toolchain, cancellation, overlay, references = true, kotlinJavaDraft = true,
            reportJavaBinaryCollision = includeSameModuleKotlinCallers,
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
        return JavaMixedDraftReferences(proof, ordinary, localJavaMethod)
    }

    private fun capturedJavaAdapter(analysis: JdtJavaSemanticAnalysisResult) =
        JavaLanguageAdapter(JdtJavaAnalysisCache(analyze = { candidate, _ -> analysis.copy(snapshotHash = candidate.hash) }))

    internal fun kotlinJavaDraftReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        onJavaMethod: (ProjectSnapshot, KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, String) -> Unit,
    ): KotlinSavedJavaJvmStaticDefinition? {
        if (context.snapshot.files.none { it.path == cursor.path && it.languageId == "kotlin" }) {
            return overlayScopeUnavailable()
        }
        return resolve(context, cursor, toolchain, cancellation, overlay, references = true, kotlinJavaDraft = true,
            onKotlinJavaMethod = onJavaMethod)
    }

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

    private fun discover(request: KotlinToolchainRequest): KotlinSemanticToolchain? =
        (KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available)?.toolchain

    private fun javaSelectionScope(context: JavaBoundContext, snapshot: ProjectSnapshot, path: Path): Path? {
        val javaOwner = context.snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") &&
                it.modelStatus == BuildModelStatus.AVAILABLE && it.sourceSet.kind == SourceSetKind.MAIN && !it.generated
        } ?: return null
        val kotlinMainSetIds = javaOwner.module.sourceSets.asSequence().filter { set ->
            set.id == javaOwner.sourceSet.id ||
                javaOwner.providerId == "maven-effective-v1" && set.kind == SourceSetKind.CUSTOM &&
                set.attributes["visibility"] == "main" && set.outputDirectories.isNotEmpty() &&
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
                        it.sourceSet.id in kotlinMainSetIds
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

        val moduleName = if (references) evaluatedKotlinModuleName(scoped, kotlinPath) else null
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
                    if (references || kotlinJavaDraft) stagedClasses = MixedKotlinReferences.fingerprints(output)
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
    ): JavaBridgeBinding? {
        val identity = use.methodJvmIdentity ?: return null
        if (use.methodBindingRecovered || use.receiverKind != JdtJavaInvocationReceiverKind.EXPLICIT ||
            use.evidence != JdtJavaSemanticEvidence.JDT_BINDING ||
            identity.kind != JdtJavaJvmIdentityKind.CALLABLE || !supportedBridgeDescriptor(identity.descriptor, allowDraftOverloads)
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

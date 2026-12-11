package org.refactorkit.jvm

import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildModule
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.DependencyScope
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticLocationPrecision
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.Module
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticCompletionItem
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdits
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaBuildSourceSetContext
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerCursorProbe
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerExternalCallableUsage
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarFile

data class KotlinDownstreamMainReferenceScope(
    val buildModelProviderId: String,
    val ownerModuleId: String,
    val ownerSourceSetId: String,
    val consumerModuleId: String,
    val javaSourceSetId: String,
    val kotlinSourceSetId: String,
)

data class KotlinDownstreamReferenceGraphScope(
    val buildModelProviderId: String,
    val ownerModuleId: String,
    val ownerSourceSetId: String,
    val consumerModuleId: String,
    val javaSourceSetId: String,
    val kotlinSourceSetId: String?,
    val compileModuleIds: List<String>,
)

/** Proves public Kotlin JVM bindings across one evaluated, direct MAIN module dependency. */
internal object KotlinDownstreamPublicTypeRename {
    private const val CONSTRUCTOR = "(I)V"
    private val compileScopes = setOf(DependencyScope.COMPILE, DependencyScope.PROVIDED)

    data class Evidence(
        val bindings: KotlinJavaPublicTypeRenamePlanner.SavedBindings,
        val scope: KotlinDownstreamMainReferenceScope,
    )

    fun prove(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        declarationPath: Path,
        identity: JdtJavaJvmIdentity,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Evidence? {
        if (identity.kind != JdtJavaJvmIdentityKind.TYPE || cancellation.isCancellationRequested()) return null
        val pair = scopedPair(context, snapshot, declarationPath, fromConsumer = false) ?: return null
        if (pair.application.files.none { it.languageId == "java" } || pair.competingClass(identity.ownerBinaryName)) return null

        val compiler = KotlinCompilerDiagnostics(toolchain).withPropertyNavigation()
        var consumer: ConsumerBindings? = null
        val owner = compiler.compileLibrary(pair.library, cancellation) { jar, classes, _ ->
            if (identity.ownerBinaryName in classes) {
                consumer = proveConsumer(compiler, pair.application, jar, identity, cancellation)
            }
        } ?: return null
        val declaration = ownedClass(owner, identity.ownerBinaryName)?.location ?: return null
        if (declaration.path != declarationPath) return null
        val uses = consumer ?: return null
        return Evidence(
            KotlinJavaPublicTypeRenamePlanner.SavedBindings(
                declaration, uses.kotlinTypes, uses.javaTypes, CONSTRUCTOR, uses.kotlinConstructors, uses.javaConstructors,
            ),
            pair.scope,
        )
    }

    data class GraphReferences(
        val declaration: SourceLocation,
        val identity: JdtJavaJvmIdentity,
        val uses: Set<SourceLocation>,
        val scopes: List<KotlinDownstreamReferenceGraphScope>,
        val callerCompiler: KotlinCompilerDiagnosticsResult.Available? = null,
        val sourceNames: Map<SourceLocation, String> = emptyMap(),
    )

    fun graphTypeReferences(
        context: JavaBoundContext,
        declarationPath: Path,
        identity: JdtJavaJvmIdentity,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): GraphReferences? = proveGraphReferences(context, declarationPath, toolchain, cancellation) {
        ownedClassDefinition(it, identity.ownerBinaryName)
    }

    fun graphFunctionReferences(
        context: JavaBoundContext,
        declarationPath: Path,
        identity: JdtJavaJvmIdentity,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeAliases: Boolean,
        includeCallableReferences: Boolean = false,
        includeJavaMethodReferences: Boolean = false,
    ): GraphReferences? = proveGraphReferences(context, declarationPath, toolchain, cancellation,
        functionIdentity = identity,
        includeAliases = includeAliases,
        includeCallableReferences = includeCallableReferences,
        includeJavaMethodReferences = includeJavaMethodReferences,
    ) { ownedTopLevelFunction(it, identity) }

    internal fun graphFunctionReferencesFromCall(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay? = null,
        includeAliases: Boolean = false,
        includeCallableReferences: Boolean = false,
        includeJavaMethodReferences: Boolean = false,
        includeJavaDrafts: Boolean = false,
    ): GraphReferences? {
        var result: GraphReferences? = null
        for ((_, path) in constructorOwners(snapshot)) {
            if (cancellation.isCancellationRequested()) return null
            val graph = proveGraphReferences(context, path, toolchain, cancellation, overlay,
                functionCursor = cursor, snapshot = snapshot, includeAliases = includeAliases,
                includeCallableReferences = includeCallableReferences,
                includeJavaMethodReferences = includeJavaMethodReferences, includeJavaDrafts = includeJavaDrafts) { null }
                ?: continue
            if (result != null) return null
            result = graph
        }
        return result
    }

    fun javaMethodReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        target: KotlinUpstreamDefinition.Available,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
        overlay: ImmutableEditorOverlay? = null,
    ): KotlinDraftAssistResult.Ready? {
        val snapshot = KotlinJvmBuildModelIntegration.attach(overlay?.providerSnapshot ?: context.snapshot, toolchain)
        val identity = target.identity
        val (library, consumers) = constructorDownstream(context, snapshot, target.location.path, javaLibrary = true)
            ?: return null
        val paths = (library.files + consumers.flatMap { it.project.files }).associateBy { it.path }
        if (overlay != null && overlay.documents.any { paths[it.path]?.languageId != "kotlin" }) return null
        val scope = consumers.first().scope
        val compiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation)
        val owner = ConstructorConsumer(library, scope.copy(consumerModuleId = scope.ownerModuleId,
            javaSourceSetId = scope.ownerSourceSetId, kotlinSourceSetId = null, compileModuleIds = emptyList()))
        val javaPaths = library.files.mapTo(mutableSetOf()) { it.path }
        val uses = mutableSetOf<SourceLocation>()
        val hashes = mutableListOf<String>()
        var graphProven = false
        val compiled = compileConstructorConsumer(context, owner, compiler, emptyList(), emptySet(), cancellation) image@{ image ->
            val jar = image.jars.singleOrNull() ?: return@image
            val binary = identity.ownerBinaryName.replace('.', '/') + ".class"
            val signature = runCatching { KotlinUpstreamJavaDefinition.signatures(jar, binary, identity) }.getOrNull()
                ?: return@image
            if (identity.ownerBinaryName !in image.classes) return@image
            val consumersProof = compileConstructorConsumers(context, consumers, compiler, cancellation,
                mapOf(scope.ownerModuleId to image)) ?: return@image
            for (consumer in consumers) {
                val binding = consumersProof.singleOrNull { it.moduleId == consumer.scope.consumerModuleId } ?: return@image
                val module = consumer.project.buildModels.single { it.providerId == scope.buildModelProviderId }.modules.single()
                val environments = listOfNotNull(consumer.scope.javaSourceSetId, consumer.scope.kotlinSourceSetId)
                    .distinct().map { id ->
                        environment(context, scope.buildModelProviderId, module, module.sourceSets.single { it.id == id })
                            ?: return@image
                    }
                val outputs = environments.flatMap { it.compileClasspath }.filter {
                    it.moduleId == scope.ownerModuleId && it.dependencyScope in compileScopes && it.artifact == null
                }.map { snapshot.workspace.root.resolve(it.path).normalize() }.distinct()
                val observed = runCatching {
                    outputs.mapNotNull { output ->
                        KotlinUpstreamJavaDefinition.signatures(output, binary, identity).also { signature ->
                            if (signature == null && Files.isRegularFile(output, NOFOLLOW_LINKS)) return@image
                        }
                    }
                }.getOrNull() ?: return@image
                if (observed.size > 1 || observed.singleOrNull()?.let { it != signature } == true) return@image
                javaPaths += consumer.project.files.filter { it.languageId == "java" }.map { it.path }
                uses += javaMethodCalls(binding.java, identity)
                uses += binding.kotlin?.externalCallableUsages.orEmpty().filter {
                    it.jvmOwner == identity.ownerBinaryName && it.callableName == identity.memberName &&
                        it.jvmDescriptor == identity.descriptor && it.propertyAccess == null
                }.map { it.location }.filter { location ->
                    val text = paths[location.path]?.content ?: return@filter false
                    val line = text.lineSequence().drop(location.range.end.line).firstOrNull() ?: return@filter false
                    location.range.end.character <= line.length &&
                        line.substring(location.range.end.character).trimStart().startsWith('(')
                }
                hashes += binding.outputHash
            }
            graphProven = true
        } ?: return null
        if (!graphProven || cancellation.isCancellationRequested()) return null
        val ownerAnalysis = compiled.java ?: return null
        val declaration = MixedKotlinReadService.localJavaMethod(ownerAnalysis, javaPaths, identity)
            ?.takeIf { it == target.location } ?: return null
        uses += javaMethodCalls(ownerAnalysis, identity)
        uses.retainAll(uses.filter { selectsName(paths[it.path]?.content, it, identity.memberName) }.toSet())
        if (!selectsName(paths[declaration.path]?.content, declaration, identity.memberName) ||
            (uses + declaration).none { cursor.selects(it) }
        ) return null
        val locations = uses + listOfNotNull(declaration.takeIf { includeDeclaration })
        val payload = KotlinDraftAssist.referencePayload(snapshot, locations.toList(), limit, javaPaths) ?: return null
        return KotlinDraftAssistResult.Ready(
            payload.copy(javaMethodIdentity = identity),
            KotlinDraftAssist.hash(listOf(context.view.contextHash, snapshot.hash, compiled.outputHash,
                identity.toString(), toolchain.provenance.projectionHash, overlay?.overlayHash.orEmpty()) + hashes),
            null,
            mainDependencyScopes = consumers.map { consumer -> consumer.scope.let {
                KotlinDownstreamReferenceGraphScope(it.buildModelProviderId, it.ownerModuleId, it.ownerSourceSetId,
                    it.consumerModuleId, it.javaSourceSetId, it.kotlinSourceSetId, it.compileModuleIds)
            } },
        )
    }

    private fun javaMethodCalls(analysis: JdtJavaSemanticAnalysisResult?, identity: JdtJavaJvmIdentity): List<SourceLocation> =
        analysis?.invocations.orEmpty().filter {
            it.methodJvmIdentity == identity && !it.methodBindingRecovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING
        }.map { SourceLocation(it.path, it.nameRange) }

    private fun javaStaticFunctionReferences(analysis: JdtJavaSemanticAnalysisResult?) =
        analysis?.methodReferences.orEmpty().mapNotNull { reference ->
            val identity = reference.methodJvmIdentity?.takeIf(::isFunctionDefinition) ?: return@mapNotNull null
            val target = reference.staticTarget ?: return@mapNotNull null
            if (reference.recovered || reference.evidence != JdtJavaSemanticEvidence.JDT_BINDING) return@mapNotNull null
            SourceLocation(reference.path, target.nameRange) to identity
        }

    private fun proveGraphReferences(
        context: JavaBoundContext,
        declarationPath: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay? = null,
        functionIdentity: JdtJavaJvmIdentity? = null,
        functionCursor: SourceLocation? = null,
        snapshot: ProjectSnapshot = overlay?.providerSnapshot ?: context.snapshot,
        includeAliases: Boolean = false,
        includeCallableReferences: Boolean = false,
        includeJavaMethodReferences: Boolean = false,
        includeJavaDrafts: Boolean = false,
        select: (KotlinCompilerDiagnosticsResult.Available) -> Symbol?,
    ): GraphReferences? {
        val (library, consumers) = constructorDownstream(context, snapshot, declarationPath) ?: return null
        if (cancellation.isCancellationRequested()) return null
        val caller = functionCursor?.let { cursor ->
            consumers.singleOrNull { node ->
                node.project.files.any { it.path == cursor.path && it.languageId in setOf("kotlin", "java") }
            } ?: return null
        }
        val javaCaller = includeJavaMethodReferences && caller?.project?.files?.any {
            it.path == functionCursor?.path && it.languageId == "java"
        } == true
        if (overlay != null) {
            val anchor = functionCursor?.path ?: declarationPath
            val javaSources = when {
                includeJavaDrafts -> library.files + consumers.flatMap { it.project.files }
                javaCaller -> requireNotNull(caller).project.files
                else -> emptyList()
            }
            if (!qualifiesGraphOverlay(overlay, anchor, library, consumers, javaSources)) return null
        }
        val scopes = consumers.map { it.scope }
        val provider = scopes.first().buildModelProviderId
        val diagnostics = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation)
        val compiler = if (includeCallableReferences) diagnostics.withBinaryCallableReferences() else diagnostics
        var references: GraphReferences? = null
        compileConstructorLibrary(context, library, provider, compiler, cancellation, stageJavaSources = includeJavaDrafts) {
            jar, classes, javaJar, ownerJava, catalogue ->
            val ownerTarget = if (caller == null) {
                select(catalogue)?.takeIf { it.location.path == declarationPath } ?: return@compileConstructorLibrary
            } else null
            if (ownerTarget?.kind == Symbol.Kind.CLASS && consumers.size < 2) return@compileConstructorLibrary
            val image = ConstructorImage(listOf(jar) + listOfNotNull(javaJar), classes)
            val compiled = compileConstructorConsumers(context, consumers, compiler, cancellation,
                mapOf(scopes.first().ownerModuleId to image), stageJavaSources = overlay != null && (javaCaller || includeJavaDrafts))
                ?: return@compileConstructorLibrary
            val callerEvidence = caller?.let { node ->
                compiled.singleOrNull { it.moduleId == node.scope.consumerModuleId } ?: return@compileConstructorLibrary
            }
            val callerCompiler = callerEvidence?.kotlin
            val selectedFunction = if (functionCursor != null && caller != null && callerEvidence != null) {
                val language = caller.project.files.single { it.path == functionCursor.path }.languageId
                val identity = if (language == "java") {
                    val reference = if (includeJavaMethodReferences) javaStaticFunctionReferences(callerEvidence.java)
                        .singleOrNull { (site, _) -> functionCursor.selects(site) }?.second else null
                    reference ?: if (overlay == null) callerEvidence.java?.invocations.orEmpty().singleOrNull {
                        !it.methodBindingRecovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING &&
                            functionCursor.selects(SourceLocation(it.path, it.nameRange))
                    }?.methodJvmIdentity else null
                } else callerCompiler?.binaryReferenceAt(functionCursor)?.let(::callableIdentity)
                    ?: callerCompiler?.externalCallableUsages.orEmpty().filter {
                    it.propertyAccess == null && functionCursor.selects(it.location)
                }.map(::callableIdentity).distinct().singleOrNull()
                identity?.takeIf { isFunctionDefinition(it) && it.ownerBinaryName in classes } ?: return@compileConstructorLibrary
            } else functionIdentity ?: ownerTarget?.takeIf { it.kind == Symbol.Kind.FUNCTION }?.let { symbol ->
                val metadata = catalogue.declarations[symbol.id] ?: return@compileConstructorLibrary
                val identity = JdtJavaJvmIdentity(
                    JdtJavaJvmIdentityKind.CALLABLE, metadata.jvmOwner, metadata.jvmName, metadata.jvmDescriptor,
                )
                if (ownedTopLevelFunction(catalogue, identity)?.id != symbol.id) return@compileConstructorLibrary
                identity
            }
            val target = if (caller != null && selectedFunction != null) {
                ownedTopLevelFunction(catalogue, selectedFunction)
            } else ownerTarget
            if (target == null) return@compileConstructorLibrary
            val declaration = catalogue.declarations[target.id] ?: return@compileConstructorLibrary
            val binaryName = selectedFunction?.ownerBinaryName ?: declaration.jvmIdentity
            val identity = selectedFunction ?: JdtJavaJvmIdentity(
                JdtJavaJvmIdentityKind.TYPE, binaryName, "", "L${binaryName.replace('.', '/')};",
            )
            val calls = selectedFunction?.let { KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter()) }
            if (binaryName !in classes || KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(library, binaryName))
                return@compileConstructorLibrary
            val uses = mutableSetOf<SourceLocation>()
            val sourceNames = mutableMapOf<SourceLocation, String>()
            val draftTarget = overlay?.document(target.location.path)
            val changedDeclaration = draftTarget != null && context.snapshot.files.singleOrNull {
                it.path == target.location.path
            }?.content != draftTarget.content
            if (overlay != null && selectedFunction == null) {
                val constructors = catalogue.declarations.values.filter {
                    it.jvmOwner == binaryName && it.jvmName == "<init>"
                }.map { it.id }.toSet()
                val ownerSources = library.files.associate { it.path to it.content }
                uses += catalogue.usages.filter { use ->
                    (use.targetId == target.id || use.targetId in constructors) &&
                        selectsName(ownerSources[use.location.path], use.location, target.name)
                }.map { it.location }
            }
            for (consumer in consumers) {
                val scope = consumer.scope
                val evidence = compiled.singleOrNull { it.moduleId == scope.consumerModuleId } ?: return@compileConstructorLibrary
                val module = consumer.project.buildModels.single { it.providerId == provider }.modules.single()
                val environments = listOfNotNull(scope.javaSourceSetId, scope.kotlinSourceSetId).distinct().map { id ->
                    val sourceSet = module.sourceSets.single { it.id == id }
                    environment(context, provider, module, sourceSet) ?: return@compileConstructorLibrary
                }
                val outputs = environments.flatMap { it.compileClasspath }
                    .filter { it.moduleId == scope.ownerModuleId && it.dependencyScope in compileScopes && it.artifact == null }
                    .map { snapshot.workspace.root.resolve(it.path).normalize() }.distinct()
                val refusal = verifyVisibleDefinition(outputs, jar, identity)
                if (refusal != null && !(changedDeclaration && refusal.code == "kotlin.upstreamKotlinDefinitionStale"))
                    return@compileConstructorLibrary
                val local = consumer.project.files.associate { it.path to it.content }
                if (calls == null) {
                    val proven = graphTypeUses(evidence, identity)
                    if (proven.any { it.path !in local }) return@compileConstructorLibrary
                    uses += proven
                } else {
                    val proven = graphFunctionCalls(evidence, identity, local, calls, includeAliases, includeCallableReferences, includeJavaMethodReferences)
                        ?: return@compileConstructorLibrary
                    uses += proven.keys
                    sourceNames += proven.mapNotNull { (site, alias) -> alias?.let { site to it } }
                }
            }
            if (functionCursor != null && uses.none { functionCursor.selects(it) }) return@compileConstructorLibrary
            if (calls != null && (functionCursor != null || overlay != null || includeCallableReferences || includeJavaMethodReferences)) {
                val ownerSources = library.files.associate { it.path to it.content }
                val ownerCalls = catalogue.usages.filter { it.targetId == target.id }.map { it.location } +
                    javaMethodCalls(ownerJava, identity)
                uses += ownerCalls.filter { location ->
                    val content = ownerSources[location.path] ?: return@filter false
                    calls.directFunctionCall(content, location, identity.memberName)
                }
                if (includeJavaMethodReferences) uses += javaStaticFunctionReferences(ownerJava).mapNotNull { (site, binding) ->
                    site.takeIf { binding == identity && selectsName(ownerSources[site.path], site, target.name) }
                }
                if (includeCallableReferences) {
                    uses += catalogue.callableReferences.orEmpty().filter { reference ->
                        reference.targetId == target.id &&
                            selectsName(ownerSources[reference.location.path], reference.location, target.name)
                    }.map { it.location }
                }
            }
            references = GraphReferences(target.location, identity, uses, scopes.map { scope ->
                KotlinDownstreamReferenceGraphScope(
                    scope.buildModelProviderId, scope.ownerModuleId, scope.ownerSourceSetId,
                    scope.consumerModuleId, scope.javaSourceSetId, scope.kotlinSourceSetId, scope.compileModuleIds,
                )
            }, callerCompiler, sourceNames)
        } ?: return null
        return references
    }

    private fun graphFunctionCalls(
        evidence: ConstructorConsumerEvidence,
        identity: JdtJavaJvmIdentity,
        sources: Map<Path, String>,
        planner: KotlinJavaPublicTypeRenamePlanner,
        includeAliases: Boolean,
        includeCallableReferences: Boolean,
        includeJavaMethodReferences: Boolean = false,
    ): Map<SourceLocation, String?>? = buildMap {
        for (use in evidence.kotlin?.externalCallableUsages.orEmpty()) {
            if (use.jvmOwner != identity.ownerBinaryName || use.callableName != identity.memberName ||
                use.jvmDescriptor != identity.descriptor || use.propertyAccess != null
            ) continue
            val source = sources[use.location.path] ?: return null
            val spelling = functionCallSpelling(source, use, planner, includeAliases) ?: continue
            put(use.location, spelling.takeUnless { it == identity.memberName })
        }
        for (site in javaMethodCalls(evidence.java, identity)) {
            val source = sources[site.path] ?: return null
            if (planner.directFunctionCall(source, site, identity.memberName)) put(site, null)
        }
        if (includeJavaMethodReferences) for ((site, binding) in javaStaticFunctionReferences(evidence.java)) {
            if (binding == identity && selectsName(sources[site.path], site, identity.memberName)) put(site, null)
        }
        if (includeCallableReferences) for (reference in evidence.kotlin?.callableReferences.orEmpty()) {
            val binding = reference.binaryFunction?.takeIf { callableIdentity(it) == identity } ?: continue
            val source = sources[reference.location.path] ?: return null
            val spelling = referenceSpelling(source, reference.location)
            if (spelling == identity.memberName) put(reference.location, null)
            else if (includeAliases && binding.kotlinImportName != null) put(reference.location, spelling)
        }
    }

    private fun KotlinCompilerDiagnosticsResult.Available.binaryReferenceAt(cursor: SourceLocation) =
        callableReferences.orEmpty().singleOrNull { cursor.selects(it.location) }?.binaryFunction

    private fun callableIdentity(use: KotlinCompilerExternalCallableUsage) =
        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, use.jvmOwner, use.callableName, use.jvmDescriptor)

    private fun referenceSpelling(source: String, location: SourceLocation): String =
        source.substring(TextEdits.offsetOf(source, location.range.start), TextEdits.offsetOf(source, location.range.end))

    private fun functionCallSpelling(
        source: String,
        use: KotlinCompilerExternalCallableUsage,
        planner: KotlinJavaPublicTypeRenamePlanner,
        includeAliases: Boolean,
    ): String? {
        if (planner.directFunctionCall(source, use.location, use.callableName)) return use.callableName
        if (!includeAliases || use.kotlinImportHasReceiver) return null
        val imported = use.kotlinImportName ?: return null
        val spelling = referenceSpelling(source, use.location)
        if (!spelling.matches(Regex("""[\p{L}_][\p{L}\p{N}_]*""")) ||
            !planner.directFunctionCall(source, use.location, spelling)
        ) return null
        val directive = Regex("""(?m)^\h*import\h+${Regex.escape(imported)}\h+as\h+${Regex.escape(spelling)}\h*(?://[^\r\n]*)?\r?$""")
        return spelling.takeIf { directive.containsMatchIn(source) }
    }

    private fun graphTypeUses(evidence: ConstructorConsumerEvidence, type: JdtJavaJvmIdentity): Set<SourceLocation> {
        fun JdtJavaJvmIdentity?.isConstructor() = this?.kind == JdtJavaJvmIdentityKind.CALLABLE &&
            ownerBinaryName == type.ownerBinaryName && memberName == "<init>"
        return buildSet {
            evidence.kotlin?.let { kotlin ->
                addAll(kotlin.externalTypeUsages.filter { it.jvmBinaryName == type.ownerBinaryName }.map { it.location })
                addAll(kotlin.externalCallableUsages.filter {
                    it.jvmOwner == type.ownerBinaryName && it.callableName == "<init>"
                }.map { it.location })
            }
            evidence.java?.let { java ->
                addAll(java.bindingUses.filter { it.jvmIdentity == type && it.isKotlinBinaryOwner && !it.recovered }
                    .map { SourceLocation(it.path, it.sourceRange) })
                addAll(java.invocations.filter { !it.methodBindingRecovered && it.methodJvmIdentity.isConstructor() }
                    .map { SourceLocation(it.path, it.nameRange) })
            }
        }
    }

    data class JavaTypeSelection(val identity: JdtJavaJvmIdentity, val evidence: Evidence)

    fun javaTypeAtReference(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): JavaTypeSelection? {
        val pair = scopedPair(context, snapshot, cursor.path, fromConsumer = true, javaCaller = true) ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withPropertyNavigation()
        var selection: JavaTypeSelection? = null
        compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            val compiled = compileMixedConsumer(context, pair, compiler, jar, classes, cancellation) { kotlin, java, conflicts ->
                if (java.warnings.isNotEmpty()) return@compileMixedConsumer
                val typeUses = java.bindingUses.filter {
                    !it.recovered && it.isKotlinBinaryOwner && cursor.selects(SourceLocation(it.path, it.sourceRange))
                }.mapNotNull { it.jvmIdentity?.takeIf { identity -> identity.kind == JdtJavaJvmIdentityKind.TYPE } }.distinct()
                val constructors = java.invocations.filter {
                    !it.methodBindingRecovered && cursor.selects(SourceLocation(it.path, it.nameRange))
                }.mapNotNull { it.methodJvmIdentity?.takeIf { identity -> identity.memberName == "<init>" } }.distinct()
                val constructor = constructors.singleOrNull()
                if (constructors.size > 1 || constructors.isNotEmpty() && constructor?.descriptor != CONSTRUCTOR)
                    return@compileMixedConsumer
                val owner = (constructor?.ownerBinaryName ?: typeUses.singleOrNull()?.ownerBinaryName)
                    ?.takeIf { it in classes && it !in conflicts && !pair.competingClass(it) } ?: return@compileMixedConsumer
                if (typeUses.any { it.ownerBinaryName != owner }) return@compileMixedConsumer
                val type = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
                val initializer = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, "<init>", CONSTRUCTOR)
                if (verifyVisibleCallable(pair.visibleOutputs, jar, initializer) != null) return@compileMixedConsumer
                val target = ownedClass(catalogue, owner) ?: return@compileMixedConsumer
                val uses = consumerTypeBindings(kotlin, java, type) ?: return@compileMixedConsumer
                val locations = if (constructor == null) uses.javaTypes else uses.javaConstructors
                if (locations.none { cursor.selects(it) }) return@compileMixedConsumer
                val bindings = KotlinJavaPublicTypeRenamePlanner.SavedBindings(
                    target.location, uses.kotlinTypes, uses.javaTypes, CONSTRUCTOR, uses.kotlinConstructors, uses.javaConstructors,
                )
                if (!bindings.closes(snapshot, target.name)) return@compileMixedConsumer
                selection = JavaTypeSelection(constructor ?: type, Evidence(bindings, pair.scope))
            }
            if (!compiled) selection = null
        } ?: return null
        return selection
    }

    data class ReferenceSelection(
        val symbol: Symbol,
        val declaration: KotlinCompilerDeclarationEvidence,
        val access: KotlinCompilerPropertyAccess? = null,
    )

    fun typeOrPropertyAtReference(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): ReferenceSelection? {
        val pair = scopedPair(context, context.snapshot, cursor.path, fromConsumer = true) ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withPropertyNavigation()
        val planner = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter(compiler))
        var selection: ReferenceSelection? = null
        compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            val consumer = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar)).clean()
            val binding = consumer?.let { definitionBinding(it, cursor, classes) }
            if (binding != null) {
                val owner = binding.ownerBinaryName
                if (pair.competingClass(owner) ||
                    consumer.externalTypeUsages.any { cursor.selects(it.location) && it.jvmBinaryName != owner }
                ) return@compileLibrary
                val symbol = ownedClass(catalogue, owner) ?: return@compileLibrary
                val declaration = catalogue.declarations[symbol.id] ?: return@compileLibrary
                selection = ReferenceSelection(symbol, declaration)
                return@compileLibrary
            }
            val compiled = compileMixedConsumer(context, pair, compiler, jar, classes, cancellation) { kotlin, _, conflicts ->
                val use = kotlin.externalCallableUsages.filter {
                    it.propertyAccess != null && cursor.selects(it.location)
                }.distinct().singleOrNull()?.takeIf {
                    it.jvmOwner in classes && it.jvmOwner !in conflicts && !pair.competingClass(it.jvmOwner)
                } ?: return@compileMixedConsumer
                selection = propertyAtAccess(context.snapshot, catalogue, planner, use)
            }
            if (!compiled) selection = null
        } ?: return null
        return selection
    }

    private fun propertyAtAccess(
        snapshot: ProjectSnapshot,
        library: KotlinCompilerDiagnosticsResult.Available,
        planner: KotlinJavaPublicTypeRenamePlanner,
        use: KotlinCompilerExternalCallableUsage,
    ): ReferenceSelection? {
        val access = use.propertyAccess?.takeIf {
            it == KotlinCompilerPropertyAccess.READ || it == KotlinCompilerPropertyAccess.WRITE
        } ?: return null
        val getter = KotlinPublicJvmAccessorRole.GETTER
        if (use.jvmDescriptor != getter.descriptor) return null
        return library.symbols?.symbols.orEmpty().asSequence().mapNotNull { symbol ->
            if (symbol.kind != Symbol.Kind.PROPERTY ||
                getter.prefix + symbol.name.replaceFirstChar(Char::uppercaseChar) != use.callableName
            ) return@mapNotNull null
            val declaration = library.declarations[symbol.id] ?: return@mapNotNull null
            val kind = declaration.plainPropertyKind?.takeIf {
                it.isTopLevel && (access != KotlinCompilerPropertyAccess.WRITE || it.isMutable)
            } ?: return@mapNotNull null
            if (!selectsName(snapshot, use.location, symbol.name) ||
                planner.propertyDeclaration(snapshot, library, symbol.location.path, use.jvmOwner, symbol.name, kind) != symbol
            ) return@mapNotNull null
            ReferenceSelection(symbol, declaration, access)
        }.singleOrNull()
    }

    data class FunctionSelection(
        val symbol: Symbol,
        val declaration: KotlinCompilerDeclarationEvidence,
        val evidence: Evidence?,
    )

    fun proveFunction(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        declarationPath: Path,
        identity: JdtJavaJvmIdentity,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Evidence? {
        val pair = scopedPair(context, snapshot, declarationPath, fromConsumer = false) ?: return null
        return inspectFunction(context, snapshot, pair, toolchain, cancellation) { _, _, _ -> identity }
            ?.takeIf { it.symbol.location.path == declarationPath }?.evidence
    }

    fun functionAtCall(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): FunctionSelection? {
        val snapshot = context.snapshot
        val pair = scopedPair(context, snapshot, cursor.path, fromConsumer = true) ?: return null
        val source = pair.application.files.singleOrNull { it.path == cursor.path && it.languageId == "kotlin" } ?: return null
        return inspectFunction(context, snapshot, pair, toolchain, cancellation) { kotlin, _, planner ->
            val use = kotlin.externalCallableUsages.distinct().singleOrNull { cursor.selects(it.location) }
                ?: return@inspectFunction null
            if (!planner.directFunctionCall(source.content, use.location, use.callableName)) return@inspectFunction null
            JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, use.jvmOwner, use.callableName, use.jvmDescriptor)
        }
    }

    fun javaFunctionAtCall(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): FunctionSelection? {
        val pair = scopedPair(context, snapshot, cursor.path, fromConsumer = true, javaCaller = true) ?: return null
        val source = pair.application.files.singleOrNull { it.path == cursor.path && it.languageId == "java" } ?: return null
        return inspectFunction(context, snapshot, pair, toolchain, cancellation, forJavaDefinition = true) { _, java, planner ->
            val use = java.invocations.filter {
                !it.methodBindingRecovered && cursor.selects(SourceLocation(it.path, it.nameRange))
            }.singleOrNull() ?: return@inspectFunction null
            val identity = use.methodJvmIdentity ?: return@inspectFunction null
            identity.takeIf { planner.directFunctionCall(source.content, SourceLocation(use.path, use.nameRange), it.memberName) }
        }
    }

    private fun inspectFunction(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        pair: ScopedPair,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        forJavaDefinition: Boolean = false,
        select: (KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, KotlinJavaPublicTypeRenamePlanner) -> JdtJavaJvmIdentity?,
    ): FunctionSelection? {
        if (pair.application.files.none { it.languageId == "java" }) return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withPropertyNavigation()
        val planner = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter(compiler))
        var result: FunctionSelection? = null
        compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            if (classes.any(pair::competingClass)) return@compileLibrary
            val compiled = compileMixedConsumer(context, pair, compiler, jar, classes, cancellation) { kotlin, java, conflicts ->
                if (java.warnings.isNotEmpty()) return@compileMixedConsumer
                val identity = select(kotlin, java, planner)?.takeIf { it.ownerBinaryName in classes && it.ownerBinaryName !in conflicts }
                    ?: return@compileMixedConsumer
                if (forJavaDefinition && verifyVisibleCallable(pair.visibleOutputs, jar, identity, publicStaticRequired = true) != null)
                    return@compileMixedConsumer
                val owner = identity.ownerBinaryName
                val name = identity.memberName
                val target = catalogue.symbols?.symbols.orEmpty().singleOrNull { symbol ->
                    val declaration = catalogue.declarations[symbol.id] ?: return@singleOrNull false
                    symbol.kind == Symbol.Kind.FUNCTION && symbol.name == name &&
                        (!forJavaDefinition || declaration.jvmOwner == owner && declaration.jvmDescriptor == identity.descriptor)
                } ?: return@compileMixedConsumer
                val source = pair.library.files.singleOrNull { it.path == target.location.path } ?: return@compileMixedConsumer
                val declaration = catalogue.declarations[target.id] ?: return@compileMixedConsumer
                if (!planner.plainPublicFunctionDeclaration(source.content, target, declaration, identity)) return@compileMixedConsumer
                val libraryUses = catalogue.usages.filter { it.targetId == target.id }.map { it.location }
                val kotlinCalls = kotlin.externalCallableUsages.filter {
                    it.jvmOwner == owner && it.callableName == name && it.jvmDescriptor == identity.descriptor
                }.map { it.location }.toSet()
                val javaCalls = java.invocations.filter { !it.methodBindingRecovered && it.methodJvmIdentity == identity }
                    .map { SourceLocation(it.path, it.nameRange) }.toSet()
                val bindings = if (forJavaDefinition) {
                    // A read needs an exact selected call and declaration. The mutation checks
                    // closure independently, including any homonyms and other overloads.
                    KotlinJavaPublicTypeRenamePlanner.SavedBindings(target.location, kotlinCalls + libraryUses, javaCalls, null)
                } else if (kotlinCalls.isEmpty()) null else {
                    planner.directFunctionBindings(snapshot, target.location, kotlinCalls + libraryUses, javaCalls, name)
                }
                result = FunctionSelection(target, declaration, bindings?.let { Evidence(it, pair.scope) })
            }
            if (!compiled) result = null
        } ?: return null
        return result
    }

    data class PropertyEvidence(
        val bindings: KotlinJavaPublicTypeRenamePlanner.SavedPropertyBindings,
        val scope: KotlinDownstreamMainReferenceScope,
    )

    fun proveProperty(
        context: JavaBoundContext, snapshot: ProjectSnapshot, declarationPath: Path,
        owner: String, name: String, kind: KotlinPlainPropertyKind, accessors: List<JdtJavaJvmIdentity>,
        closedNames: Set<String>, toolchain: KotlinSemanticToolchain, cancellation: SemanticCancellationToken,
    ): PropertyEvidence? {
        val pair = scopedPair(context, snapshot, declarationPath, fromConsumer = false) ?: return null
        if (pair.application.files.none { it.languageId == "java" } || pair.competingClass(owner)) return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withPropertyNavigation()
        var bindings: KotlinJavaPublicTypeRenamePlanner.SavedPropertyBindings? = null
        val library = compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            if (owner !in classes || classes.any(pair::competingClass)) return@compileLibrary
            val compiled = compileMixedConsumer(context, pair, compiler, jar, setOf(owner), cancellation) { kotlin, java, conflicts ->
                if (conflicts.isNotEmpty()) return@compileMixedConsumer
                bindings = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter(compiler)).propertyBindings(
                    snapshot, declarationPath, owner, name, kind, accessors, closedNames, catalogue, java, kotlin,
                )
            }
            if (!compiled) bindings = null
        } ?: return null
        if (library.symbols == null) return null
        return bindings?.let { PropertyEvidence(it, pair.scope) }
    }

    fun compileConstructorCallers(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        declarationPath: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureConsumerKotlin: Boolean = false,
    ): KotlinSavedLocalInitializerAuthority.Compilation? {
        if (captureConsumerKotlin) {
            val graph = returnGraph(context, snapshot, declarationPath)
            if (graph != null) return compileReturnGraph(context, graph, toolchain, cancellation)
        }
        val (librarySnapshot, consumers) = constructorDownstream(context, snapshot, declarationPath) ?: return null
        val scopes = consumers.map { it.scope }
        val provider = scopes.first().buildModelProviderId
        val sources = librarySnapshot.files + consumers.flatMap { it.project.files }
        if (sources.map { it.path }.toSet().size != sources.size) return null
        val javaPaths = sources.filter { it.languageId == "java" }.map { it.path }.toSet()
        val compiler = KotlinCompilerDiagnostics(toolchain).withInitializerExpressions().withCancellation(cancellation)
            .let { if (captureConsumerKotlin) it.withBinaryCallableReferences().withImportBindings() else it }
        var evidence: List<ConstructorConsumerEvidence>? = null
        var libraryJava: JdtJavaSemanticAnalysisResult? = null
        val library = compileConstructorLibrary(context, librarySnapshot, provider, compiler, cancellation) {
                jar, classes, javaJar, bindings, _ ->
            if (classes.isEmpty() || classes.any {
                    KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(librarySnapshot, it)
                }) return@compileConstructorLibrary
            libraryJava = bindings
            val original = ConstructorImage(listOf(jar) + listOfNotNull(javaJar), classes)
            evidence = compileConstructorConsumers(context, consumers, compiler, cancellation,
                mapOf(scopes.first().ownerModuleId to original))
        } ?: return null
        val applications = evidence ?: return null
        val hashes = listOfNotNull(library.javaOutputHash) + applications.map { it.outputHash }
        val outputHash = if (hashes.size == 1) hashes.single() else MessageDigest.getInstance("SHA-256")
            .digest(hashes.joinToString("").toByteArray(Charsets.US_ASCII)).joinToString("") { "%02x".format(it) }
        val consumerKotlin = if (captureConsumerKotlin) consumers.filter { it.scope.kotlinSourceSetId != null }.map { consumer ->
            val model = applications.singleOrNull { it.moduleId == consumer.scope.consumerModuleId }?.kotlin ?: return null
            val paths = consumer.project.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
            KotlinSavedLocalInitializerAuthority.ConsumerKotlin(model, paths)
        } else emptyList()
        return KotlinSavedLocalInitializerAuthority.Compilation(library.value, outputHash,
            java = listOfNotNull(libraryJava) + applications.mapNotNull { it.java }, localJavaPaths = javaPaths,
            downstreamScopes = scopes, consumerKotlin = consumerKotlin)
    }

    private data class ReturnGraph(
        val ownerId: String,
        val nodes: List<ConstructorConsumer>,
        val dependents: List<ConstructorConsumer>,
    )

    private fun returnGraph(
        context: JavaBoundContext, snapshot: ProjectSnapshot, path: Path, includeDirect: Boolean = false,
    ): ReturnGraph? {
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            !it.generated && it.providerId == kotlinModel.providerId
        } ?: return null
        val provider = owner.module.attributes["baseModelProvider"] ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.status == BuildModelStatus.AVAILABLE &&
                provider in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val library = mainScope(model, owner.module, owner.sourceSet) ?: return null
        val modules = constructorModules(model, kotlinModel)
        val libraryModule = modules.singleOrNull { it.module.id == library.module.id } ?: return null
        val visibility = ProductionCompileVisibility(context, model, modules, snapshot.workspace.root)
        val dependents = modules.filter { candidate ->
            if (candidate == libraryModule) return@filter false
            val env = environment(context, provider, candidate.module, candidate.java) ?: return@filter false
            visibility.visible(env, candidate, libraryModule)
        }
        if (dependents.isEmpty()) return null
        val subjects = listOf(libraryModule) + dependents
        val graphDependencies = linkedMapOf<ConstructorModule, List<ConstructorModule>>()
        val pending = ArrayDeque(subjects)
        while (pending.isNotEmpty()) {
            val module = pending.removeFirst()
            if (module in graphDependencies) continue
            val inputs = visibility.dependencies(module) ?: return null
            graphDependencies[module] = inputs
            pending.addAll(inputs.filterNot(graphDependencies::containsKey))
        }
        if (!includeDirect && graphDependencies.size == subjects.size) return null
        val ownerId = libraryModule.module.id
        val nodes = graphDependencies.map { (module, inputs) ->
            val project = projectCompileConsumer(context, snapshot, model, kotlinModel, module, inputs) ?: return null
            ConstructorConsumer(project, KotlinSavedConstructorJavaCallers.DownstreamScope(
                provider, ownerId, library.baseKotlin.id, module.module.id, module.java.id,
                module.kotlin.singleOrNull()?.baseKotlin?.id, inputs.map { it.module.id },
            ))
        }
        val files = nodes.flatMap { it.project.files }.map { it.path }
        if (files.size != files.toSet().size) return null
        val dependentIds = dependents.map { it.module.id }.toSet()
        return ReturnGraph(ownerId, nodes, nodes.filter { it.scope.consumerModuleId in dependentIds })
    }

    private fun compileReturnGraph(
        context: JavaBoundContext,
        graph: ReturnGraph,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedLocalInitializerAuthority.Compilation? {
        context.authority.requireCurrent()
        val compiler = KotlinCompilerDiagnostics(toolchain).withInitializerExpressions().withCancellation(cancellation)
            .withBinaryCallableReferences().withImportBindings()
        val ids = graph.nodes.map { it.scope.consumerModuleId }.toSet()
        var outputHash: String? = null
        val compiled = compileConstructorConsumers(context, graph.nodes, compiler, cancellation, emptyMap(),
            selectedDependencies = ids, verifyBootstrap = true,
        ) { images ->
            if (images.keys != ids) return@compileConstructorConsumers
            val hashes = images.toSortedMap().values.flatMap { image ->
                image.jars.map { ClasspathEvidence.fingerprint(it, ClasspathEvidenceKind.ENTRY) }
            }
            outputHash = MessageDigest.getInstance("SHA-256")
                .digest(hashes.joinToString("").toByteArray(Charsets.US_ASCII))
                .joinToString("") { "%02x".format(it) }
        } ?: return null
        context.authority.requireCurrent()
        val owner = compiled.singleOrNull { it.moduleId == graph.ownerId }?.kotlin ?: return null
        val consumerKotlin = graph.nodes.filter { it.scope.consumerModuleId != graph.ownerId && it.scope.kotlinSourceSetId != null }
            .map { node ->
                val model = compiled.singleOrNull { it.moduleId == node.scope.consumerModuleId }?.kotlin ?: return null
                val paths = node.project.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
                KotlinSavedLocalInitializerAuthority.ConsumerKotlin(model, paths)
            }
        return KotlinSavedLocalInitializerAuthority.Compilation(owner, outputHash ?: return null,
            java = compiled.mapNotNull { it.java },
            localJavaPaths = graph.nodes.flatMap { it.project.files }.filter { it.languageId == "java" }.map { it.path }.toSet(),
            downstreamScopes = graph.dependents.map { it.scope }, consumerKotlin = consumerKotlin)
    }

    private fun qualifiesGraphOverlay(
        overlay: ImmutableEditorOverlay,
        anchor: Path,
        library: ProjectSnapshot,
        consumers: List<ConstructorConsumer>,
        javaSources: List<SourceFile>,
    ): Boolean {
        val kotlinPaths = (library.files + consumers.flatMap { it.project.files })
            .filter { it.languageId == "kotlin" }.mapTo(mutableSetOf()) { it.path }
        val javaPaths = javaSources
            .filter { it.languageId == "java" }.mapTo(mutableSetOf()) { it.path }
        return overlay.document(anchor) != null && overlay.documents.all { it.path in kotlinPaths || it.path in javaPaths }
    }

    internal data class ReturnChangeSelection(
        val declaration: SourceLocation,
        val call: SourceLocation,
        val compilation: KotlinSavedLocalInitializerAuthority.Compilation,
    )

    internal fun returnChangeSelection(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): ReturnChangeSelection? {
        context.authority.requireCurrent()
        val snapshot = context.snapshot
        var match: ReturnChangeSelection? = null
        for ((_, path) in constructorOwners(snapshot)) {
            if (cancellation.isCancellationRequested()) return null
            val graph = returnGraph(context, snapshot, path)
            val consumers = if (graph != null) graph.dependents else
                constructorDownstream(context, snapshot, path, cursor.path)?.second ?: continue
            if (consumers.none { consumer ->
                    consumer.project.files.any { it.path == cursor.path && it.languageId == "kotlin" }
                }) continue
            // The search above only identifies a possible owner. The mutation needs every
            // dependent production module, including ones unrelated to the selected caller.
            val compilation = if (graph != null) compileReturnGraph(context, graph, toolchain, cancellation) else
                compileConstructorCallers(context, snapshot, path, toolchain, cancellation,
                    captureConsumerKotlin = true)
            if (compilation == null) continue
            context.authority.requireCurrent()
            val library = compilation.value ?: continue
            val consumer = compilation.consumerKotlin.singleOrNull { cursor.path in it.paths }?.model ?: continue
            val use = consumer.externalCallableUsages.singleOrNull {
                cursor.selects(it.location) && it.location in consumer.directExternalCalls
            } ?: continue
            val declaration = library.symbols?.symbols.orEmpty().singleOrNull { symbol ->
                val metadata = library.declarations[symbol.id] ?: return@singleOrNull false
                symbol.kind == Symbol.Kind.FUNCTION && metadata.visibility == KotlinDeclarationVisibility.PUBLIC &&
                    metadata.jvmOwner == use.jvmOwner && metadata.jvmName == use.callableName &&
                    metadata.jvmDescriptor == use.jvmDescriptor
            }?.location ?: continue
            if (match != null) return null
            match = ReturnChangeSelection(declaration, use.location, compilation)
        }
        context.authority.requireCurrent()
        return match
    }

    fun transitiveFunctionDefinition(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeJavaMethodReferences: Boolean = false,
        includeNamedFunctions: Boolean = false,
        overlay: ImmutableEditorOverlay? = null,
    ): KotlinUpstreamDefinition? {
        val source = snapshot.files.singleOrNull { it.path == cursor.path && it.languageId == "java" } ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withPropertyNavigation().withCancellation(cancellation)
        val planner = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter(compiler))
        val definitions = mutableListOf<KotlinUpstreamDefinition.Available>()
        for ((_, path) in constructorOwners(snapshot)) {
            if (cancellation.isCancellationRequested()) return null
            if (overlay == null) {
                val graph = returnGraph(context, snapshot, path, includeDirect = includeNamedFunctions)
                when (val definition = graph?.let {
                    graphJavaFunctionDefinition(context, snapshot, it, cursor, source.content, compiler, planner, cancellation, includeNamedFunctions)
                }) {
                    is KotlinUpstreamDefinition.Available -> {
                        definitions += definition
                        continue
                    }
                    is KotlinUpstreamDefinition.Refused -> return definition
                    else -> Unit
                }
            }
            val (library, consumers) = constructorDownstream(context, snapshot, path, cursor.path) ?: continue
            val selected = consumers.singleOrNull { node -> node.project.files.any { it.path == cursor.path } } ?: continue
            if (overlay != null && !qualifiesGraphOverlay(overlay, cursor.path, library, consumers, selected.project.files)) continue
            val scope = selected.scope
            if (scope.compileModuleIds.size < 2 && !includeJavaMethodReferences) continue
            val provider = scope.buildModelProviderId
            val module = selected.project.buildModels.single { it.providerId == provider }.modules.single()
            val set = module.sourceSets.single { it.id == scope.javaSourceSetId }
            val visibleOutputs = environment(context, provider, module, set)?.compileClasspath.orEmpty()
                .filter { it.moduleId == scope.ownerModuleId && it.dependencyScope in compileScopes && it.artifact == null }
                .map { snapshot.workspace.root.resolve(it.path).normalize() }
            var selectedIdentity: JdtJavaJvmIdentity? = null
            var selectedMethodReference = false
            var failure: MixedKotlinReadResult.Refused? = null
            val result = compileConstructorLibrary(context, library, provider, compiler, cancellation) { jar, classes, javaJar, _, _ ->
                if (classes.isEmpty() || classes.any { KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(library, it) }) {
                    return@compileConstructorLibrary
                }
                val images = mapOf(scope.ownerModuleId to ConstructorImage(listOf(jar) + listOfNotNull(javaJar), classes))
                val compiled = compileConstructorConsumers(context, consumers, compiler, cancellation, images,
                    stageJavaSources = overlay != null)
                    ?: return@compileConstructorLibrary
                val analyses = compiled.mapNotNull { it.java }
                val methodReference = if (includeJavaMethodReferences) analyses.flatMap(::javaStaticFunctionReferences)
                    .singleOrNull { (site, binding) -> cursor.selects(site) && selectsName(source.content, site, binding.memberName) }
                else null
                val identity = if (methodReference != null) {
                    selectedMethodReference = true
                    methodReference.second
                } else {
                    if (overlay != null || scope.compileModuleIds.size < 2) return@compileConstructorLibrary
                    val invocation = analyses.flatMap { it.invocations }.singleOrNull {
                        !it.methodBindingRecovered && cursor.selects(SourceLocation(it.path, it.nameRange))
                    } ?: return@compileConstructorLibrary
                    val binding = invocation.methodJvmIdentity ?: return@compileConstructorLibrary
                    if (!planner.directFunctionCall(source.content, SourceLocation(invocation.path, invocation.nameRange), binding.memberName)) {
                        return@compileConstructorLibrary
                    }
                    binding
                }
                if (!isFunctionDefinition(identity) || identity.ownerBinaryName !in classes) return@compileConstructorLibrary
                failure = verifyVisibleCallable(visibleOutputs, jar, identity, publicStaticRequired = true)
                selectedIdentity = identity
            } ?: continue
            val identity = selectedIdentity ?: continue
            val declaration = ownedTopLevelFunction(result.value, identity) ?: continue
            val captured = overlay?.document(declaration.location.path) != null
            failure?.let {
                if (!captured || it.code != "kotlin.upstreamKotlinDefinitionStale")
                    return KotlinUpstreamDefinition.Refused(it.code, it.message)
            }
            val origin = if (captured) KotlinUpstreamDefinitionOrigin.KOTLIN_DRAFT else KotlinUpstreamDefinitionOrigin.KOTLIN_SOURCE
            definitions += KotlinUpstreamDefinition.Available(declaration.location, identity, origin,
                javaMethodReference = selectedMethodReference)
        }
        return when {
            definitions.size > 1 -> KotlinUpstreamDefinition.Refused("kotlin.upstreamKotlinDefinitionAmbiguous",
                "The upstream Kotlin function has competing source declarations")
            else -> definitions.singleOrNull()
        }
    }

    private fun graphJavaFunctionDefinition(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        graph: ReturnGraph,
        cursor: SourceLocation,
        source: String,
        compiler: KotlinCompilerDiagnostics,
        planner: KotlinJavaPublicTypeRenamePlanner,
        cancellation: SemanticCancellationToken,
        includeNamedFunctions: Boolean,
    ): KotlinUpstreamDefinition? {
        val consumer = graph.dependents.singleOrNull { node -> node.project.files.any { it.path == cursor.path } } ?: return null
        val scope = consumer.scope
        val provider = scope.buildModelProviderId
        val module = consumer.project.buildModels.single { it.providerId == provider }.modules.single()
        val set = module.sourceSets.single { it.id == scope.javaSourceSetId }
        val visibleOutputs = environment(context, provider, module, set)?.compileClasspath.orEmpty()
            .filter { it.moduleId == graph.ownerId && it.dependencyScope in compileScopes && it.artifact == null }
            .map { snapshot.workspace.root.resolve(it.path).normalize() }
        var result: KotlinUpstreamDefinition? = null
        compileConstructorConsumers(context, graph.nodes, compiler, cancellation, emptyMap(),
            selectedDependencies = setOf(graph.ownerId, scope.consumerModuleId), verifyBootstrap = true,
        ) { images ->
            val owner = images[graph.ownerId] ?: return@compileConstructorConsumers
            val target = images[scope.consumerModuleId]?.javaBindings ?: return@compileConstructorConsumers
            val use = target.invocations.singleOrNull {
                !it.methodBindingRecovered && cursor.selects(SourceLocation(it.path, it.nameRange))
            } ?: return@compileConstructorConsumers
            val identity = use.methodJvmIdentity?.takeIf {
                it.ownerBinaryName in owner.classes && isFunctionDefinition(it)
            } ?: return@compileConstructorConsumers
            if (!planner.directFunctionCall(source, SourceLocation(use.path, use.nameRange), identity.memberName))
                return@compileConstructorConsumers
            val catalogue = owner.kotlinCatalogue ?: return@compileConstructorConsumers
            val named = if (includeNamedFunctions) ownedNamedFunction(snapshot, catalogue, identity) else null
            val declaration = named ?: ownedTopLevelFunction(catalogue, identity) ?: return@compileConstructorConsumers
            val archive = owner.jars.singleOrNull() ?: return@compileConstructorConsumers
            val refusal = verifyVisibleCallable(visibleOutputs, archive, identity, publicStaticRequired = true)
            result = if (refusal == null) KotlinUpstreamDefinition.Available(
                declaration.location, identity, KotlinUpstreamDefinitionOrigin.KOTLIN_SOURCE,
                kotlinSourceName = named?.name,
            ) else KotlinUpstreamDefinition.Refused(refusal.code, refusal.message)
        } ?: return null
        context.authority.requireCurrent()
        return result
    }

    private fun constructorOwners(snapshot: ProjectSnapshot): Sequence<Pair<String, Path>> {
        return snapshot.files.asSequence().filter { it.languageId == "kotlin" }.mapNotNull { file ->
            val owner = snapshot.owningBuildSourceRoots(file.path).singleOrNull {
                !it.generated && it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID
            } ?: return@mapNotNull null
            val base = snapshot.buildModels.singleOrNull {
                it.providerId == owner.module.attributes["baseModelProvider"]
            } ?: return@mapNotNull null
            if (mainScope(base, owner.module, owner.sourceSet) == null) return@mapNotNull null
            owner.module.id to file.path
        }.distinctBy { it.first }
    }

    private data class ConstructorConsumerEvidence(
        val moduleId: String,
        val outputHash: String,
        val java: JdtJavaSemanticAnalysisResult? = null,
        val kotlin: KotlinCompilerDiagnosticsResult.Available? = null,
    )

    private data class ConstructorImage(
        val jars: List<Path>,
        val classes: Set<String>,
        val importMembers: Map<String, Set<JdtJavaJvmIdentity>> = emptyMap(),
        val kotlinCatalogue: KotlinCompilerDiagnosticsResult.Available? = null,
        val javaClasses: Set<String> = emptySet(),
        val javaBindings: JdtJavaSemanticAnalysisResult? = null,
    )

    internal data class MoveGraphImage(
        val catalogues: List<KotlinCompilerDiagnosticsResult.Available>,
        val java: List<JdtJavaSemanticAnalysisResult>,
        val classpath: List<Path>,
        val outputHashes: List<String>,
    )

    private data class MoveGraph(
        val ownerId: String,
        val nodes: List<ConstructorConsumer>,
        val tests: List<ConstructorConsumer>,
    )

    private fun moveGraph(context: JavaBoundContext, snapshot: ProjectSnapshot, declarationPath: Path): MoveGraph? {
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val owner = snapshot.owningBuildSourceRoots(declarationPath).singleOrNull {
            !it.generated && it.providerId == kotlinModel.providerId
        } ?: return null
        val provider = owner.module.attributes["baseModelProvider"] ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.status == BuildModelStatus.AVAILABLE &&
                provider in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val selected = mainScope(model, owner.module, owner.sourceSet) ?: return null
        val modules = constructorModules(model, kotlinModel)
        val visibility = ProductionCompileVisibility(context, model, modules, snapshot.workspace.root)
        val ownerId = selected.module.id
        val nodes = modules.mapNotNull { module ->
            val roots = module.java.sourceRoots + module.kotlin.flatMap { it.kotlin.sourceRoots }
            if (snapshot.files.none { file -> roots.any(file.path::startsWith) }) return@mapNotNull null
            val dependencies = visibility.dependencies(module) ?: return null
            val project = projectCompileConsumer(context, snapshot, model, kotlinModel, module, dependencies) ?: return null
            ConstructorConsumer(project, KotlinSavedConstructorJavaCallers.DownstreamScope(
                provider, ownerId, selected.baseKotlin.id, module.module.id, module.java.id,
                module.kotlin.singleOrNull()?.baseKotlin?.id, dependencies.map { it.module.id },
            ))
        }
        val selectedNode = nodes.singleOrNull { it.scope.consumerModuleId == ownerId } ?: return null
        val tests = modules.flatMap { module ->
            val javaSets = module.module.sourceSets.filter { it.kind == SourceSetKind.TEST }
            javaSets.mapNotNull { java ->
                val projection = kotlinModel.modules.singleOrNull {
                    it.attributes["baseModelProvider"] == provider && it.attributes["baseModuleId"] == module.module.id
                }
                val matching = projection?.sourceSets.orEmpty().filter {
                    it.id == java.id || provider == "maven-effective-v1" &&
                        module.module.sourceSets.singleOrNull { base -> base.id == it.id }?.attributes?.get("visibility") == "test" &&
                        it.outputDirectories.isNotEmpty() && it.outputDirectories.toSet() == java.outputDirectories.toSet()
                }
                val files = snapshot.files.filter { file ->
                    when (file.languageId) {
                        "java" -> java.sourceRoots.any(file.path::startsWith)
                        "kotlin" -> matching.any { set -> set.sourceRoots.any(file.path::startsWith) }
                        else -> false
                    }
                }
                if (files.isEmpty()) return@mapNotNull null
                val hasKotlin = files.any { it.languageId == "kotlin" }
                val kotlin = if (hasKotlin) matching.singleOrNull() ?: return null else null
                val baseKotlin = kotlin?.let { set -> module.module.sourceSets.singleOrNull { it.id == set.id } ?: return null }
                val javaEnvironment = environment(context, provider, module.module, java, testSource = true) ?: return null
                val kotlinEnvironment = baseKotlin?.let { set ->
                    environment(context, provider, module.module, set, testSource = true) ?: return null
                }
                val references = moveTestDependencies(snapshot, provider, module, javaEnvironment, modules) ?: return null
                if (kotlinEnvironment != null && (javaEnvironment.sourceLevel != kotlinEnvironment.sourceLevel ||
                        moveTestDependencies(snapshot, provider, module, kotlinEnvironment, modules) != references)
                ) return null
                val removed = (references.flatMap { it.outputs } + module.outputs +
                    java.outputDirectories + kotlin?.outputDirectories.orEmpty())
                    .map { snapshot.workspace.root.resolve(it).normalize() }.toSet()
                val generated = java.generatedSourceRoots + baseKotlin?.generatedSourceRoots.orEmpty() +
                    kotlin?.generatedSourceRoots.orEmpty()
                if (files.any { file -> file.path.fileName.toString() == "module-info.java" ||
                        generated.any(file.path::startsWith)
                    }) return null
                fun projectSet(set: BuildSourceSet, env: JavaBuildSourceSetContext): BuildSourceSet? {
                    val external = env.classpathEntries.filterNot { snapshot.workspace.root.resolve(it).normalize() in removed }
                    if (external.any { snapshot.workspace.root.resolve(it).normalize().startsWith(snapshot.workspace.root) }) return null
                    return set.copy(classpathEntries = external, moduleDependencies = emptyList(),
                        resolvedArtifacts = set.resolvedArtifacts.filter { it.path in external })
                }
                val javaSet = projectSet(java, javaEnvironment) ?: return null
                val kotlinSet = kotlin?.let { projectSet(it, checkNotNull(kotlinEnvironment)) ?: return null }
                val baseSets = listOf(javaSet) + listOfNotNull(baseKotlin?.takeIf { it.id != java.id }?.let {
                    projectSet(it, checkNotNull(kotlinEnvironment)) ?: return null
                })
                val projected = snapshot.copy(files = files, buildModels =
                    listOf(model.copy(modules = listOf(module.module.copy(sourceSets = baseSets)))) +
                        listOfNotNull(kotlinSet?.let {
                            kotlinModel.copy(modules = listOf(checkNotNull(projection).copy(sourceSets = listOf(it))))
                        }),
                )
                val available = nodes.map { it.scope.consumerModuleId }.toSet()
                val ids = references.map { it.module.id }.filter { id -> id != module.module.id || id in available }
                if (!available.containsAll(ids)) return null
                val visibleMain = kotlinEnvironment?.compileClasspath.orEmpty().filter { it.moduleId == module.module.id }
                    .map { snapshot.workspace.root.resolve(it.path).normalize() }.toSet()
                val ownsFriend = module.module.id in ids && baseKotlin != null && module.kotlin.size == 1 &&
                    KotlinTestSourceReads.hasMainFriendPath(provider, module.module, baseKotlin, snapshot.workspace.root, visibleMain)
                ConstructorConsumer(projected, KotlinSavedConstructorJavaCallers.DownstreamScope(
                    provider, ownerId, selected.baseKotlin.id, module.module.id, java.id, kotlinSet?.id, ids.sorted(),
                ), usesOwnMainFriend = ownsFriend)
            }
        }
        if (tests.isEmpty() && selectedNode.scope.compileModuleIds.isEmpty() &&
            nodes.none { ownerId in it.scope.compileModuleIds }) return null
        return MoveGraph(ownerId, nodes, tests)
    }

    private fun moveTestDependencies(
        snapshot: ProjectSnapshot,
        provider: String,
        owner: ConstructorModule,
        environment: JavaBuildSourceSetContext,
        modules: List<ConstructorModule>,
    ): List<ConstructorModule>? {
        val root = snapshot.workspace.root
        val knownTestOutputs = modules.flatMap { module ->
            module.module.sourceSets.filter {
                it.kind != SourceSetKind.MAIN && it.attributes["visibility"] != "main"
            }.flatMap { set -> set.outputDirectories.map { root.resolve(it).normalize() to module.module.id } }
        }
        if (environment.compileClasspath.any { entry ->
                knownTestOutputs.any { (path, moduleId) -> root.resolve(entry.path).normalize() == path &&
                    moduleId != owner.module.id }
            }) return null
        return modules.filter { module ->
            val outputs = module.outputs.map { root.resolve(it).normalize() }.toSet()
            val observed = environment.compileClasspath.filter { root.resolve(it.path).normalize() in outputs }
            if (observed.isNotEmpty()) observed.any { it.moduleId == module.module.id && it.dependencyScope != DependencyScope.CUSTOM }
            else provider == "maven-effective-v1" && module.java.sourceRoots.isNotEmpty() &&
                environment.sourceRoots.containsAll(module.java.sourceRoots)
        }
    }

    internal fun hasMoveGraph(context: JavaBoundContext, snapshot: ProjectSnapshot, declarationPath: Path): Boolean =
        moveGraph(context, snapshot, declarationPath) != null

    internal fun analyzeMoveGraph(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        declarationPath: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MoveGraphImage? {
        context.authority.requireCurrent()
        val graph = moveGraph(context, snapshot, declarationPath) ?: return null
        val projects = (graph.nodes + graph.tests).map { it.project }
        val projectedSources = projects.flatMap { it.files }.map { it.path.normalize() }
        val savedSources = snapshot.files.filter { it.languageId in setOf("kotlin", "java") }.map { it.path.normalize() }
        // Every workspace source that could contain a consumer must be present in one compiler image.
        if (projectedSources.sorted() != savedSources.sorted() || projectedSources.size != projectedSources.toSet().size) return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation)
            .withBinaryCallableReferences().withImportBindings()
        val moduleIds = graph.nodes.map { it.scope.consumerModuleId }.toSet()
        var hashes: List<String>? = null
        var tests: List<ConstructorConsumerEvidence>? = null
        val compiled = compileConstructorConsumers(context, graph.nodes, compiler, cancellation,
            emptyMap(), selectedDependencies = moduleIds, verifyBootstrap = true,
        ) { images ->
            if (images.keys != moduleIds) return@compileConstructorConsumers
            val fingerprints = images.toSortedMap().values.flatMap { image ->
                image.jars.map { ClasspathEvidence.fingerprint(it, ClasspathEvidenceKind.ENTRY) }
            }
            val testFingerprints = mutableListOf<String>()
            tests = graph.tests.map { test ->
                val dependencies = test.scope.compileModuleIds.map(images::getValue)
                val classes = dependencies.flatMap { it.classes }
                if (classes.size != classes.toSet().size || classes.any {
                        KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(test.project, it)
                    }) return@compileConstructorConsumers
                val count = testFingerprints.size
                val testCompiler = if (test.usesOwnMainFriend) {
                    val friend = images.getValue(test.scope.consumerModuleId).jars.singleOrNull()
                        ?: return@compileConstructorConsumers
                    compiler.withEphemeralFriendPath(friend)
                } else compiler
                val compiledTest = compileConstructorConsumer(context, test, testCompiler, dependencies.flatMap { it.jars },
                    classes.toSet(), cancellation, verifyBootstrap = true,
                ) { image ->
                    testFingerprints += image.jars.map { ClasspathEvidence.fingerprint(it, ClasspathEvidenceKind.ENTRY) }
                } ?: return@compileConstructorConsumers
                if (count == testFingerprints.size) return@compileConstructorConsumers
                compiledTest
            }
            hashes = fingerprints + testFingerprints
        } ?: return null
        val owner = compiled.singleOrNull { it.moduleId == graph.ownerId } ?: return null
        val ownerCatalogue = owner.kotlin ?: return null
        val classpath = projects.flatMap { project ->
            project.buildModels.flatMap { model -> model.modules.flatMap { module ->
                module.sourceSets.flatMap { it.classpathEntries }
            } }
        }.distinct()
        context.authority.requireCurrent()
        if (cancellation.isCancellationRequested()) return null
        val consumers = (compiled - owner) + (tests ?: return null)
        return MoveGraphImage(
            listOf(ownerCatalogue) + consumers.mapNotNull { it.kotlin },
            listOfNotNull(owner.java) + consumers.mapNotNull { it.java },
            classpath,
            hashes ?: return null,
        )
    }

    private fun compileConstructorConsumers(
        context: JavaBoundContext,
        pending: List<ConstructorConsumer>,
        compiler: KotlinCompilerDiagnostics,
        cancellation: SemanticCancellationToken,
        images: Map<String, ConstructorImage>,
        selectedDependencies: Set<String> = emptySet(),
        importMember: KotlinImportQuery? = null,
        verifyBootstrap: Boolean = false,
        stageJavaSources: Boolean = false,
        consumeImages: (Map<String, ConstructorImage>) -> Unit = {},
    ): List<ConstructorConsumerEvidence>? {
        if (pending.isEmpty()) {
            consumeImages(images)
            return emptyList()
        }
        if (cancellation.isCancellationRequested()) return null
        val consumer = pending.firstOrNull { images.keys.containsAll(it.scope.compileModuleIds) } ?: return null
        val remaining = pending - consumer
        val upstream = consumer.scope.compileModuleIds.map(images::getValue)
        val classes = upstream.flatMap { it.classes }
        if (classes.size != classes.toSet().size || classes.any {
                KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(consumer.project, it)
            }) return null
        val consumerId = consumer.scope.consumerModuleId
        val needsImage = consumerId in selectedDependencies || remaining.any { consumerId in it.scope.compileModuleIds }
        var downstream: List<ConstructorConsumerEvidence>? = null
        val evidence = compileConstructorConsumer(context, consumer, compiler, upstream.flatMap { it.jars },
            classes.toSet(), cancellation, importMember = importMember, verifyBootstrap = verifyBootstrap,
            stageJavaSources = stageJavaSources, exportOutput = if (!needsImage) null else { image ->
                downstream = compileConstructorConsumers(context, remaining, compiler, cancellation,
                    images + (consumerId to image), selectedDependencies, importMember, verifyBootstrap,
                    stageJavaSources = stageJavaSources, consumeImages = consumeImages)
            }) ?: return null
        val rest = if (needsImage) downstream else compileConstructorConsumers(
            context, remaining, compiler, cancellation, images, selectedDependencies, importMember, verifyBootstrap,
            stageJavaSources = stageJavaSources, consumeImages = consumeImages,
        )
        return rest?.let { listOf(evidence) + it }
    }

    private fun jarClasses(jar: Path): Set<String> = JarFile(jar.toFile(), false).use { archive ->
        archive.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }
            .map { it.name.removeSuffix(".class").replace('/', '.') }.toSet()
    }

    private fun compileConstructorConsumer(
        context: JavaBoundContext,
        consumer: ConstructorConsumer,
        compiler: KotlinCompilerDiagnostics,
        classpath: List<Path>,
        classes: Set<String>,
        cancellation: SemanticCancellationToken,
        importMember: KotlinImportQuery? = null,
        verifyBootstrap: Boolean = false,
        stageJavaSources: Boolean = false,
        exportOutput: ((ConstructorImage) -> Unit)?,
    ): ConstructorConsumerEvidence? {
        fun importMembers(catalogue: KotlinCompilerDiagnosticsResult.Available, kotlinArchive: Path) =
            importMember?.let {
                if (it.kind == KotlinImportKind.EXTENSION_PROPERTY) {
                    KotlinImportCatalog.compiledExtensionProperties(kotlinArchive, it, cancellation)
                } else KotlinImportCatalog.importableMembers(catalogue, it)
            }.orEmpty()
        val app = consumer.project
        val scope = consumer.scope
        if (app.files.none { it.languageId == "java" }) {
            var hash: String? = null
            val kotlin = compiler.withEphemeralClasspath(classpath).compileLibrary(app, cancellation) { jar, ownClasses, catalogue ->
                if (ownClasses.isEmpty() || ownClasses.any(classes::contains)) return@compileLibrary
                hash = ClasspathEvidence.fingerprint(jar, ClasspathEvidenceKind.ENTRY)
                exportOutput?.invoke(ConstructorImage(listOf(jar), ownClasses, importMembers(catalogue, jar), catalogue))
            } ?: return null
            return ConstructorConsumerEvidence(scope.consumerModuleId, hash ?: return null, kotlin = kotlin)
        }
        var java: JdtJavaSemanticAnalysisResult? = null
        var kotlin: KotlinCompilerDiagnosticsResult.Available? = null
        val outputHash = if (scope.kotlinSourceSetId != null) {
            var hash: String? = null
            val compiled = compileMixedConsumer(context, app, scope.buildModelProviderId, scope.javaSourceSetId,
                compiler, classpath, classes, cancellation, captureJavaOutput = { hash = it },
                verifyBootstrap = verifyBootstrap,
                stageJavaSources = stageJavaSources,
                exportOutput = exportOutput?.let { export -> export@{ javaJar, kotlinOutput, catalogue, bindings ->
                    val javaClasses = jarClasses(javaJar)
                    val kotlinJar = javaJar.parent.resolve(".refactorkit-constructor-kotlin.jar")
                    if (javaClasses.isEmpty()) return@export
                    val packed = KotlinTestSourceReads.archive(listOf(kotlinOutput), kotlinJar, cancellation,
                        compiledJava = javaJar.takeIf { verifyBootstrap },
                    )
                    if (!verifyBootstrap && javaClasses.any(packed::contains)) return@export
                    val archives = if (verifyBootstrap) listOf(kotlinJar) else listOf(javaJar, kotlinJar)
                    export(ConstructorImage(archives, javaClasses + packed, importMembers(catalogue, kotlinJar),
                        catalogue, javaClasses, bindings))
                } },
            ) { analysis, bindings, conflicts ->
                if (bindings.warnings.isEmpty() && conflicts.isEmpty()) {
                    java = bindings
                    kotlin = analysis
                }
            }
            if (!compiled) return null
            hash
        } else {
            val inputs = consumerJavaInputs(context, app, scope.buildModelProviderId, scope.javaSourceSetId,
                compiler, classpath) ?: return null
            val compiled = JavaEphemeralCompiler(cancellation = cancellation).compile(inputs) { output ->
                if (!cancellation.isCancellationRequested() &&
                    !MixedKotlinReadService.hasJavaClassCollision(output, inputs.modules.single().classpathEntries, app.workspace.root)
                ) {
                    val analyzer = JdtJavaSemanticAnalyzer()
                    val bindings = if (stageJavaSources) {
                        JavaLanguageAdapter().withDiagnosticsOverlay(app) { staged ->
                            analyzer.analyze(staged, cancellation, classpath)
                        }
                    } else analyzer.analyze(app, cancellation, classpath)
                    java = bindings.takeIf { it.warnings.isEmpty() }
                    if (java != null && exportOutput != null) {
                        val javaClasses = jarClasses(output)
                        if (javaClasses.isNotEmpty()) exportOutput(ConstructorImage(listOf(output), javaClasses,
                            javaClasses = javaClasses, javaBindings = java))
                    }
                }
            } as? JavaEphemeralCompilationResult.Available
            compiled?.outputHash
        }
        return ConstructorConsumerEvidence(scope.consumerModuleId, outputHash ?: return null, java ?: return null, kotlin)
    }

    private fun compileConstructorLibrary(
        context: JavaBoundContext,
        library: ProjectSnapshot,
        provider: String,
        compiler: KotlinCompilerDiagnostics,
        cancellation: SemanticCancellationToken,
        stageJavaSources: Boolean = false,
        consume: (Path, Set<String>, Path?, JdtJavaSemanticAnalysisResult?, KotlinCompilerDiagnosticsResult.Available) -> Unit,
    ): KotlinSavedJvmCompiler.Evaluation<KotlinCompilerDiagnosticsResult.Available>? {
        if (library.files.none { it.languageId == "java" }) {
            return compiler.compileLibrary(library, cancellation) { jar, classes, catalogue ->
                consume(jar, classes, null, null, catalogue)
            }?.let { KotlinSavedJvmCompiler.Evaluation(it, null) }
        }
        val module = library.buildModels.single { it.providerId == provider }.modules.single()
        val sourceSet = module.sourceSets.singleOrNull { it.kind == SourceSetKind.MAIN } ?: return null
        val inputs = consumerJavaInputs(context, library, provider, sourceSet.id, compiler, emptyList()) ?: return null
        var kotlin: KotlinCompilerDiagnosticsResult.Available? = null
        val bootstrap = KotlinSavedJvmCompiler.bootstrapJavaWithKotlinOutput(compiler, library, inputs,
            canCompile = { !cancellation.isCancellationRequested() }, cancellation = cancellation,
        ) { javaJar, bootstrapOutput ->
            val initialJar = bootstrapOutput.parent.resolve(".refactorkit-bootstrap-library.jar")
            KotlinTestSourceReads.archive(listOf(bootstrapOutput), initialJar, cancellation)
            val externalClasspath = inputs.modules.single().classpathEntries +
                library.buildModels.flatMap { it.modules }.flatMap { it.sourceSets }.flatMap { it.classpathEntries }
            if (MixedKotlinReadService.hasJavaClassCollision(javaJar, externalClasspath + listOf(initialJar), library.workspace.root)) {
                return@bootstrapJavaWithKotlinOutput
            }
            val javaClasses = jarClasses(javaJar)
            var qualified = false
            kotlin = compiler.withEphemeralClasspath(listOf(javaJar)).compileLibrary(library, cancellation) { jar, classes, catalogue ->
                if (Files.mismatch(initialJar, jar) != -1L) return@compileLibrary
                val analyzer = JdtJavaSemanticAnalyzer()
                val bindings = if (stageJavaSources) {
                    JavaLanguageAdapter().withDiagnosticsOverlay(library) { staged ->
                        analyzer.analyze(staged, cancellation, listOf(jar))
                    }
                } else analyzer.analyze(library, cancellation, listOf(jar))
                if (bindings.warnings.isNotEmpty()) return@compileLibrary
                qualified = true
                consume(jar, classes + javaClasses, javaJar, bindings, catalogue)
            }.takeIf { qualified }
        }
        val java = bootstrap.java as? JavaEphemeralCompilationResult.Available ?: return null
        // Java source visibility is used only to produce the initial class image.
        // The second pass supplies the catalogue used for the refactoring.
        val initial = bootstrap.kotlin as? KotlinCompilerDiagnosticsResult.Available ?: return null
        if (initial.attestation.process == null || initial.attestation.snapshotHash != library.hash ||
            initial.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return null
        return kotlin?.let { KotlinSavedJvmCompiler.Evaluation(it, java.outputHash) }
    }

    private fun consumerJavaInputs(
        context: JavaBoundContext,
        app: ProjectSnapshot,
        provider: String,
        sourceSetId: String,
        compiler: KotlinCompilerDiagnostics,
        upstreamClasspath: List<Path>,
    ): ProjectSnapshot? {
        val javaModule = app.buildModels.single { it.providerId == provider }.modules.single()
        val javaSet = javaModule.sourceSets.single { it.id == sourceSetId }
        val javaFiles = app.files.filter { it.languageId == "java" }
        if (javaFiles.size !in 1..256) return null
        val sourceLevel = environment(context, provider, javaModule, javaSet,
            testSource = javaSet.kind == SourceSetKind.TEST)?.sourceLevel ?: return null
        return app.copy(files = javaFiles, modules = listOf(Module(
            javaModule.id, app.workspace.root.resolve(javaModule.root), javaSet.sourceRoots,
            javaSet.classpathEntries + upstreamClasspath + listOfNotNull(compiler.semanticStandardLibrary()),
            languageSettings = mapOf("java.sourceLevel" to sourceLevel.toString()),
        )))
    }

    private fun compileMixedConsumer(
        context: JavaBoundContext,
        pair: ScopedPair,
        compiler: KotlinCompilerDiagnostics,
        jar: Path,
        owners: Set<String>,
        cancellation: SemanticCancellationToken,
        consume: (KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, Set<String>) -> Unit,
    ): Boolean = compileMixedConsumer(context, pair.application, pair.scope.buildModelProviderId,
        pair.scope.javaSourceSetId, compiler, listOf(jar), owners, cancellation, consume = consume)

    private fun compileMixedConsumer(
        context: JavaBoundContext,
        app: ProjectSnapshot,
        provider: String,
        javaSourceSetId: String,
        compiler: KotlinCompilerDiagnostics,
        upstream: List<Path>,
        owners: Set<String>,
        cancellation: SemanticCancellationToken,
        captureJavaOutput: (String) -> Unit = {},
        verifyBootstrap: Boolean = false,
        stageJavaSources: Boolean = false,
        onStagedCollision: (KotlinCompilerDiagnosticsResult.Available, Set<String>) -> Unit = { _, _ ->
            throw JavaContextAuthorityException(
                "kotlin.mixedJavaBinaryAmbiguous",
                "A production dependency is also declared by Kotlin sources in the selected module",
            )
        },
        exportOutput: ((Path, Path, KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult) -> Unit)? = null,
        consume: (KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, Set<String>) -> Unit,
    ): Boolean {
        val javaInputs = consumerJavaInputs(
            context, app, provider, javaSourceSetId, compiler, upstream,
        ) ?: return false
        val appCompiler = compiler.withEphemeralClasspath(upstream)
        val bootstrap = KotlinSavedJvmCompiler.bootstrapJavaWithKotlinOutput(appCompiler, app, javaInputs,
            canCompile = { !cancellation.isCancellationRequested() }, cancellation = cancellation,
        ) { javaJar, initialOutput ->
            val initialClasses = if (verifyBootstrap) MixedKotlinReferences.fingerprints(initialOutput) else emptyMap()
            if (MixedKotlinReadService.hasJavaClassCollision(
                    javaJar, javaInputs.modules.single().classpathEntries, app.workspace.root,
                )
            ) return@bootstrapJavaWithKotlinOutput
            var java: JdtJavaSemanticAnalysisResult? = null
            var conflicts = emptySet<String>()
            val kotlin = appCompiler.analyzeWithCompiledSymbolOutput(app, listOf(javaJar)) { output, catalogue ->
                if (!cancellation.isCancellationRequested() && (!verifyBootstrap ||
                        initialClasses.isNotEmpty() && initialClasses == MixedKotlinReferences.fingerprints(output))
                ) {
                    conflicts = owners.filterTo(mutableSetOf()) { Files.exists(output.resolve(it.replace('.', '/') + ".class")) }
                    if (stageJavaSources) {
                        val javaClasses = jarClasses(javaJar)
                        if (conflicts.isNotEmpty() ||
                            javaClasses.any { Files.exists(output.resolve(it.replace('.', '/') + ".class")) }
                        ) {
                            onStagedCollision(catalogue, javaClasses)
                            return@analyzeWithCompiledSymbolOutput
                        }
                    }
                    if (conflicts.isEmpty() || conflicts.size < owners.size) {
                        val classpath = upstream + listOf(output)
                        val analyzer = JdtJavaSemanticAnalyzer()
                        java = if (stageJavaSources) {
                            JavaLanguageAdapter().withDiagnosticsOverlay(app) { staged ->
                                analyzer.analyze(staged, cancellation, classpath)
                            }
                        } else analyzer.analyze(app, cancellation, classpath)
                        val bindings = java
                        if (conflicts.isEmpty() && bindings != null && bindings.warnings.isEmpty())
                            exportOutput?.invoke(javaJar, output, catalogue, bindings)
                    }
                }
            }.clean() ?: return@bootstrapJavaWithKotlinOutput
            consume(kotlin, java ?: return@bootstrapJavaWithKotlinOutput, conflicts)
        }
        val compiled = bootstrap.java as? JavaEphemeralCompilationResult.Available ?: return false
        if (cancellation.isCancellationRequested()) return false
        captureJavaOutput(compiled.outputHash)
        return true
    }

    internal fun proveTestCompilerRead(
        context: JavaBoundContext,
        view: ProjectSnapshot,
        selected: Path,
        provider: String,
        javaSourceSetId: String,
        testCompiler: KotlinCompilerDiagnostics,
        toolchain: KotlinSemanticToolchain,
        mainClasspath: List<Path>,
        mainClasses: Set<String>,
        cancellation: SemanticCancellationToken,
        evidence: MixedKotlinJavaEvidence,
        allowSourceDiagnosticErrors: Boolean,
        requireErrorEvidence: Boolean,
        javaImage: JavaEphemeralCompiler.ClassImageLease?,
        replayLease: KotlinTestSourceReads.MainImageLease?,
        captureImports: ((Path) -> KotlinImportCompileScope?)?,
        classfileConsumer: ((Path, KotlinCompilerDiagnosticsResult.Available) -> Unit)? = null,
    ): MixedKotlinReadResult? {
        val inputs = consumerJavaInputs(context, view, provider, javaSourceSetId, testCompiler, mainClasspath)
            ?: return null
        val javaPaths = inputs.files.map { it.path }
        if (javaPaths.any { it.fileName.toString() == "module-info.java" }) return null
        val compiler = testCompiler.withEphemeralClasspath(mainClasspath).withDraftDiagnosticRanges()
        val workspace = view.workspace.root
        val javaCompiler = JavaEphemeralCompiler(cancellation = cancellation)
        var collision = false
        var diagnostics: KotlinCompilerDiagnosticsResult.Available? = null
        var imports: KotlinImportCompileScope? = null
        fun observe(jar: Path): Boolean {
            collision = MixedKotlinReadService.hasJavaClassCollision(jar, inputs.modules.single().classpathEntries, workspace)
            return !collision && !cancellation.isCancellationRequested()
        }
        fun analyzeJavaBinary(
            jar: Path,
            confirmOutput: (Path) -> Boolean = { true },
        ): KotlinCompilerDiagnosticsResult {
            if (classfileConsumer != null) {
                return compiler.analyzeWithCompiledDeclarations(view, listOf(jar)) { output, compiled ->
                    if (confirmOutput(output) && !cancellation.isCancellationRequested()) {
                        val competingOwners = mainClasses + jarClasses(jar)
                        collision = competingOwners.any { owner -> Files.exists(output.resolve(owner.replace('.', '/') + ".class")) }
                        if (!collision) classfileConsumer(output, compiled)
                    }
                }
            }
            return if (captureImports != null) compiler.analyzeWithNamedDiagnostics(view, listOf(jar))
            else compiler.analyzeWithAdditionalClasspath(view, listOf(jar))
        }
        fun available(result: KotlinCompilerDiagnosticsResult): KotlinCompilerDiagnosticsResult.Available? =
            (result as? KotlinCompilerDiagnosticsResult.Available)?.takeIf {
                it.attestation.snapshotHash == view.hash && it.attestation.process != null
            }
        fun evidenceFromOutput(outputHash: String?): MixedKotlinReadResult? {
            if (collision) return MixedKotlinReadResult.Refused("kotlin.mixedJavaBinaryAmbiguous",
                "The TEST classpath contains competing origins for an owned TEST class")
            if (cancellation.isCancellationRequested()) return null
            if (outputHash == null) return null
            val result = diagnostics ?: return null
            return MixedKotlinReadResult.Available(result, javaPaths.toSet(), outputHash,
                evidence, importScope = imports, testMainClasses = mainClasses)
        }
        fun evidenceFrom(java: JavaEphemeralCompilationResult?): MixedKotlinReadResult? =
            evidenceFromOutput((java as? JavaEphemeralCompilationResult.Available)?.outputHash)
        val direct = javaCompiler.compile(inputs, javaImage) { jar ->
            if (observe(jar)) {
                diagnostics = available(analyzeJavaBinary(jar))
                if (diagnostics != null) imports = captureImports?.invoke(jar)
            }
        }
        evidenceFrom(direct)?.let { return it }
        if (cancellation.isCancellationRequested()) return null
        if (direct !is JavaEphemeralCompilationResult.Refused || direct.code != "jvm.javaCompilationFailed") return null

        val javaModule = inputs.modules.single()
        fun currentInputs() = replayLease?.let {
            runCatching {
                JavaEphemeralCompiler.ClassImageInput(
                    workspace, inputs.files, javaModule.languageSettings.getValue("java.sourceLevel").toInt(),
                    javaModule.classpathEntries.map { ClasspathEvidence.capture(workspace, it, ClasspathEvidenceKind.ENTRY) },
                )
            }.getOrNull()
        }
        fun compileJavaAgainst(kotlin: Path, consume: (Path) -> Unit): JavaEphemeralCompilationResult =
            javaCompiler.compile(inputs.copy(modules = listOf(javaModule.copy(
                classpathEntries = javaModule.classpathEntries + listOf(kotlin),
            ))), consume)
        val input = currentInputs()
        val previous = replayLease?.reciprocalJava?.takeIf { it.inputs == input }
        fun javaImageCurrent(image: KotlinTestSourceReads.ReciprocalJavaImage): Boolean =
            runCatching { ClasspathEvidence.capture(workspace, image.jar, ClasspathEvidenceKind.ENTRY) == image.fingerprint }
                .getOrDefault(false)
        if (classfileConsumer == null && previous != null && javaImageCurrent(previous) && observe(previous.jar)) {
            var replayedJava: JavaEphemeralCompilationResult? = null
            var sameJavaBinaries = false
            // Each probe must compile its own Kotlin bytes. Reuse Java for that K2 pass only if
            // compiling the captured Java against the new Kotlin output reproduces the exact JAR.
            val kotlin = compiler.analyzeWithAdditionalClasspathAndCompiledOutput(view, listOf(previous.jar)) { output ->
                if (!cancellation.isCancellationRequested()) {
                    replayedJava = compileJavaAgainst(output) { jar ->
                        sameJavaBinaries = Files.mismatch(jar, previous.jar) == -1L
                    }
                }
            }
            if (sameJavaBinaries && currentInputs() == input && javaImageCurrent(previous)) {
                diagnostics = available(kotlin)
                if (diagnostics != null) imports = captureImports?.invoke(previous.jar)
                evidenceFrom(replayedJava)?.let { return it }
            }
            diagnostics = null
            imports = null
        }
        if (cancellation.isCancellationRequested()) return null

        fun retain(jar: Path): KotlinTestSourceReads.ReciprocalJavaImage? {
            if (replayLease == null || input == null || cancellation.isCancellationRequested()) return null
            return runCatching {
                val copy = Files.createTempFile(replayLease.directory(), "java-test-", ".jar")
                Files.copy(jar, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                KotlinTestSourceReads.ReciprocalJavaImage(input, copy,
                    ClasspathEvidence.capture(workspace, copy, ClasspathEvidenceKind.ENTRY))
            }.getOrNull()
        }
        var retained: KotlinTestSourceReads.ReciprocalJavaImage? = null
        val bootstrap = KotlinSavedJvmCompiler.bootstrapJavaWithKotlinOutput(compiler, view, inputs,
            canCompile = { !cancellation.isCancellationRequested() }, cancellation = cancellation,
        ) { jar, initial ->
            if (observe(jar)) {
                val fingerprints = MixedKotlinReferences.fingerprints(initial)
                var confirmed = false
                fun matchesBootstrap(output: Path): Boolean {
                    confirmed = fingerprints.isNotEmpty() && fingerprints == MixedKotlinReferences.fingerprints(output)
                    return confirmed
                }
                val replay = if (classfileConsumer != null) analyzeJavaBinary(jar, ::matchesBootstrap)
                else compiler.analyzeWithAdditionalClasspathAndCompiledOutput(view, listOf(jar)) { matchesBootstrap(it) }
                if (confirmed) {
                    diagnostics = available(replay)
                    if (diagnostics != null) imports = captureImports?.invoke(jar)
                    if (diagnostics != null) retained = retain(jar)
                }
            }
        }
        evidenceFrom(bootstrap.java)?.let {
            if (it is MixedKotlinReadResult.Available && retained != null && currentInputs() == input) {
                val lease = checkNotNull(replayLease)
                val old = lease.reciprocalJava
                lease.reciprocalJava = retained
                if (old != null) runCatching { Files.deleteIfExists(old.jar) }
            }
            return it
        }
        if (cancellation.isCancellationRequested() || bootstrap.java != null) return null
        // The saved-source fallback can only confirm a result that still contains errors.
        if (!requireErrorEvidence) return null

        // Kotlin draft errors can prevent the bootstrap from producing a class that Java calls.
        // Compile the captured Java against the verified saved Kotlin API and reproduce the errors with those Java binaries.
        fun selectedErrors(result: KotlinCompilerDiagnosticsResult) = available(result)?.diagnostics
            ?.filter { it.severity == org.refactorkit.core.Diagnostic.Severity.ERROR }
            ?.takeIf { errors -> errors.isNotEmpty() && errors.all {
                it.location?.path == selected && it.locationPrecision == org.refactorkit.core.DiagnosticLocationPrecision.EXACT_RANGE
            } }
        val expected = selectedErrors(bootstrap.kotlin) ?: return null
        val saved = context.snapshot.files.associateBy { it.path }
        val savedSources = view.copy(files = view.files.map { saved[it.path] ?: return null })
        // Recompute the saved projection. The draft's projection hash includes the edited source bytes.
        val baseline = if (replayLease == null) savedSources else KotlinJvmBuildModelIntegration.attach(savedSources, toolchain)
        val sourceAmbiguity = available(bootstrap.kotlin)?.ambiguousJavaCalls?.singleOrNull()
        fun reproducesAmbiguity(replay: KotlinCompilerDiagnosticsResult.Available, errors: List<org.refactorkit.core.Diagnostic>): Boolean {
            // Parameter names shown in the diagnostic can differ between Java source and bytecode.
            val sourceError = expected.singleOrNull() ?: return false
            val binaryError = errors.singleOrNull() ?: return false
            if (sourceError.code != "KOTLIN_OVERLOAD_RESOLUTION_AMBIGUITY" || binaryError.code != sourceError.code ||
                binaryError.location != sourceError.location
            ) return false
            val source = sourceAmbiguity ?: return false
            val binary = replay.ambiguousJavaCalls.singleOrNull() ?: return false
            return source.argument == binary.argument && source.probes.toSet() == binary.probes.toSet()
        }
        // The saved baseline and captured Java inputs can be identical across failed variants. The
        // current variant still has to reproduce its K2 errors against the retained Java binary.
        fun reproduce(jar: Path) {
            if (!observe(jar)) return
            val replay = available(analyzeJavaBinary(jar)) ?: return
            val errors = selectedErrors(replay) ?: return
            if (errors == expected || reproducesAmbiguity(replay, errors)) {
                diagnostics = replay
                imports = captureImports?.invoke(jar)
            }
        }
        val savedProof = replayLease?.savedTestJava?.takeIf {
            it.snapshotHash == baseline.hash && it.image.inputs == input && javaImageCurrent(it.image)
        }
        val replayedSavedProof = if (savedProof == null) false else {
            reproduce(savedProof.image.jar)
            if (currentInputs() == input && javaImageCurrent(savedProof.image)) {
                evidenceFromOutput(savedProof.outputHash)?.let { return it }
                true
            } else {
                diagnostics = null
                imports = null
                false
            }
        }
        if (cancellation.isCancellationRequested()) return null
        if (!replayedSavedProof) {
            var compiled: JavaEphemeralCompilationResult? = null
            var savedImage: KotlinTestSourceReads.ReciprocalJavaImage? = null
            val savedKotlin = compiler.analyzeWithJavaSourcesAndCompiledOutput(baseline, javaPaths) { output ->
                compiled = compileJavaAgainst(output) { jar ->
                    reproduce(jar)
                    if (!collision) savedImage = retain(jar)
                }
            }
            val image = savedImage
            val javaOutput = compiled as? JavaEphemeralCompilationResult.Available
            if (javaOutput != null && image != null && currentInputs() == input &&
                savedKotlin is KotlinCompilerDiagnosticsResult.Available && savedKotlin.attestation.process != null &&
                savedKotlin.attestation.snapshotHash == baseline.hash
            ) {
                val lease = checkNotNull(replayLease)
                val old = lease.savedTestJava
                lease.savedTestJava = KotlinTestSourceReads.SavedTestJavaProof(baseline.hash, javaOutput.outputHash, image)
                if (old != null) runCatching { Files.deleteIfExists(old.image.jar) }
            }
            evidenceFrom(compiled)?.let { return it }
        }
        if (cancellation.isCancellationRequested() || captureImports == null &&
            (!allowSourceDiagnosticErrors || inputs.files.any { saved[it.path]?.content != it.content })
        ) return null

        // Without a usable saved Kotlin API, return only independently reproduced errors.
        // Import suggestions additionally need an attested Java catalogue from a compilable variant.
        val withoutJava = available(if (captureImports != null) compiler.analyzeWithNamedDiagnostics(view, emptyList())
            else compiler.analyze(view)) ?: return null
        if (cancellation.isCancellationRequested() || !withoutJava.diagnostics.containsAll(expected)) return null
        return MixedKotlinReadResult.Available(
            checkNotNull(available(bootstrap.kotlin)), javaPaths.toSet(), null, evidence, testMainClasses = mainClasses,
        )
    }

    internal fun proveTestLocalJavaNavigation(
        context: JavaBoundContext,
        view: ProjectSnapshot,
        provider: String,
        javaSourceSetId: String,
        testCompiler: KotlinCompilerDiagnostics,
        mainClasspath: List<Path>,
        mainClasses: Set<String>,
        cancellation: SemanticCancellationToken,
        query: MixedKotlinReadService.TestLocalJavaNavigation,
        evidence: MixedKotlinJavaEvidence,
    ): MixedKotlinReadResult? {
        var proof: Pair<KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult>? = null
        var outputHash: String? = null
        var selectedAmbiguity = false
        val compiled = compileMixedConsumer(context, view, provider, javaSourceSetId, testCompiler,
            mainClasspath, mainClasses, cancellation, captureJavaOutput = { outputHash = it },
            verifyBootstrap = true, stageJavaSources = true,
            onStagedCollision = { catalogue, javaClasses ->
                selectedAmbiguity = query.expressionType ||
                    view.files.any { it.path == query.cursor.path && it.languageId == "java" } ||
                    catalogue.externalCallableUsages.any { use ->
                        use.propertyAccess == null && use.callableName != "<init>" &&
                            use.jvmOwner in javaClasses && query.cursor.selects(use.location)
                    }
            },
        ) { kotlin, java, _ -> proof = kotlin to java }
        if (compiled && selectedAmbiguity) return MixedKotlinReadResult.Refused(
            "kotlin.mixedJavaBinaryAmbiguous",
            "The staged Java and Kotlin source sets have competing JVM class declarations",
        )
        val (kotlin, java) = proof?.takeIf { compiled } ?: return null
        val javaHash = outputHash ?: return null
        if (query.expressionType) {
            return MixedKotlinReadService.javaOverlayExpressionType(view, kotlin, java, javaHash, evidence, mainClasses)
        }
        val result = KotlinDraftAssist.testLocalJavaNavigation(context, view, kotlin, java, javaHash, query, evidence)
            ?: return null
        return MixedKotlinReadResult.Available(
            kotlin, view.files.filter { it.languageId == "java" }.map { it.path }.toSet(), javaHash,
            evidence, testMainClasses = mainClasses, testLocalJavaNavigation = result,
        )
    }

    enum class PropertySelection { DECLARATION, KOTLIN_ACCESS, JAVA_ACCESS }

    internal sealed interface PropertyNavigation {
        data class Ready(
            val property: KotlinSavedUpstreamProperty,
            val uses: Map<SourceLocation, KotlinSavedPropertyAccess>,
            val compiler: KotlinCompilerDiagnosticsResult.Available,
            val ownerCompilerSnapshotHash: String,
            val javaSnapshotHash: String,
        ) : PropertyNavigation
        data class Refused(val failure: KotlinUpstreamDefinition.Refused) : PropertyNavigation
    }

    fun propertyNavigation(
        context: JavaBoundContext,
        cursor: SourceLocation,
        selection: PropertySelection,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        snapshot: ProjectSnapshot = context.snapshot,
    ): PropertyNavigation? {
        val fromConsumer = selection != PropertySelection.DECLARATION
        val pair = scopedPair(context, snapshot, cursor.path, fromConsumer, allowUnrelatedModules = true,
            javaCaller = selection == PropertySelection.JAVA_ACCESS) ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withPropertyNavigation()
        val planner = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter(compiler))
        var result: PropertyNavigation? = null
        compiler.compileLibrary(pair.library, cancellation) { jar, classes, library ->
            val targets = library.symbols?.symbols.orEmpty().mapNotNull { symbol ->
                if (symbol.kind != Symbol.Kind.PROPERTY || (!fromConsumer && !cursor.selects(symbol.location))) {
                    return@mapNotNull null
                }
                val declaration = library.declarations[symbol.id] ?: return@mapNotNull null
                val kind = declaration.plainPropertyKind?.takeIf { it.isTopLevel } ?: return@mapNotNull null
                val owner = declaration.jvmOwner.takeIf { it in classes } ?: return@mapNotNull null
                if (planner.propertyDeclaration(snapshot, library, symbol.location.path, owner, symbol.name, kind) != symbol) {
                    return@mapNotNull null
                }
                val property = KotlinSavedUpstreamProperty(owner, symbol.name, symbol.id.value, kind.isMutable,
                    symbol.location, pair.scope)
                property to propertyAccessors(property)
            }
            if (targets.isEmpty()) return@compileLibrary
            val owners = targets.map { it.first.ownerBinaryName }.toSet()
            val compiled = compileMixedConsumer(context, pair, compiler, jar, owners, cancellation) { kotlin, java, conflicts ->
                if (conflicts.isNotEmpty() || java.warnings.isNotEmpty()) return@compileMixedConsumer
                val selected = targets.singleOrNull { (property, accessors) ->
                    when (selection) {
                        PropertySelection.DECLARATION -> true
                        PropertySelection.KOTLIN_ACCESS -> kotlin.externalCallableUsages.any {
                            cursor.selects(it.location) && it.propertyAccess != null &&
                                it.bindsProperty(accessors.getValue(KotlinSavedPropertyAccess.READ)) &&
                                selectsName(snapshot, it.location, property.propertyName)
                        }
                        PropertySelection.JAVA_ACCESS -> javaAccessorLocations(java, accessors).any {
                            cursor.selects(it.first)
                        }
                    }
                } ?: return@compileMixedConsumer
                val (property, accessors) = selected
                val refusal = when {
                    pair.competingClass(property.ownerBinaryName) -> ambiguousDefinition()
                    else -> accessors.values.firstNotNullOfOrNull { identity ->
                        verifyVisibleCallable(pair.visibleOutputs, jar, identity, publicStaticRequired = true)
                    }
                }
                if (refusal != null) {
                    result = PropertyNavigation.Refused(KotlinUpstreamDefinition.Refused(refusal.code, refusal.message))
                    return@compileMixedConsumer
                }
                val uses = propertyLocations(snapshot, property, accessors, library, kotlin, java)
                if (fromConsumer && uses.keys.none { cursor.selects(it) }) return@compileMixedConsumer
                result = PropertyNavigation.Ready(property, uses, if (fromConsumer) kotlin else library,
                    library.attestation.snapshotHash, java.snapshotHash)
            }
            if (!compiled) result = null
        }
        return result
    }

    private fun propertyAccessors(property: KotlinSavedUpstreamProperty): Map<KotlinSavedPropertyAccess, JdtJavaJvmIdentity> {
        val name = property.propertyName.replaceFirstChar(Char::uppercaseChar)
        fun accessor(role: KotlinPublicJvmAccessorRole) = JdtJavaJvmIdentity(
            JdtJavaJvmIdentityKind.CALLABLE, property.ownerBinaryName, role.prefix + name, role.descriptor,
        )
        return buildMap {
            put(KotlinSavedPropertyAccess.READ, accessor(KotlinPublicJvmAccessorRole.GETTER))
            if (property.isMutable) put(KotlinSavedPropertyAccess.WRITE, accessor(KotlinPublicJvmAccessorRole.SETTER))
        }
    }

    private fun SourceLocation.selects(location: SourceLocation) = path == location.path &&
        range.start >= location.range.start && range.start < location.range.end

    private fun KotlinCompilerExternalCallableUsage.bindsProperty(getter: JdtJavaJvmIdentity) =
        jvmOwner == getter.ownerBinaryName && callableName == getter.memberName && jvmDescriptor == getter.descriptor

    private fun selectsName(snapshot: ProjectSnapshot, location: SourceLocation, name: String): Boolean =
        selectsName(snapshot.files.singleOrNull { it.path == location.path }?.content, location, name)

    private fun selectsName(text: String?, location: SourceLocation, name: String): Boolean {
        if (text == null) return false
        return text.substring(TextEdits.offsetOf(text, location.range.start), TextEdits.offsetOf(text, location.range.end)) == name
    }

    private fun propertyLocations(
        snapshot: ProjectSnapshot,
        property: KotlinSavedUpstreamProperty,
        accessors: Map<KotlinSavedPropertyAccess, JdtJavaJvmIdentity>,
        library: KotlinCompilerDiagnosticsResult.Available,
        kotlin: KotlinCompilerDiagnosticsResult.Available,
        java: JdtJavaSemanticAnalysisResult,
    ): Map<SourceLocation, KotlinSavedPropertyAccess> {
        val getter = accessors.getValue(KotlinSavedPropertyAccess.READ)
        val kotlinAccesses = library.usages.filter { it.targetId.value == property.symbolId }
            .map { it.location to (it.propertyAccess ?: KotlinCompilerPropertyAccess.READ.takeUnless { property.isMutable }) } +
            kotlin.externalCallableUsages.filter { it.bindsProperty(getter) }.map { it.location to it.propertyAccess }
        val simpleKotlin = kotlinAccesses.mapNotNull { (location, access) ->
            if (!selectsName(snapshot, location, property.propertyName)) return@mapNotNull null
            when (access) {
                KotlinCompilerPropertyAccess.READ -> location to KotlinSavedPropertyAccess.READ
                KotlinCompilerPropertyAccess.WRITE -> location to KotlinSavedPropertyAccess.WRITE
                else -> null
            }
        }
        return (simpleKotlin + javaAccessorLocations(java, accessors)).groupBy({ it.first }, { it.second })
            .mapNotNull { (location, accesses) -> accesses.distinct().singleOrNull()?.let { location to it } }.toMap()
    }

    private fun javaAccessorLocations(
        java: JdtJavaSemanticAnalysisResult,
        accessors: Map<KotlinSavedPropertyAccess, JdtJavaJvmIdentity>,
    ): List<Pair<SourceLocation, KotlinSavedPropertyAccess>> {
        val javaCalls = java.invocations.filter { !it.methodBindingRecovered }
            .groupBy { SourceLocation(it.path, it.nameRange) }
        return java.bindingUses.filter { !it.recovered && !it.isImport && it.isKotlinBinaryOwner }.mapNotNull { use ->
            val access = accessors.entries.singleOrNull { it.value == use.jvmIdentity }?.key ?: return@mapNotNull null
            val location = SourceLocation(use.path, use.sourceRange)
            location.takeIf { javaCalls[it]?.singleOrNull()?.methodJvmIdentity == use.jvmIdentity }?.let { it to access }
        }
    }

    fun definition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult? {
        when (val property = propertyNavigation(context, cursor, PropertySelection.KOTLIN_ACCESS, toolchain, cancellation)) {
            is PropertyNavigation.Refused -> return MixedKotlinReadResult.Refused(property.failure.code, property.failure.message)
            is PropertyNavigation.Ready -> {
                val access = property.uses.entries.singleOrNull { cursor.selects(it.key) }?.value ?: return null
                return MixedKotlinReadResult.Available(
                    property.compiler, emptySet(), null, MixedKotlinJavaEvidence.CHECKED_JAVA_CONSUMER,
                    upstreamDefinition = KotlinUpstreamDefinition.Property(property.property, access),
                )
            }
            null -> Unit
        }
        val pair = scopedPair(context, context.snapshot, cursor.path, fromConsumer = true)
            ?: return transitiveDefinition(context, cursor, toolchain, cancellation)
        val compiler = KotlinCompilerDiagnostics(toolchain).withBinaryCallableReferences().withCancellation(cancellation)
        var definition: MixedKotlinReadResult? = null
        compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            val candidate = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar)).clean()
                ?: return@compileLibrary
            val binding = definitionBinding(candidate, cursor, classes, pair.application) ?: return@compileLibrary
            val declaration = upstreamDeclaration(catalogue, binding) ?: return@compileLibrary
            definition = when {
                pair.competingClass(binding.ownerBinaryName) -> ambiguousDefinition()
                else -> verifyVisibleDefinition(pair.visibleOutputs, jar, binding)
                    ?: kotlinDefinition(candidate, declaration, binding)
            }
        } ?: return transitiveDefinition(context, cursor, toolchain, cancellation)
        return definition ?: transitiveDefinition(context, cursor, toolchain, cancellation)
    }

    private fun transitiveDefinition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay? = null,
    ): MixedKotlinReadResult? {
        val snapshot = overlay?.providerSnapshot ?: context.snapshot
        val compiler = KotlinCompilerDiagnostics(toolchain).withBinaryCallableReferences().withCancellation(cancellation)
        var definition: MixedKotlinReadResult.Available? = null
        var localDefinition: MixedKotlinReadResult.Available? = null
        var qualifiedDependencyDraft = false
        for ((_, path) in constructorOwners(snapshot)) {
            if (cancellation.isCancellationRequested()) return null
            val (library, consumers) = constructorDownstream(context, snapshot, path, cursor.path) ?: continue
            val selected = consumers.singleOrNull { node ->
                node.project.files.any { it.path == cursor.path && it.languageId == "kotlin" }
            } ?: continue
            if (overlay != null) {
                val sourcePaths = (library.files + consumers.flatMap { it.project.files })
                    .filter { it.languageId == "kotlin" }.map { it.path }.toSet()
                if (overlay.document(cursor.path) == null || overlay.documents.any { it.path !in sourcePaths }) continue
                qualifiedDependencyDraft = qualifiedDependencyDraft ||
                    overlay.documents.any { doc -> selected.project.files.none { it.path == doc.path } }
            }
            val scope = selected.scope
            val sourceSetId = scope.kotlinSourceSetId ?: continue
            val provider = scope.buildModelProviderId
            val module = selected.project.buildModels.single { it.providerId == provider }.modules.single()
            val set = module.sourceSets.single { it.id == sourceSetId }
            val outputs = environment(context, provider, module, set)?.compileClasspath.orEmpty()
                .filter { it.moduleId == scope.ownerModuleId && it.dependencyScope in compileScopes && it.artifact == null }
                .map { snapshot.workspace.root.resolve(it.path).normalize() }
            var source: KotlinCompilerDiagnosticsResult.Available? = null
            var binding: JdtJavaJvmIdentity? = null
            var refusal: MixedKotlinReadResult.Refused? = null
            var local: MixedKotlinReadResult.Available? = null
            val owner = compileConstructorLibrary(context, library, provider, compiler, cancellation) { jar, classes, javaJar, _, _ ->
                if (classes.isEmpty() || classes.any { KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(library, it) })
                    return@compileConstructorLibrary
                val image = ConstructorImage(listOf(jar) + listOfNotNull(javaJar), classes)
                val compiled = compileConstructorConsumers(context, consumers, compiler, cancellation,
                    mapOf(scope.ownerModuleId to image)) ?: return@compileConstructorLibrary
                val candidate = compiled.singleOrNull { it.moduleId == scope.consumerModuleId }?.kotlin
                    ?: return@compileConstructorLibrary
                val identity = definitionBinding(candidate, cursor, classes, selected.project)
                if (identity == null) {
                    if (overlay == null) {
                        val evidence = MixedKotlinReadResult.Available(candidate, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES)
                        val target = MixedKotlinReadService.definition(context, cursor, evidence, candidate)
                        if (target?.path == cursor.path) local = evidence
                    }
                    return@compileConstructorLibrary
                }
                refusal = verifyVisibleDefinition(outputs, jar, identity)
                source = candidate
                binding = identity
            } ?: continue
            local?.let { localDefinition = it }
            val identity = binding ?: continue
            val location = upstreamDeclaration(owner.value, identity) ?: continue
            refusal?.let {
                val capturedTarget = overlay?.document(location.path) != null
                if (!capturedTarget || it.code != "kotlin.upstreamKotlinDefinitionStale") return it
            }
            if (definition != null) return ambiguousDefinition()
            val draftScope = overlay?.let { KotlinDownstreamMainReferenceScope(
                provider, scope.ownerModuleId, scope.ownerSourceSetId, scope.consumerModuleId,
                scope.javaSourceSetId, sourceSetId,
            ) }
            definition = kotlinDefinition(source ?: continue, location, identity, draftScope)
        }
        return definition ?: localDefinition ?: if (qualifiedDependencyDraft) {
            KotlinDraftAssist.draftDefinitionUnavailable().let { MixedKotlinReadResult.Refused(it.code, it.message) }
        } else null
    }

    fun draftDownstreamReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        includeDeclaration: Boolean,
        limit: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        functionsOnly: Boolean,
        includeAliases: Boolean,
        includeCallableReferences: Boolean,
        includeJavaMethodReferences: Boolean = false,
        includeJavaDrafts: Boolean = false,
    ): KotlinDraftAssistResult? {
        val cursor = SourceLocation(path, SourceRange(point, point))
        val graph = proveGraphReferences(context, path, toolchain, cancellation, overlay,
            includeAliases = includeAliases, includeCallableReferences = includeCallableReferences,
            includeJavaMethodReferences = includeJavaMethodReferences, includeJavaDrafts = includeJavaDrafts) { catalogue ->
            val target = catalogue.symbols?.symbols.orEmpty().singleOrNull {
                (it.kind == Symbol.Kind.FUNCTION || !functionsOnly && it.kind == Symbol.Kind.CLASS) &&
                    cursor.selects(it.location)
            } ?: return@proveGraphReferences null
            if (target.kind == Symbol.Kind.FUNCTION) return@proveGraphReferences target
            val owner = catalogue.declarations[target.id]?.jvmIdentity ?: return@proveGraphReferences null
            ownedClassDefinition(catalogue, owner)?.takeIf { it.location == target.location }
        } ?: graphFunctionReferencesFromCall(context, overlay.providerSnapshot, cursor, toolchain, cancellation,
            overlay, includeAliases, includeCallableReferences, includeJavaMethodReferences, includeJavaDrafts)
        if (graph != null && !cancellation.isCancellationRequested()) {
            val locations = graph.uses - graph.declaration + listOfNotNull(graph.declaration.takeIf { includeDeclaration })
            // The graph supplies the Java paths with compiler-proven bindings.
            val javaPaths = graph.uses.map { it.path }.filter { it.toString().endsWith(".java") }.toSet()
            val payload = KotlinDraftAssist.referencePayload(overlay.providerSnapshot, locations.toList(), limit, javaPaths)
            if (payload != null) return KotlinDraftAssistResult.Ready(
                payload.copy(downstreamIdentity = graph.identity, referenceSourceNames = graph.sourceNames),
                KotlinDraftAssist.hash(listOf(context.view.contextHash, overlay.baseSnapshotHash, overlay.overlayHash,
                    toolchain.provenance.projectionHash, path.toString(), point.toString())),
                null,
                mainDependencyScopes = graph.scopes,
            )
        }
        if (functionsOnly) return null
        val unavailable = KotlinDraftAssistResult.Refused(
            "kotlin.draftMainDependencyUnavailable", "A unique Kotlin MAIN dependency and its consumer could not be proven",
        )
        val snapshot = overlay.providerSnapshot
        val pair = scopedPair(context, snapshot, path, fromConsumer = false, allowUnrelatedModules = true)
            ?: return unavailable
        val libraryPaths = pair.library.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
        val applicationPaths = pair.application.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
        val documents = overlay.documents.map { it.path }.toSet()
        if (path !in documents || path !in libraryPaths || documents.none { it in applicationPaths } ||
            documents.any { it !in libraryPaths && it !in applicationPaths }
        ) return KotlinDraftAssistResult.Refused(
            "kotlin.draftSourceSetScopeUnavailable", "Every draft must belong to the selected Kotlin MAIN owner or its direct consumer",
        )

        val compiler = KotlinCompilerDiagnostics(toolchain)
        var response: KotlinDraftAssistResult = unavailable
        val library = compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            val symbols = catalogue.symbols?.symbols ?: return@compileLibrary
            val target = symbols.singleOrNull {
                it.kind == Symbol.Kind.CLASS && it.location.path == path &&
                    point >= it.location.range.start && point < it.location.range.end
            } ?: return@compileLibrary
            val owner = catalogue.declarations[target.id]?.jvmIdentity ?: return@compileLibrary
            if (owner !in classes || classes.any(pair::competingClass) ||
                ownedClass(catalogue, owner)?.location != target.location
            ) return@compileLibrary
            val constructor = symbols.singleOrNull {
                it.kind == Symbol.Kind.CONSTRUCTOR && catalogue.declarations[it.id]?.jvmOwner == owner
            } ?: return@compileLibrary
            val consumer = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar)).clean()
                ?: return@compileLibrary

            val ownerUses = catalogue.usages.filter { it.targetId == target.id || it.targetId == constructor.id }.map { it.location }
            val consumerTypes = consumer.externalTypeUsages.filter { it.jvmBinaryName == owner }.map { it.location }
            val consumerCalls = consumer.externalCallableUsages.filter {
                it.jvmOwner == owner && it.callableName == "<init>" && it.jvmDescriptor == CONSTRUCTOR
            }.map { it.location }
            if (ownerUses.any { it.path !in libraryPaths } ||
                (consumerTypes + consumerCalls).any { it.path !in applicationPaths }
            ) return@compileLibrary
            val locations = ownerUses + consumerTypes + consumerCalls + listOfNotNull(target.location.takeIf { includeDeclaration })
            val payload = KotlinDraftAssist.referencePayload(snapshot, locations, limit) ?: return@compileLibrary
            response = KotlinDraftAssistResult.Ready(
                payload,
                KotlinDraftAssist.hash(listOf(context.view.contextHash, overlay.baseSnapshotHash, overlay.overlayHash,
                    "downstream-type-references", path.toString(), point.toString(), toolchain.provenance.projectionHash,
                    catalogue.attestation.snapshotHash, consumer.attestation.snapshotHash, consumer.attestation.ephemeralClasspathHash)),
                null,
                pair.scope,
            )
        }
        if (cancellation.isCancellationRequested()) return KotlinDraftAssistResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        return if (library == null) unavailable else response
    }

    internal data class ProductionDependencyArchives(
        val archives: List<Path>,
        val moduleOutputs: Map<String, Set<Path>>,
        val classes: Set<String>,
        val expressionTypes: Map<String, DependencySourceType>,
    ) {
        val replacedOutputs: Set<Path> = moduleOutputs.values.flatten().toSet()
        val moduleIds: Set<String> get() = moduleOutputs.keys

        fun visibleToTest(
            model: BuildModel,
            owner: BuildModule,
            test: BuildSourceSet,
            environment: JavaBuildSourceSetContext,
            workspace: Path,
        ): Boolean {
            val declared = test.moduleDependencies.filter { it.scope in compileScopes }.map { it.targetModuleId }.toSet()
            if (declared.any { it != owner.id && it !in moduleOutputs }) return false
            val mavenVisible = if (model.providerId == "maven-effective-v1") {
                KotlinUpstreamJavaDefinition.mavenCompileModules(model, owner, test)
            } else emptySet()
            return moduleOutputs.all { (moduleId, outputs) ->
                val observed = environment.compileClasspath.filter { workspace.resolve(it.path).normalize() in outputs }
                if (observed.isEmpty()) {
                    moduleId in mavenVisible && outputs.none(Files::exists)
                } else observed.all { it.moduleId == moduleId && it.dependencyScope in compileScopes }
            }
        }
    }

    internal data class DependencySourceType(val source: KotlinExpressionTypeDeclaration, val archive: Path, val moduleId: String)

    internal fun expressionTypeDefinition(
        dependencies: ProductionDependencyArchives,
        visibleOutputs: Set<Path>,
        capturedDependencyDocuments: Set<Path>,
        evidence: MixedKotlinReadResult,
        javaOnly: Boolean = false,
    ): MixedKotlinReadResult {
        val available = evidence as? MixedKotlinReadResult.Available ?: return evidence
        val compiler = available.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return evidence
        val owner = compiler.typeDefinitionBinaryOwner ?: return evidence
        val declaration = dependencies.expressionTypes[owner] ?: return evidence
        val java = declaration.source.languageId == "java"
        if (javaOnly && !java) return evidence
        if (declaration.source.location.path in capturedDependencyDocuments)
            return available.copy(expressionTypeDefinition = declaration.source)
        val outputs = dependencies.moduleOutputs.getValue(declaration.moduleId).intersect(visibleOutputs).toList()
        val identity = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
        val refusal = verifyVisibleDefinition(outputs, declaration.archive, identity)
            ?: return available.copy(expressionTypeDefinition = declaration.source)
        if (!java) return refusal
        return when (refusal.code) {
            "kotlin.upstreamKotlinDefinitionStale" -> MixedKotlinReadResult.Refused(
                "kotlin.upstreamDefinitionStale", "The visible Java library class disagrees with the saved declaration",
            )
            "kotlin.upstreamKotlinDefinitionAmbiguous" -> MixedKotlinReadResult.Refused(
                "kotlin.upstreamDefinitionAmbiguous", "The Java library type has competing binary origins",
            )
            else -> MixedKotlinReadResult.Refused(
                "kotlin.expressionTypeDefinitionUnavailable", "The Java library class could not be verified",
            )
        }
    }

    internal fun <T : Any> withProductionLocalJavaNavigation(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        documents: Set<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        cursorProbe: KotlinCompilerCursorProbe? = null,
        consume: (ProjectSnapshot, KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, String) -> T?,
    ): T? {
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == kotlinModel.providerId && !it.generated
        } ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == owner.module.attributes["baseModelProvider"] && it.status == BuildModelStatus.AVAILABLE &&
                it.providerId in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val scope = mainScope(model, owner.module, owner.sourceSet) ?: return null
        val saved = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        return withProductionDependencies(context, saved, model, scope.module, toolchain, cancellation,
            allowEmpty = cursorProbe != null,
        ) { dependencies ->
            val view = project(context, snapshot, model, kotlinModel, scope, dependencies.replacedOutputs)
                ?: return@withProductionDependencies null
            val files = view.files.associate { it.path to it.languageId }
            if (files[path] != "kotlin" || documents.any { it !in files }) return@withProductionDependencies null
            val baseCompiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation)
            val compiler = cursorProbe?.let(baseCompiler::withCursorProbe) ?: baseCompiler
            val external = view.buildModels.flatMap { it.modules }.flatMap { it.sourceSets }
                .flatMap { it.classpathEntries }.distinct()
            if (dependencies.archives.any { MixedKotlinReadService.hasJavaClassCollision(it, external, snapshot.workspace.root) }) {
                throw JavaContextAuthorityException("kotlin.mixedJavaBinaryAmbiguous",
                    "A production dependency also exists on the external compile classpath")
            }
            var analysis: Pair<KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult>? = null
            var javaHash: String? = null
            val compiled = compileMixedConsumer(context, view, model.providerId, scope.java.id, compiler,
                dependencies.archives, dependencies.classes, cancellation, captureJavaOutput = { javaHash = it },
                verifyBootstrap = true, stageJavaSources = true,
            ) { kotlin, java, _ -> analysis = kotlin to java }
            val (kotlin, java) = analysis?.takeIf { compiled } ?: return@withProductionDependencies null
            consume(view, kotlin, java, javaHash ?: return@withProductionDependencies null)
        }
    }

    internal fun <T : Any> withProductionDependencies(
        context: JavaBoundContext,
        model: BuildModel,
        module: BuildModule,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureExpressionTypes: Boolean = false,
        expressionDraft: ProjectSnapshot? = null,
        capturedDependencyDocuments: Set<Path> = emptySet(),
        consume: (ProductionDependencyArchives) -> T?,
    ): T? = withProductionDependencies(
        context, KotlinJvmBuildModelIntegration.attach(expressionDraft ?: context.snapshot, toolchain),
        model, module, toolchain, cancellation, captureExpressionTypes, capturedDependencyDocuments, consume = consume,
    )

    private fun <T : Any> withProductionDependencies(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        model: BuildModel,
        module: BuildModule,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureExpressionTypes: Boolean = false,
        capturedDependencyDocuments: Set<Path> = emptySet(),
        allowEmpty: Boolean = false,
        consume: (ProductionDependencyArchives) -> T?,
    ): T? {
        val root = snapshot.workspace.root
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val modules = constructorModules(model, kotlinModel)
        val owner = modules.singleOrNull { it.module.id == module.id } ?: return null
        val visibility = ProductionCompileVisibility(context, model, modules, root, allowUnbuiltMavenOutputs = true)
        val graph = productionDependencies(owner, visibility) ?: return null
        val dependencies = graph.getValue(owner)
        if (dependencies.isEmpty()) {
            return if (allowEmpty && capturedDependencyDocuments.isEmpty())
                consume(ProductionDependencyArchives(emptyList(), emptyMap(), emptySet(), emptyMap()))
            else null
        }
        val ids = dependencies.map { it.module.id }.toSet()
        val nodes = (graph - owner).map { (candidate, upstream) ->
            val projected = projectCompileConsumer(context, snapshot, model, kotlinModel, candidate, upstream)
                ?: return null
            ConstructorConsumer(projected, KotlinSavedConstructorJavaCallers.DownstreamScope(
                model.providerId, owner.module.id, owner.kotlin.singleOrNull()?.baseKotlin?.id ?: return null,
                candidate.module.id, candidate.java.id, candidate.kotlin.singleOrNull()?.baseKotlin?.id,
                upstream.map { it.module.id },
            ))
        }
        if (capturedDependencyDocuments.isNotEmpty()) {
            val admitted = nodes.filter { it.scope.consumerModuleId in ids }.flatMap { dependency ->
                dependency.project.files.filter { it.languageId == "kotlin" }.map { it.path }
            }.toSet()
            if (!admitted.containsAll(capturedDependencyDocuments)) return null
        }
        val outputs = dependencies.associate { dependency ->
            dependency.module.id to dependency.outputs.map { root.resolve(it).normalize() }.toSet()
        }
        val compiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation)
        var result: T? = null
        val proof = compileConstructorConsumers(context, nodes, compiler, cancellation, emptyMap(), ids) { images ->
            val inputs = dependencies.map { images.getValue(it.module.id) }
            val classes = inputs.flatMap { it.classes }
            if (classes.size != classes.toSet().size || cancellation.isCancellationRequested()) {
                return@compileConstructorConsumers
            }
            context.authority.requireCurrent()
            val expressionTypes = if (captureExpressionTypes) dependencies.flatMap { dependency ->
                val moduleId = dependency.module.id
                val image = images.getValue(moduleId)
                val catalogue = image.kotlinCatalogue
                val kotlinArchive = image.jars.last()
                val kotlinTypes = catalogue?.symbols?.symbols.orEmpty().mapNotNull { symbol ->
                    if (symbol.kind !in setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM, Symbol.Kind.OBJECT))
                        return@mapNotNull null
                    val declaration = catalogue?.declarations?.get(symbol.id) ?: return@mapNotNull null
                    val owner = declaration.jvmIdentity
                    if (owner !in image.classes || declaration.visibility != KotlinDeclarationVisibility.PUBLIC)
                        return@mapNotNull null
                    owner to DependencySourceType(KotlinExpressionTypeDeclaration(symbol.location, symbol.name, "kotlin"),
                        kotlinArchive, moduleId)
                }
                val javaPaths = nodes.single { it.scope.consumerModuleId == moduleId }.project.files
                    .filter { it.languageId == "java" }.mapTo(hashSetOf()) { it.path }
                val javaTypes = if (image.javaClasses.isEmpty()) emptyList() else
                    context.view.analysis?.analysis?.symbols.orEmpty().mapNotNull { symbol ->
                        val identity = symbol.jvmIdentity ?: return@mapNotNull null
                        val owner = identity.ownerBinaryName
                        if (identity.kind != JdtJavaJvmIdentityKind.TYPE || owner !in image.javaClasses ||
                            symbol.path !in javaPaths || !isBoundJavaType(symbol, identity)) return@mapNotNull null
                        owner to DependencySourceType(KotlinExpressionTypeDeclaration(
                            SourceLocation(symbol.path, symbol.sourceRange), symbol.simpleName, "java"), image.jars.first(), moduleId)
                    }
                kotlinTypes + javaTypes
            }.groupBy({ it.first }, { it.second }).mapNotNull { (owner, declarations) ->
                declarations.singleOrNull()?.let { owner to it }
            }.toMap() else emptyMap()
            result = consume(ProductionDependencyArchives(inputs.flatMap { it.jars }, outputs, classes.toSet(), expressionTypes))
            context.authority.requireCurrent()
        }
        return result.takeIf { proof != null && !cancellation.isCancellationRequested() }
    }

    private fun productionDependencies(
        owner: ConstructorModule,
        visibility: ProductionCompileVisibility,
    ): Map<ConstructorModule, List<ConstructorModule>>? {
        val graph = mutableMapOf<ConstructorModule, List<ConstructorModule>>()
        val pending = ArrayDeque(listOf(owner))
        while (pending.isNotEmpty()) {
            val module = pending.removeFirst()
            if (module in graph) continue
            val dependencies = visibility.dependencies(module) ?: return null
            graph[module] = dependencies
            pending.addAll(dependencies)
        }
        return graph
    }

    fun workspaceDependencyDiagnostics(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        documents: Set<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult? {
        val compiler = KotlinCompilerDiagnostics(toolchain).let {
            if (documents.isEmpty()) it else it.withDraftDiagnosticRanges()
        }
        return withWorkspaceDependencyAnalyzer(
            context, snapshot, path, documents, toolchain, cancellation, compiler,
            includeJavaOnlySaved = false, unavailableCode = "kotlin.workspaceDependencyDiagnosticsUnavailable",
            refuse = { it },
        ) { analyze -> analyze(snapshot) }
    }

    internal fun <T : Any> withWorkspaceDependencyAnalyzer(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        documents: Set<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        selectedCompiler: KotlinCompilerDiagnostics,
        includeJavaOnlySaved: Boolean,
        unavailableCode: String,
        captureImportScope: Boolean = false,
        importMember: KotlinImportQuery? = null,
        javaImportMember: KotlinJavaImportQuery? = null,
        allowUnbuiltMavenOutputs: Boolean = false,
        refuse: (MixedKotlinReadResult.Refused) -> T,
        useAnalyzer: ((ProjectSnapshot) -> MixedKotlinReadResult) -> T,
    ): T? {

        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == kotlinModel.providerId && !it.generated
        } ?: return null
        val provider = owner.module.attributes["baseModelProvider"] ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.status == BuildModelStatus.AVAILABLE &&
                provider in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val scope = mainScope(model, owner.module, owner.sourceSet) ?: return null
        val modules = constructorModules(model, kotlinModel)
        val ownerModule = modules.singleOrNull { it.module.id == scope.module.id } ?: return null
        val visibility = ProductionCompileVisibility(context, model, modules, snapshot.workspace.root, allowUnbuiltMavenOutputs)
        val graph = productionDependencies(ownerModule, visibility) ?: return null
        if (graph.getValue(ownerModule).isEmpty()) return null
        if (!includeJavaOnlySaved && (graph.keys - ownerModule).none { it.kotlin.isNotEmpty() } &&
            documents.all { document ->
                ownerModule.java.sourceRoots.any(document::startsWith) ||
                    scope.kotlin.sourceRoots.any(document::startsWith)
            }
        ) return null
        val unavailable = MixedKotlinReadResult.Refused(unavailableCode,
            "The production dependency graph could not be rebuilt in the evaluated compiler scope")
        val nodes = graph.map { (module, dependencies) ->
            val source = projectCompileConsumer(context, snapshot, model, kotlinModel, module, dependencies)
                ?: return refuse(unavailable)
            ConstructorConsumer(source, KotlinSavedConstructorJavaCallers.DownstreamScope(
                provider, ownerModule.module.id, scope.baseKotlin.id, module.module.id, module.java.id,
                module.kotlin.singleOrNull()?.baseKotlin?.id, dependencies.map { it.module.id },
            ))
        }
        val selected = nodes.single { it.scope.consumerModuleId == ownerModule.module.id }
        // A hidden dependency may be rebuilt for its direct consumer but cannot contribute an editor document.
        val dependencyIds = selected.scope.compileModuleIds.toSet()
        val capturedDependencyFiles = nodes.filter { it.scope.consumerModuleId in dependencyIds }
            .flatMap { node -> node.project.files.map { it.path } }.toSet()
        val selectedFiles = selected.project.files.map { it.path }.toSet()
        if (documents.any { it !in selectedFiles && it !in capturedDependencyFiles }) {
            return refuse(MixedKotlinReadResult.Refused("kotlin.draftSourceSetScopeUnavailable",
                "Every draft document must belong to the selected production module or a visible compile dependency"))
        }
        val dependenciesCompiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation).let {
            if (importMember?.kind in setOf(KotlinImportKind.PROPERTY, KotlinImportKind.EXTENSION_PROPERTY)) {
                it.withImportBindings().withExternalJavaFieldBindings()
            } else it
        }
        val compiler = selectedCompiler.withCancellation(cancellation)
        var result: T? = null
        val proof = compileConstructorConsumers(context, nodes - selected, dependenciesCompiler, cancellation,
            emptyMap(), dependencyIds, importMember) { images ->
            val dependencies = selected.scope.compileModuleIds.map(images::getValue)
            val classes = dependencies.flatMap { it.classes }
            if (classes.size == classes.toSet().size && classes.none {
                    KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(selected.project, it)
                }
            ) {
                val allowDependencyDraftErrors = documents.any { it in capturedDependencyFiles }
                val classpath = dependencies.flatMap { it.jars }
                val importScope = if (captureImportScope) {
                    val standardLibrary = compiler.semanticStandardLibrary() ?: return@compileConstructorConsumers
                    val upstreamTypes = KotlinImportCatalog.topLevelClassVisibility(classpath, cancellation)
                        ?: return@compileConstructorConsumers
                    val javaFunctions = KotlinImportCatalog.javaStaticMembers(classpath, javaImportMember, cancellation)
                        ?: return@compileConstructorConsumers
                    val sourceSet = selected.project.buildModels.single { it.providerId == kotlinModel.providerId }
                        .modules.single().sourceSets.single()
                    KotlinImportCompileScope(
                        selected.project.files.filter { it.languageId == "java" }.map { it.path }.toSet(),
                        selected.project.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet(),
                        sourceSet.classpathEntries + listOf(standardLibrary),
                        workspaceDependencyTypes = upstreamTypes,
                        workspaceDependencyMembers = KotlinImportCatalog.mergeImportableMembers(dependencies.map { it.importMembers }),
                        javaStaticMembers = javaFunctions,
                    )
                } else null
                result = useAnalyzer { probe ->
                    val sources = probe.files.associateBy { it.path }
                    val files = selected.project.files.map { source -> sources[source.path] ?: return@useAnalyzer unavailable }
                    val projected = selected.copy(project = selected.project.copy(files = files))
                    selectedDependencyDiagnostics(
                        context, projected, path, compiler, classpath, classes.toSet(), cancellation, allowDependencyDraftErrors,
                        importScope, javaImportMember,
                    ) ?: unavailable
                }
            }
        }
        if (cancellation.isCancellationRequested()) return refuse(MixedKotlinReadResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        ))
        return if (proof == null) refuse(unavailable) else result ?: refuse(unavailable)
    }

    private fun selectedDependencyDiagnostics(
        context: JavaBoundContext,
        selected: ConstructorConsumer,
        path: Path,
        compiler: KotlinCompilerDiagnostics,
        classpath: List<Path>,
        owners: Set<String>,
        cancellation: SemanticCancellationToken,
        allowDependencyDraftErrors: Boolean,
        importScope: KotlinImportCompileScope?,
        javaImportMember: KotlinJavaImportQuery?,
    ): MixedKotlinReadResult? {
        val app = selected.project
        val appCompiler = compiler.withEphemeralClasspath(classpath)
        if (app.files.none { it.languageId == "java" }) {
            return MixedKotlinReadResult.Available(
                appCompiler.analyze(app), emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES,
                importScope = importScope,
            )
        }
        val javaSnapshot = consumerJavaInputs(
            context, app, selected.scope.buildModelProviderId, selected.scope.javaSourceSetId, compiler, classpath,
        ) ?: return null
        val javaPaths = javaSnapshot.files.map { it.path }.toSet()
        var kotlin: KotlinCompilerDiagnosticsResult? = null
        var javaTypes: Map<String, Boolean>? = null
        var javaFunctions: Map<String, Set<JdtJavaJvmIdentity>>? = null
        fun collectJavaImportTypes(javaJar: Path) {
            if (importScope == null) return
            javaTypes = KotlinImportCatalog.topLevelClassVisibility(listOf(javaJar), cancellation)
            javaFunctions = KotlinImportCatalog.javaStaticMembers(listOf(javaJar), javaImportMember, cancellation)
        }
        fun provedImportScope(): KotlinImportCompileScope? {
            val scope = importScope ?: return null
            val types = javaTypes ?: return null
            val functions = javaFunctions ?: return null
            return scope.copy(capturedJavaTypes = types, javaStaticMembers =
                KotlinImportCatalog.mergeImportableMembers(listOf(scope.javaStaticMembers, functions)))
        }
        fun analyze(javaJar: Path) {
            if (!cancellation.isCancellationRequested() &&
                jarClasses(javaJar).none { it in owners } &&
                !MixedKotlinReadService.hasJavaClassCollision(javaJar, javaSnapshot.modules.single().classpathEntries, app.workspace.root)
            ) {
                collectJavaImportTypes(javaJar)
                kotlin = appCompiler.analyzeWithAdditionalClasspath(app, listOf(javaJar))
            }
        }
        val java = JavaEphemeralCompiler(cancellation = cancellation).compile(javaSnapshot) { analyze(it) }
        val proven = when (java) {
            is JavaEphemeralCompilationResult.Available -> java
            is JavaEphemeralCompilationResult.Refused -> {
                if (java.code != "jvm.javaCompilationFailed") return MixedKotlinReadResult.Refused(java.code, java.message)
                val bootstrap = KotlinSavedJvmCompiler.bootstrapJava(
                    appCompiler, app, javaSnapshot, { !cancellation.isCancellationRequested() }, cancellation, ::analyze,
                )
                if (bootstrap.java == null && importScope == null && allowDependencyDraftErrors && javaSnapshot.files.all { file ->
                        context.snapshot.files.any { it.path == file.path && it.content == file.content }
                    }
                ) {
                    // K2 reads the unchanged local Java sources during the first mixed compilation.
                    // An error in Kotlin can prevent that compilation from producing classes for javac.
                    val sourceView = bootstrap.kotlin as? KotlinCompilerDiagnosticsResult.Available
                    val errors = sourceView?.diagnostics.orEmpty().filter { it.severity == Diagnostic.Severity.ERROR }
                    if (sourceView?.attestation?.process != null && sourceView.attestation.snapshotHash == app.hash &&
                        errors.isNotEmpty() && errors.all {
                            it.location?.path == path && it.locationPrecision == DiagnosticLocationPrecision.EXACT_RANGE
                        }
                    ) return MixedKotlinReadResult.Available(
                        sourceView, javaPaths, null, MixedKotlinJavaEvidence.KOTLIN_ERRORS_BEFORE_JAVA,
                    )
                }
                bootstrap.java as? JavaEphemeralCompilationResult.Available ?:
                    return MixedKotlinReadService.diagnosticsWhenKotlinPreventsJavaCompilation(
                        context, app.copy(modules = javaSnapshot.modules), app, path, appCompiler,
                        app.buildModels.flatMap { it.modules }.flatMap { it.sourceSets }.flatMap { it.classpathEntries },
                        cancellation, { appCompiler.analyzeWithAdditionalClasspath(app, it) }, ::collectJavaImportTypes,
                    ).let { if (it is MixedKotlinReadResult.Available) it.copy(importScope = provedImportScope()) else it }
            }
        }
        val result = kotlin?.takeIf { it.attestation.snapshotHash == app.hash } ?: return null
        return MixedKotlinReadResult.Available(result, javaPaths, proven.outputHash, MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES,
            importScope = provedImportScope())
    }

    fun draftDiagnostics(
        context: JavaBoundContext,
        draft: ProjectSnapshot,
        path: Path,
        documents: Set<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult? {
        val pair = draftPair(context, draft, path, documents) ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withDraftDiagnosticRanges()
        var analysis: KotlinCompilerDiagnosticsResult? = null
        val library = compiler.compileLibrary(pair.library, cancellation) { jar, classes, _ ->
            if (classes.none(pair::competingClass)) {
                analysis = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar))
            }
        }
        if (cancellation.isCancellationRequested()) return MixedKotlinReadResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        val result = analysis?.takeIf { library != null } ?: return MixedKotlinReadResult.Refused(
            "kotlin.draftMainDependencyUnavailable", "The Kotlin MAIN dependency draft could not be compiled with a unique classpath origin",
        )
        return MixedKotlinReadResult.Available(
            result, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES,
            draftMainDependencyScope = pair.scope,
        )
    }

    fun draftCompletion(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        replacement: SourceRange,
        receiverStart: SourcePosition,
        prefix: String,
        limit: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documentAuthorityVerified: Boolean,
    ): KotlinDraftAssistResult? {
        val draft = overlay.providerSnapshot
        val pair = draftPair(context, draft, path, overlay.documents.map { it.path }.toSet()) ?: return null
        if (!documentAuthorityVerified) return KotlinDraftAssistResult.Refused(
            "kotlin.draftAuthorityStale", "Expected Kotlin document version and digest are required",
        )
        val text = overlay.document(path)?.content ?: return null
        val start = TextEdits.offsetOf(text, replacement.start)
        val end = TextEdits.offsetOf(text, replacement.end)
        val receiver = TextEdits.offsetOf(text, receiverStart)
        val compiler = KotlinCompilerDiagnostics(toolchain)
        var completion: KotlinDraftAssistResult.Ready? = null
        val library = compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            if (classes.any(pair::competingClass)) return@compileLibrary
            val repaired = KotlinDraftAssist.withSource(pair.application, path, text.replaceRange(receiver, end, "kotlin.Unit"))
            val baseline = compiler.analyzeWithAdditionalClasspath(repaired, listOf(jar)).clean() ?: return@compileLibrary
            val candidates = catalogue.symbols?.symbols.orEmpty().filter { symbol ->
                val declaration = catalogue.declarations[symbol.id]
                symbol.kind == Symbol.Kind.FUNCTION && symbol.name.startsWith(prefix) &&
                    declaration?.visibility == KotlinDeclarationVisibility.PUBLIC && !declaration.isTopLevelFunction &&
                    declaration.jvmOwner in classes && declaration.jvmName == symbol.name &&
                    declaration.jvmDescriptor.startsWith("()")
            }.groupBy(Symbol::name)
            val proofs = mutableListOf(baseline.attestation.snapshotHash, baseline.attestation.ephemeralClasspathHash)
            val items = candidates.toSortedMap().entries.take(limit).mapNotNull { (name, declarations) ->
                if (cancellation.isCancellationRequested()) return@mapNotNull null
                val insertion = "$name()"
                val probe = KotlinDraftAssist.withSource(pair.application, path, text.replaceRange(start, end, insertion))
                val verified = compiler.analyzeWithAdditionalClasspath(probe, listOf(jar)).clean() ?: return@mapNotNull null
                val range = SourceRange(replacement.start,
                    SourcePosition(replacement.start.line, replacement.start.character + name.length))
                val call = verified.externalCallableUsages.singleOrNull {
                    it.location == SourceLocation(path, range) && it.callableName == name
                } ?: return@mapNotNull null
                val target = declarations.singleOrNull {
                    val declaration = catalogue.declarations.getValue(it.id)
                    declaration.jvmOwner == call.jvmOwner && declaration.jvmDescriptor == call.jvmDescriptor
                } ?: return@mapNotNull null
                val signature = KotlinDraftAssist.signature(pair.library, target) ?: return@mapNotNull null
                proofs += verified.attestation.snapshotHash
                SemanticCompletionItem(name, Symbol.Kind.FUNCTION, detail = signature.label,
                    insertText = insertion, replacementRange = replacement)
            }
            completion = KotlinDraftAssistResult.Ready(
                KotlinDraftAssistPayload.Completion(items),
                KotlinDraftAssist.hash(listOf(context.view.contextHash, overlay.baseSnapshotHash, overlay.overlayHash,
                    "completion", path.toString(), replacement.toString(), toolchain.provenance.projectionHash) + proofs),
                null,
                pair.scope,
            )
        }
        if (cancellation.isCancellationRequested()) return KotlinDraftAssistResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        return completion?.takeIf { library != null } ?: KotlinDraftAssistResult.Refused(
            "kotlin.draftMainDependencyUnavailable", "The Kotlin MAIN dependency or consumer receiver could not be compiled with a unique classpath origin",
        )
    }

    fun draftCallAssist(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        path: Path,
        point: SourcePosition,
        slot: KotlinDraftAssist.MemberCallSlot?,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documentAuthorityVerified: Boolean,
    ): KotlinDraftAssistResult? {
        val definition = kind == KotlinDraftAssistKind.DEFINITION
        val pair = draftPair(context, overlay.providerSnapshot, path, overlay.documents.map { it.path }.toSet(),
            requireLibraryDocument = !definition) ?: return if (definition && documentAuthorityVerified) {
                graphDraftDefinition(context, overlay, path, point, toolchain, cancellation)
            } else null
        if (!documentAuthorityVerified) return KotlinDraftAssistResult.Refused(
            "kotlin.draftAuthorityStale", "Expected Kotlin document version and digest are required",
        )
        val unsupported = if (definition) KotlinDraftAssist.draftDefinitionUnavailable() else KotlinDraftAssistResult.Refused(
            "kotlin.draftShapeUnsupported", "The position has no proven Kotlin dependency member or positional call signature",
        )
        if (kind == KotlinDraftAssistKind.SIGNATURE_HELP && slot == null) return unsupported
        val text = overlay.document(path)?.content ?: return null
        val diagnostics = KotlinCompilerDiagnostics(toolchain)
        val compiler = if (definition) diagnostics.withBinaryCallableReferences() else diagnostics
        var response: KotlinDraftAssistResult = if (definition) unsupported else KotlinDraftAssistResult.Refused(
            "kotlin.draftMainDependencyUnavailable", "The Kotlin MAIN dependency or consumer draft could not be compiled with a unique classpath origin",
        )
        compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            if (classes.any(pair::competingClass)) return@compileLibrary
            response = unsupported
            val probe = if (slot?.openSuffixRange != null) {
                val candidates = catalogue.symbols?.symbols.orEmpty().filter { it.kind == Symbol.Kind.FUNCTION && it.name == slot.name }
                val candidate = candidates.singleOrNull() ?: return@compileLibrary
                val signature = KotlinDraftAssist.signature(pair.library, candidate) ?: return@compileLibrary
                val missing = signature.parameters.size - slot.argumentCount
                if (missing <= 0) return@compileLibrary
                val suffix = List(missing) { "kotlin.TODO()" }.joinToString(", ") + ")"
                KotlinDraftAssist.withSource(pair.application, path, text.replaceRange(slot.openSuffixRange, suffix))
            } else pair.application
            val verified = compiler.analyzeWithAdditionalClasspath(probe, listOf(jar)).clean() ?: return@compileLibrary
            val planner = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter())
            val bindings = verified.externalCallableUsages.filter { usage ->
                usage.location.path == path && if (slot != null) usage.location.range == slot.nameRange
                else point >= usage.location.range.start && point < usage.location.range.end
            }
            val reference = if (definition) verified.binaryReferenceAt(SourceLocation(path, SourceRange(point, point))) else null
            val binding = reference ?: bindings.filter { usage ->
                !definition || usage.kotlinImportName == null || usage.kotlinImportHasReceiver ||
                    functionCallSpelling(text, usage, planner, includeAliases = true) != null
            }.distinct().singleOrNull() ?: return@compileLibrary
            val member = draftLibraryMember(catalogue, classes, binding, allowTopLevel = definition) ?: return@compileLibrary
            val payload = if (definition) {
                val identity = JdtJavaJvmIdentity(
                    JdtJavaJvmIdentityKind.CALLABLE, binding.jvmOwner, binding.callableName, binding.jvmDescriptor,
                )
                if (overlay.document(member.location.path) != null) {
                    KotlinDraftAssistPayload.Definition(member.location, identity,
                        origin = KotlinDraftDefinitionOrigin.UPSTREAM_KOTLIN_DRAFT)
                } else {
                    if (catalogue.declarations[member.id]?.isTopLevelFunction != true) return@compileLibrary
                    verifyVisibleCallable(pair.visibleOutputs, jar, identity)?.let { refusal ->
                        response = KotlinDraftAssistResult.Refused(refusal.code, refusal.message)
                        return@compileLibrary
                    }
                    val source = pair.library.files.singleOrNull { it.path == member.location.path } ?: return@compileLibrary
                    KotlinDraftAssistPayload.Definition(member.location, identity, KotlinDraftAssist.hash(listOf(source.content)),
                        KotlinDraftDefinitionOrigin.UPSTREAM_KOTLIN_SAVED)
                }
            } else {
                val signature = KotlinDraftAssist.signature(pair.library, member) ?: return@compileLibrary
                if (slot == null) KotlinDraftAssistPayload.Hover(binding.location.range, signature.label)
                else {
                    if (slot.openSuffixRange == null && slot.argumentCount != signature.parameters.size) return@compileLibrary
                    KotlinDraftAssistPayload.SignatureHelp(signature, slot.activeParameter)
                }
            }
            val evidence = verified.attestation
            response = KotlinDraftAssistResult.Ready(
                payload,
                KotlinDraftAssist.hash(listOf(context.view.contextHash, overlay.baseSnapshotHash, overlay.overlayHash,
                    kind.name, path.toString(), point.toString(), toolchain.provenance.projectionHash,
                    evidence.snapshotHash, evidence.ephemeralClasspathHash)),
                null,
                pair.scope,
            )
        }
        if (cancellation.isCancellationRequested()) return KotlinDraftAssistResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        if (definition && (response as? KotlinDraftAssistResult.Refused)?.code == "kotlin.draftDefinitionUnavailable") return graphDraftDefinition(context, overlay, path, point, toolchain, cancellation) ?: response
        return response
    }

    private fun graphDraftDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult? {
        val result = transitiveDefinition(context, SourceLocation(path, SourceRange(point, point)), toolchain, cancellation, overlay)
        if (cancellation.isCancellationRequested()) return KotlinDraftAssistResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        return when (result) {
            is MixedKotlinReadResult.Refused -> KotlinDraftAssistResult.Refused(result.code, result.message)
            is MixedKotlinReadResult.Available -> {
                val target = result.upstreamDefinition as? KotlinUpstreamDefinition.Available ?: return null
                val scope = target.mainDependencyScope ?: return null
                val evidence = result.compiler.clean()?.attestation ?: return null
                val captured = overlay.document(target.location.path)
                val digest = if (captured != null) null else {
                    val saved = context.snapshot.files.singleOrNull { it.path == target.location.path } ?: return null
                    KotlinDraftAssist.hash(listOf(saved.content))
                }
                KotlinDraftAssistResult.Ready(
                    KotlinDraftAssistPayload.Definition(target.location, target.identity, digest,
                        if (captured == null) KotlinDraftDefinitionOrigin.UPSTREAM_KOTLIN_SAVED
                        else KotlinDraftDefinitionOrigin.UPSTREAM_KOTLIN_DRAFT),
                    KotlinDraftAssist.hash(listOf(context.view.contextHash, overlay.baseSnapshotHash, overlay.overlayHash,
                        KotlinDraftAssistKind.DEFINITION.name, path.toString(), point.toString(), toolchain.provenance.projectionHash,
                        evidence.snapshotHash, evidence.ephemeralClasspathHash)),
                    null, scope,
                )
            }
            null -> null
        }
    }

    private fun draftLibraryMember(
        catalogue: KotlinCompilerDiagnosticsResult.Available,
        classes: Set<String>,
        binding: KotlinCompilerExternalCallableUsage,
        allowTopLevel: Boolean,
    ): Symbol? {
        if (binding.jvmOwner !in classes) return null
        return catalogue.symbols?.symbols.orEmpty().singleOrNull { symbol ->
            val declaration = catalogue.declarations[symbol.id]
            symbol.kind == Symbol.Kind.FUNCTION && symbol.name == binding.callableName &&
                declaration?.visibility == KotlinDeclarationVisibility.PUBLIC && (allowTopLevel || !declaration.isTopLevelFunction) &&
                declaration.jvmOwner == binding.jvmOwner && declaration.jvmName == binding.callableName &&
                declaration.jvmDescriptor == binding.jvmDescriptor
        }
    }

    fun draftImport(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        site: KotlinDraftAssist.MissingImportSite?,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult? {
        val documents = overlay.documents.map { it.path }.toSet()
        val pair = draftPair(context, overlay.providerSnapshot, path, documents) ?: return null
        val unavailable = KotlinDraftAssistResult.Refused(
            "kotlin.missingImportUnavailable", "A single compiler-proven import from the dependency draft cannot be proposed",
        )
        val ambiguous = KotlinDraftAssistResult.Refused(
            "kotlin.missingImportAmbiguous", "The selected name has competing JVM candidates in the dependency or consumer",
        )
        if (site == null) return unavailable
        val text = overlay.document(path)?.content ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain).withDraftDiagnosticRanges().withImportBindings()
        val standardLibrary = compiler.semanticStandardLibrary() ?: return unavailable
        val sourceSet = pair.application.buildModels.single { it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID }
            .modules.single().sourceSets.single()
        val sources = pair.application.files.groupBy { it.languageId }
        val kotlinPaths = sources["kotlin"].orEmpty().map { it.path }.toSet()
        val javaSources = sources["java"].orEmpty()
        // This projection compiles the consumer Kotlin independently of Java. A Java source
        // mentioning the name needs a separate source binding proof before the edit.
        if (javaSources.any { site.name in it.content }) return unavailable
        val scope = KotlinImportCompileScope(emptySet(), kotlinPaths, sourceSet.classpathEntries + listOf(standardLibrary))
        var response: KotlinDraftAssistResult = unavailable
        compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            val matchingClasses = classes.filter { it.substringAfterLast('.') == site.name }
            if (matchingClasses.isEmpty()) return@compileLibrary
            if (matchingClasses.size > 1 || matchingClasses.any(pair::competingClass)) {
                response = ambiguous
                return@compileLibrary
            }
            val owner = matchingClasses.single()
            val declaration = catalogue.symbols?.symbols.orEmpty().singleOrNull { symbol ->
                val evidence = catalogue.declarations[symbol.id]
                symbol.kind == Symbol.Kind.CLASS && symbol.name == site.name && symbol.location.path in documents &&
                    evidence?.jvmOwner == owner && evidence.isTopLevelDeclaration &&
                    evidence.visibility == KotlinDeclarationVisibility.PUBLIC
            } ?: return@compileLibrary
            if (classes.any(pair::competingClass)) return@compileLibrary
            val initial = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar))
                as? KotlinCompilerDiagnosticsResult.Available ?: return@compileLibrary
            if (!KotlinDraftAssist.unresolvedImportType(initial, path, site)) return@compileLibrary
            val proofs = mutableListOf(initial.attestation.snapshotHash, initial.attestation.ephemeralClasspathHash)
            fun compile(draft: String): KotlinCompilerDiagnosticsResult.Available? {
                if (cancellation.isCancellationRequested()) return null
                return compiler.analyzeWithAdditionalClasspath(KotlinDraftAssist.withSource(pair.application, path, draft), listOf(jar))
                    .clean()?.also { proofs += it.attestation.snapshotHash }
            }
            val found = KotlinImportCatalog.find(pair.application, path, site.offset, site.name, context, scope,
                (documents intersect kotlinPaths) - path, cancellation, upstreamTypes = mapOf(owner to true)) {
                compile(site.neutralize(text))
            }
            if (found == KotlinImportCandidateResult.Ambiguous) {
                response = ambiguous
                return@compileLibrary
            }
            val candidate = (found as? KotlinImportCandidateResult.Unique)?.candidate
                ?.takeIf { it.qualifiedName == owner && it.kotlinSymbol == null } ?: return@compileLibrary
            val action = KotlinDraftAssist.proveImport(path, text, site, candidate, compile = ::compile) ?: return@compileLibrary
            response = KotlinDraftAssistResult.Ready(
                action,
                KotlinDraftAssist.hash(listOf(context.view.contextHash, overlay.baseSnapshotHash, overlay.overlayHash,
                    "quickFix", path.toString(), declaration.location.toString(), toolchain.provenance.projectionHash) + proofs),
                null,
                pair.scope,
            )
        }
        if (cancellation.isCancellationRequested()) return KotlinDraftAssistResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        return response
    }

    private fun draftPair(
        context: JavaBoundContext,
        draft: ProjectSnapshot,
        path: Path,
        documents: Set<Path>,
        requireLibraryDocument: Boolean = true,
    ): ScopedPair? {
        val pair = scopedPair(context, draft, path, fromConsumer = true, allowUnrelatedModules = true) ?: return null
        val libraryPaths = pair.library.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
        val applicationPaths = pair.application.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
        if (path !in documents || path !in applicationPaths || requireLibraryDocument && documents.none { it in libraryPaths } ||
            documents.any { !it.toString().endsWith(".kt") || it !in libraryPaths && it !in applicationPaths }
        ) return null

        return pair
    }

    private fun definitionBinding(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cursor: SourceLocation,
        classes: Set<String>,
        consumer: ProjectSnapshot? = null,
    ): JdtJavaJvmIdentity? {
        if (consumer != null) compiler.binaryReferenceAt(cursor)?.let {
            return callableIdentity(it).takeIf { identity -> identity.ownerBinaryName in classes }
        }
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val calls = compiler.externalCallableUsages.filter {
            contains(it.location) && (consumer != null || it.callableName == "<init>")
        }.distinct()
        if (calls.isNotEmpty()) {
            val source = consumer?.files?.singleOrNull { it.path == cursor.path && it.languageId == "kotlin" }?.content
            val planner = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter())
            return calls.filter { call ->
                if (call.callableName == "<init>") consumer != null || call.jvmDescriptor == CONSTRUCTOR
                else call.propertyAccess == null && source != null &&
                    functionCallSpelling(source, call, planner, includeAliases = true) != null
            }.map { call ->
                JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, call.jvmOwner, call.callableName, call.jvmDescriptor)
            }.distinct().singleOrNull()?.takeIf { it.ownerBinaryName in classes }
        }

        val owner = compiler.externalTypeUsages.filter { contains(it.location) }.map { it.jvmBinaryName }
            .distinct().singleOrNull()?.takeIf { it in classes } ?: return null
        return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
    }

    private fun upstreamDeclaration(
        catalogue: KotlinCompilerDiagnosticsResult.Available,
        identity: JdtJavaJvmIdentity,
    ): SourceLocation? = if (isFunctionDefinition(identity)) ownedTopLevelFunction(catalogue, identity)?.location
        else ownedClassDefinition(catalogue, identity.ownerBinaryName)?.location

    internal fun ownedTopLevelFunction(
        catalogue: KotlinCompilerDiagnosticsResult.Available,
        identity: JdtJavaJvmIdentity,
    ): Symbol? = catalogue.symbols?.symbols.orEmpty().singleOrNull { symbol ->
        val declaration = catalogue.declarations[symbol.id] ?: return@singleOrNull false
        symbol.kind == Symbol.Kind.FUNCTION && symbol.name == identity.memberName &&
            declaration.isTopLevelFunction && declaration.visibility == KotlinDeclarationVisibility.PUBLIC &&
            !declaration.hasExtensionReceiver && !declaration.isSuspendFunction && !declaration.hasJvmNameEffect &&
            declaration.jvmOwner == identity.ownerBinaryName && declaration.jvmName == identity.memberName &&
            declaration.jvmDescriptor == identity.descriptor
    }

    private fun ownedNamedFunction(
        snapshot: ProjectSnapshot,
        catalogue: KotlinCompilerDiagnosticsResult.Available,
        identity: JdtJavaJvmIdentity,
    ): Symbol? = catalogue.symbols?.symbols.orEmpty().singleOrNull { symbol ->
        val declaration = catalogue.declarations[symbol.id] ?: return@singleOrNull false
        if (symbol.kind != Symbol.Kind.FUNCTION || symbol.name == identity.memberName ||
            !declaration.hasJvmNameEffect || declaration.isSuspendFunction || declaration.jvmOwner != identity.ownerBinaryName ||
            declaration.jvmName != identity.memberName || declaration.jvmDescriptor != identity.descriptor) {
            return@singleOrNull false
        }
        val text = snapshot.files.singleOrNull { it.path == symbol.location.path && it.languageId == "kotlin" }?.content
            ?: return@singleOrNull false
        KotlinSavedPrivateRename.fixedJvmNameFunction(symbol, declaration, text, KotlinDeclarationVisibility.PUBLIC)
    }

    private fun isFunctionDefinition(identity: JdtJavaJvmIdentity): Boolean =
        identity.kind == JdtJavaJvmIdentityKind.CALLABLE && identity.memberName != "<init>"

    private fun verifyVisibleDefinition(
        outputs: List<Path>,
        jar: Path,
        identity: JdtJavaJvmIdentity,
    ): MixedKotlinReadResult.Refused? =
        when {
            isFunctionDefinition(identity) -> verifyVisibleCallable(outputs, jar, identity, publicStaticRequired = true)
            identity.kind == JdtJavaJvmIdentityKind.CALLABLE ->
                verifyVisibleCallable(outputs, jar, identity, publicConstructorRequired = true)
            // A type use selects the class, so compare every initializer without selecting an overload.
            else -> verifyVisibleCallable(outputs, jar, JdtJavaJvmIdentity(
                JdtJavaJvmIdentityKind.CALLABLE, identity.ownerBinaryName, "<init>", CONSTRUCTOR,
            ))
        }

    private fun kotlinDefinition(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        location: SourceLocation,
        identity: JdtJavaJvmIdentity,
        scope: KotlinDownstreamMainReferenceScope? = null,
    ) = MixedKotlinReadResult.Available(
        compiler, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES,
        upstreamDefinition = KotlinUpstreamDefinition.Available(location, identity, KotlinUpstreamDefinitionOrigin.KOTLIN_SOURCE, scope),
    )

    private fun KotlinCompilerDiagnostics.compileLibrary(
        library: ProjectSnapshot,
        cancellation: SemanticCancellationToken,
        consume: (Path, Set<String>, KotlinCompilerDiagnosticsResult.Available) -> Unit,
    ): KotlinCompilerDiagnosticsResult.Available? = analyzeWithCompiledSymbolOutput(library) { output, catalogue ->
        if (!cancellation.isCancellationRequested() && catalogue.symbolFailure == null) {
            val jar = output.parent.resolve(".refactorkit-downstream-library.jar")
            val classes = KotlinTestSourceReads.archive(listOf(output), jar, cancellation)
            consume(jar, classes, catalogue)
        }
    }.clean()

    private fun ownedClassDefinition(compiler: KotlinCompilerDiagnosticsResult.Available, owner: String): Symbol? {
        val symbols = compiler.symbols?.symbols ?: return null
        val type = symbols.singleOrNull {
            it.kind == Symbol.Kind.CLASS && compiler.declarations[it.id]?.jvmIdentity == owner
        } ?: return null
        val declaration = compiler.declarations[type.id] ?: return null
        if (!declaration.isTopLevelDeclaration || declaration.visibility != KotlinDeclarationVisibility.PUBLIC ||
            declaration.isDataClass || declaration.isValueClass || declaration.isSealedClass
        ) return null
        return type
    }

    private fun ownedClass(compiler: KotlinCompilerDiagnosticsResult.Available, owner: String): Symbol? {
        val type = ownedClassDefinition(compiler, owner) ?: return null
        val symbols = compiler.symbols?.symbols ?: return null
        val constructor = symbols.filter { it.kind == Symbol.Kind.CONSTRUCTOR }.mapNotNull { compiler.declarations[it.id] }
            .singleOrNull { it.jvmOwner == owner } ?: return null
        if (constructor.visibility != KotlinDeclarationVisibility.PUBLIC || constructor.jvmName != "<init>" ||
            constructor.jvmDescriptor != CONSTRUCTOR
        ) return null
        return type
    }

    private fun verifyVisibleCallable(
        outputs: List<Path>,
        jar: Path,
        identity: JdtJavaJvmIdentity,
        publicStaticRequired: Boolean = false,
        publicConstructorRequired: Boolean = false,
    ): MixedKotlinReadResult.Refused? {
        val entry = identity.ownerBinaryName.replace('.', '/') + ".class"
        fun stale() = MixedKotlinReadResult.Refused(
            "kotlin.upstreamKotlinDefinitionStale", "The visible upstream binary disagrees with the saved Kotlin callable signatures",
        )
        fun unqualified() = MixedKotlinReadResult.Refused(
            "kotlin.draftDefinitionUnavailable", "The rebuilt Kotlin class does not prove the selected declaration",
        )
        val fresh = runCatching { KotlinUpstreamJavaDefinition.signatures(jar, entry, identity) }.getOrNull()
            ?: return unqualified()
        if (publicStaticRequired && fresh.none { it.descriptor == identity.descriptor && it.isPublicStatic }) return unqualified()
        if (publicConstructorRequired && fresh.none {
                it.descriptor == identity.descriptor && java.lang.reflect.Modifier.isPublic(it.modifiers)
            }) return unqualified()
        return try {
            val observed = outputs.mapNotNull { output ->
                val signatures = KotlinUpstreamJavaDefinition.signatures(output, entry, identity)
                if (signatures == null && Files.isRegularFile(output, NOFOLLOW_LINKS)) return stale()
                signatures
            }
            when {
                observed.size > 1 -> ambiguousDefinition()
                observed.singleOrNull()?.let { it != fresh } == true -> stale()
                else -> null
            }
        } catch (_: Exception) {
            stale()
        }
    }

    private fun ambiguousDefinition() = MixedKotlinReadResult.Refused(
        "kotlin.upstreamKotlinDefinitionAmbiguous", "The upstream Kotlin declaration has competing compile classpath origins",
    )

    private data class ScopedPair(
        val library: ProjectSnapshot,
        val application: ProjectSnapshot,
        val visibleOutputs: List<Path>,
        val scope: KotlinDownstreamMainReferenceScope,
    ) {
        fun competingClass(owner: String): Boolean =
            KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(library, owner) ||
                KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(application, owner)
    }

    private fun scopedPair(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        fromConsumer: Boolean,
        allowUnrelatedModules: Boolean = false,
        javaCaller: Boolean = false,
    ): ScopedPair? {
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val ownership = snapshot.owningBuildSourceRoots(path).singleOrNull {
            !it.generated && if (javaCaller) {
                it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") && it.sourceSet.kind == SourceSetKind.MAIN
            } else it.providerId == kotlinModel.providerId
        } ?: return null
        val provider = if (javaCaller) ownership.providerId
            else ownership.module.attributes["baseModelProvider"] ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.status == BuildModelStatus.AVAILABLE &&
                it.providerId in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val projectedOwner = if (javaCaller) kotlinModel.modules.singleOrNull {
            it.attributes["baseModelProvider"] == provider && it.attributes["baseModuleId"] == ownership.module.id
        } ?: return null else ownership.module
        val selected = if (javaCaller) projectedOwner.sourceSets.mapNotNull { mainScope(model, projectedOwner, it) }
            .singleOrNull { it.java.id == ownership.sourceSet.id }
        else mainScope(model, projectedOwner, ownership.sourceSet)
        if (selected == null) return null
        val peer = kotlinModel.modules.filter {
            it != projectedOwner && it.attributes["baseModelProvider"] == provider
        }.flatMap { projected ->
            projected.sourceSets.mapNotNull { mainScope(model, projected, it) }
        }.singleOrNull {
            !allowUnrelatedModules || if (fromConsumer) it.module.id in selected.compileDependencies()
            else selected.module.id in it.compileDependencies()
        } ?: return null
        val (library, application) = if (fromConsumer) peer to selected else selected to peer
        if (library.compileDependencies().isNotEmpty() || application.compileDependencies() != setOf(library.module.id)) return null

        val root = snapshot.workspace.root
        val libraryOutputs = library.outputs().map { root.resolve(it).normalize() }.toSet()
        val appJava = environment(context, provider, application.module, application.java) ?: return null
        val appKotlin = environment(context, provider, application.module, application.baseKotlin) ?: return null
        if (listOf(appJava, appKotlin).any { !seesLibrary(it, provider, root, library, libraryOutputs) }) return null
        val librarySnapshot = project(context, snapshot, model, kotlinModel, library, emptySet()) ?: return null
        val appSnapshot = project(context, snapshot, model, kotlinModel, application, libraryOutputs) ?: return null
        if (librarySnapshot.files.any { it.languageId == "java" } ||
            appSnapshot.files.none { it.languageId == "kotlin" } ||
            javaCaller && appSnapshot.files.none { it.path == path && it.languageId == "java" }
        ) return null
        val visibleOutputs = (appJava.compileClasspath + appKotlin.compileClasspath)
            .filter { it.moduleId == library.module.id && it.dependencyScope in compileScopes }
            .map { root.resolve(it.path).normalize() }.filter { it in libraryOutputs }.distinct()
        return ScopedPair(librarySnapshot, appSnapshot, visibleOutputs, KotlinDownstreamMainReferenceScope(
            provider, library.module.id, library.baseKotlin.id, application.module.id,
            application.java.id, application.baseKotlin.id,
        ))
    }

    private data class ConstructorConsumer(
        val project: ProjectSnapshot,
        val scope: KotlinSavedConstructorJavaCallers.DownstreamScope,
        val usesOwnMainFriend: Boolean = false,
    )

    private data class ConstructorModule(
        val module: BuildModule,
        val java: BuildSourceSet,
        val kotlin: List<MainScope>,
    ) {
        val outputs: List<Path> get() = java.outputDirectories + kotlin.flatMap { it.outputs() } +
            listOfNotNull(module.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)?.let(Path::of))
    }

    private fun constructorDownstream(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        consumerPath: Path? = null,
        javaLibrary: Boolean = false,
    ): Pair<ProjectSnapshot, List<ConstructorConsumer>>? {
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            !it.generated && if (javaLibrary) it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") &&
                it.sourceSet.kind == SourceSetKind.MAIN else it.providerId == kotlinModel.providerId
        } ?: return null
        val provider = if (javaLibrary) owner.providerId else owner.module.attributes["baseModelProvider"] ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.status == BuildModelStatus.AVAILABLE &&
                it.providerId in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val root = snapshot.workspace.root
        val modules = constructorModules(model, kotlinModel)
        val ownerModuleId = if (javaLibrary) owner.module.id else owner.module.attributes["baseModuleId"] ?: return null
        val ownerModule = modules.singleOrNull { it.module.id == ownerModuleId } ?: return null
        val ownerSourceSetId: String
        val librarySnapshot = if (javaLibrary) {
            if (ownerModule.kotlin.isNotEmpty() || ownerModule.java.moduleDependencies.any { it.scope in compileScopes }) return null
            val java = ownerModule.java
            ownerSourceSetId = java.id
            val env = environment(context, provider, ownerModule.module, java) ?: return null
            projectJavaConstructorConsumer(snapshot, model, ownerModule.module, java, env, emptySet(),
                snapshot.files.filter { file -> java.sourceRoots.any(file.path::startsWith) })
        } else {
            val library = mainScope(model, owner.module, owner.sourceSet) ?: return null
            if (library.compileDependencies().isNotEmpty()) return null
            ownerSourceSetId = library.baseKotlin.id
            project(context, snapshot, model, kotlinModel, library, emptySet())
        } ?: return null
        val visibility = ProductionCompileVisibility(context, model, modules, root)
        val selected = consumerPath?.let { pathInConsumer ->
            modules.singleOrNull { module ->
                module.java.sourceRoots.any(pathInConsumer::startsWith) ||
                    module.kotlin.any { it.kotlin.sourceRoots.any(pathInConsumer::startsWith) }
            } ?: return null
        }
        if (selected == ownerModule) return null
        val selectedEnvironment = selected?.let { environment(context, provider, it.module, it.java) ?: return null }
        val consumers = mutableListOf<ConstructorConsumer>()
        for (candidate in modules - ownerModule) {
            if (selected != null && selectedEnvironment != null && candidate != selected &&
                !visibility.visible(selectedEnvironment, selected, candidate)
            ) continue
            val (module, java, kotlin) = candidate
            val appJava = environment(context, provider, module, java) ?: continue
            if (!visibility.visible(appJava, candidate, ownerModule)) continue
            val dependencies = visibility.dependencies(candidate) ?: return null
            val dependencyIds = dependencies.map { it.module.id }
            val sources = snapshot.files.filter { file -> java.sourceRoots.any(file.path::startsWith) }
            if (sources.none { it.languageId == "java" } && kotlin.isEmpty()) continue
            val app = kotlin.singleOrNull()
            val application = projectCompileConsumer(context, snapshot, model, kotlinModel, candidate, dependencies) ?: return null
            val scope = KotlinSavedConstructorJavaCallers.DownstreamScope(provider, ownerModuleId, ownerSourceSetId,
                module.id, java.id, app?.baseKotlin?.id, dependencyIds)
            consumers += ConstructorConsumer(application, scope)
        }
        if (consumers.isEmpty()) return null
        return librarySnapshot to consumers
    }

    private fun constructorModules(model: BuildModel, kotlinModel: BuildModel): List<ConstructorModule> =
        model.modules.mapNotNull { module ->
            val java = module.sourceSets.singleOrNull { it.kind == SourceSetKind.MAIN } ?: return@mapNotNull null
            val kotlin = kotlinModel.modules.filter {
                it.attributes["baseModelProvider"] == model.providerId && it.attributes["baseModuleId"] == module.id
            }.flatMap { projected -> projected.sourceSets.mapNotNull { mainScope(model, projected, it) } }
            ConstructorModule(module, java, kotlin)
        }.sortedBy { it.module.id }

    private class ProductionCompileVisibility(
        private val context: JavaBoundContext,
        model: BuildModel,
        private val modules: List<ConstructorModule>,
        private val root: Path,
        private val allowUnbuiltMavenOutputs: Boolean = false,
    ) {
        private val provider = model.providerId
        private val mavenVisibility = if (provider == "maven-effective-v1") modules.associate { module ->
            module.module.id to KotlinUpstreamJavaDefinition.mavenCompileModules(model, module.module, module.java)
        } else emptyMap()
        fun visible(env: JavaBuildSourceSetContext, consumer: ConstructorModule, module: ConstructorModule): Boolean {
            if (provider == "maven-effective-v1" && module.module.id !in mavenVisibility.getValue(consumer.module.id)) return false
            val outputs = module.outputs.map { root.resolve(it).normalize() }.toSet()
            val observed = env.compileClasspath.filter { root.resolve(it.path).normalize() in outputs }
            if (observed.isNotEmpty()) return observed.any {
                it.moduleId == module.module.id && it.dependencyScope in compileScopes
            }
            val roots = module.kotlin.flatMap { it.kotlin.sourceRoots }.ifEmpty { module.java.sourceRoots }
            return provider == "maven-effective-v1" && roots.isNotEmpty() &&
                (env.sourceRoots.containsAll(roots) || allowUnbuiltMavenOutputs && outputs.none(Files::exists))
        }

        fun dependencies(candidate: ConstructorModule): List<ConstructorModule>? {
            val (module, java, kotlin) = candidate
            val appJava = environment(context, provider, module, java) ?: return null
            val dependencies = modules.filter { it != candidate && visible(appJava, candidate, it) }
            val ids = dependencies.map { it.module.id }.toSet()
            if (java.moduleDependencies.any { it.scope in compileScopes && it.targetModuleId !in ids }) return null
            if (kotlin.isNotEmpty()) {
                val app = kotlin.singleOrNull { it.java.id == java.id } ?: return null
                val appKotlin = environment(context, provider, module, app.baseKotlin) ?: return null
                if (modules.filter { it != candidate && visible(appKotlin, candidate, it) } != dependencies ||
                    app.compileDependencies().any { it !in ids }) return null
            }
            return dependencies
        }
    }

    private fun projectCompileConsumer(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        model: BuildModel,
        kotlinModel: BuildModel,
        candidate: ConstructorModule,
        dependencies: List<ConstructorModule>,
    ): ProjectSnapshot? {
        val (module, java, kotlin) = candidate
        val replaced = dependencies.flatMap { it.outputs }.map { snapshot.workspace.root.resolve(it).normalize() }.toSet()
        if (kotlin.isEmpty()) {
            val env = environment(context, model.providerId, module, java) ?: return null
            val sources = snapshot.files.filter { file -> java.sourceRoots.any(file.path::startsWith) }
            return projectJavaConstructorConsumer(snapshot, model, module, java, env, replaced, sources)
        }
        val main = kotlin.singleOrNull { it.java.id == java.id } ?: return null
        return project(context, snapshot, model, kotlinModel, main, replaced)
    }

    private fun projectJavaConstructorConsumer(
        snapshot: ProjectSnapshot,
        model: BuildModel,
        module: BuildModule,
        java: BuildSourceSet,
        environment: JavaBuildSourceSetContext,
        libraryOutputs: Set<Path>,
        files: List<SourceFile>,
    ): ProjectSnapshot? {
        if (files.any { file ->
                file.languageId == "kotlin" || file.path.fileName.toString() == "module-info.java" ||
                    java.generatedSourceRoots.any(file.path::startsWith)
            }) return null
        val root = snapshot.workspace.root
        val replaced = libraryOutputs + java.outputDirectories.map { root.resolve(it).normalize() }
        val external = environment.classpathEntries.filterNot { root.resolve(it).normalize() in replaced }.distinct()
        if (external.any { root.resolve(it).normalize().startsWith(root) }) return null
        val projected = java.copy(classpathEntries = external, moduleDependencies = emptyList(),
            resolvedArtifacts = java.resolvedArtifacts.filter { it.path in external })
        return snapshot.copy(files = files.filter { it.languageId == "java" },
            buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(projected))))))
    }

    private fun seesLibrary(
        environment: JavaBuildSourceSetContext,
        provider: String,
        root: Path,
        library: MainScope,
        outputs: Set<Path>,
    ): Boolean {
        val owned = environment.compileClasspath.filter { root.resolve(it.path).normalize() in outputs }
        if (owned.isNotEmpty()) return owned.any { it.moduleId == library.module.id && it.dependencyScope in compileScopes }
        // Effective Maven exposes reactor source roots before its first build.
        return provider == "maven-effective-v1" && environment.sourceRoots.containsAll(library.kotlin.sourceRoots)
    }

    private data class ConsumerBindings(
        val kotlinTypes: Set<SourceLocation>,
        val javaTypes: Set<SourceLocation>,
        val kotlinConstructors: Set<SourceLocation>,
        val javaConstructors: Set<SourceLocation>,
    )

    private fun proveConsumer(
        compiler: KotlinCompilerDiagnostics,
        app: ProjectSnapshot,
        libraryJar: Path,
        type: JdtJavaJvmIdentity,
        cancellation: SemanticCancellationToken,
    ): ConsumerBindings? {
        var java: JdtJavaSemanticAnalysisResult? = null
        val kotlin = compiler.analyzeWithAdditionalClasspathAndCompiledOutput(app, listOf(libraryJar)) { kotlinOutput ->
            if (!cancellation.isCancellationRequested()) {
                java = JdtJavaSemanticAnalyzer().analyze(app, cancellation, listOf(libraryJar, kotlinOutput))
            }
        }.clean() ?: return null
        val javaBindings = java?.takeIf { it.warnings.isEmpty() } ?: return null
        return consumerTypeBindings(kotlin, javaBindings, type)
    }

    private fun consumerTypeBindings(
        kotlin: KotlinCompilerDiagnosticsResult.Available,
        javaBindings: JdtJavaSemanticAnalysisResult,
        type: JdtJavaJvmIdentity,
    ): ConsumerBindings? {
        val constructor = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, type.ownerBinaryName, "<init>", CONSTRUCTOR)
        val kotlinConstructors = kotlin.externalCallableUsages.filter {
            it.jvmOwner == constructor.ownerBinaryName && it.callableName == constructor.memberName &&
                it.jvmDescriptor == constructor.descriptor
        }.map { it.location }.toSet()
        val javaConstructors = javaBindings.invocations.filter { !it.methodBindingRecovered && it.methodJvmIdentity == constructor }
            .map { SourceLocation(it.path, it.nameRange) }.toSet()
        if (kotlinConstructors.isEmpty() || javaConstructors.isEmpty()) return null
        val kotlinTypes = kotlin.externalTypeUsages.filter { it.jvmBinaryName == type.ownerBinaryName }
            .map { it.location }.toSet() - kotlinConstructors
        val javaTypes = javaBindings.bindingUses.filter { it.jvmIdentity == type && it.isKotlinBinaryOwner && !it.recovered }
            .map { SourceLocation(it.path, it.sourceRange) }.toSet() - javaConstructors
        return ConsumerBindings(kotlinTypes, javaTypes, kotlinConstructors, javaConstructors)
    }

    private fun mainScope(model: BuildModel, projected: BuildModule, kotlin: BuildSourceSet): MainScope? {
        val module = model.modules.singleOrNull { it.id == projected.attributes["baseModuleId"] } ?: return null
        val base = module.sourceSets.singleOrNull { it.id == kotlin.id } ?: return null
        val java = when {
            base.kind == SourceSetKind.MAIN -> base
            model.providerId == "maven-effective-v1" && base.kind == SourceSetKind.CUSTOM &&
                base.attributes["visibility"] == "main" -> module.sourceSets.singleOrNull {
                    it.kind == SourceSetKind.MAIN && it.outputDirectories.isNotEmpty() &&
                        it.outputDirectories.toSet() == base.outputDirectories.toSet()
                }
            else -> null
        } ?: return null
        return MainScope(module, projected, java, base, kotlin)
    }

    private fun project(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        model: BuildModel,
        kotlinModel: BuildModel,
        scope: MainScope,
        replaced: Set<Path>,
    ): ProjectSnapshot? {
        val root = snapshot.workspace.root
        val removed = replaced + scope.outputs().map { root.resolve(it).normalize() }
        fun external(paths: List<Path>) = paths.filterNot { root.resolve(it).normalize() in removed }.distinct()
        val javaPaths = external(environment(context, model.providerId, scope.module, scope.java)?.classpathEntries ?: return null)
        val kotlinPaths = external(environment(context, model.providerId, scope.module, scope.baseKotlin)?.classpathEntries ?: return null)
        if ((javaPaths + kotlinPaths).any { root.resolve(it).normalize().startsWith(root) }) return null
        val files = snapshot.files.filter { file ->
            when (file.languageId) {
                "java" -> scope.java.sourceRoots.any(file.path::startsWith)
                "kotlin" -> scope.kotlin.sourceRoots.any(file.path::startsWith)
                else -> false
            }
        }
        if (files.any { file -> file.path.fileName.toString() == "module-info.java" ||
                snapshot.owningBuildSourceRoots(file.path).any { it.generated }
            }) return null
        val mainSets = listOf(scope.java, scope.baseKotlin).distinct().map { set ->
            val paths = if (set == scope.java) javaPaths else kotlinPaths
            set.copy(classpathEntries = paths, moduleDependencies = emptyList(),
                resolvedArtifacts = set.resolvedArtifacts.filter { it.path in paths })
        }
        val kotlinSet = scope.kotlin.copy(classpathEntries = kotlinPaths, moduleDependencies = emptyList())
        return snapshot.copy(files = files, buildModels = listOf(
            model.copy(modules = listOf(scope.module.copy(sourceSets = mainSets))),
            kotlinModel.copy(modules = listOf(scope.projected.copy(sourceSets = listOf(kotlinSet)))),
        ))
    }

    private fun environment(
        context: JavaBoundContext, provider: String, module: BuildModule, set: BuildSourceSet, testSource: Boolean = false,
    ): JavaBuildSourceSetContext? =
        context.view.environments[JavaEffectiveProjectContextProvider.key(provider, module.id, set.id)]
            ?.takeIf { it.testSource == testSource && it.sourceLevel in 8..21 }

    private data class MainScope(
        val module: BuildModule,
        val projected: BuildModule,
        val java: BuildSourceSet,
        val baseKotlin: BuildSourceSet,
        val kotlin: BuildSourceSet,
    ) {
        fun outputs() = java.outputDirectories + baseKotlin.outputDirectories + kotlin.outputDirectories +
            listOfNotNull(module.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)?.let(Path::of))

        fun compileDependencies() = (java.moduleDependencies + baseKotlin.moduleDependencies)
            .filter { it.scope in compileScopes }.map { it.targetModuleId }.toSet()
    }

    private fun KotlinCompilerDiagnosticsResult.clean(): KotlinCompilerDiagnosticsResult.Available? =
        (this as? KotlinCompilerDiagnosticsResult.Available)?.takeIf {
            it.attestation.process != null && it.symbolFailure == null &&
                it.diagnostics.none { diagnostic -> diagnostic.severity == Diagnostic.Severity.ERROR }
        }
}

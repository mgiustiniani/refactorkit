package org.refactorkit.jvm

import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildModule
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.DependencyScope
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.Module
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticCompletionItem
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
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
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

data class KotlinDownstreamMainReferenceScope(
    val buildModelProviderId: String,
    val ownerModuleId: String,
    val ownerSourceSetId: String,
    val consumerModuleId: String,
    val javaSourceSetId: String,
    val kotlinSourceSetId: String,
)

/** Proves a public Kotlin type across one evaluated, direct MAIN module dependency. */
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

        val compiler = KotlinCompilerDiagnostics(toolchain)
        var consumer: ConsumerBindings? = null
        val owner = compiler.compileLibrary(pair.library, cancellation) { jar, classes, _ ->
            if (identity.ownerBinaryName in classes) {
                consumer = proveConsumer(compiler, pair.application, jar, identity, cancellation)
            }
        } ?: return null
        val declaration = ownedClass(owner, identity.ownerBinaryName) ?: return null
        if (declaration.path != declarationPath) return null
        val uses = consumer ?: return null
        return Evidence(
            KotlinJavaPublicTypeRenamePlanner.SavedBindings(
                declaration, uses.kotlinTypes, uses.javaTypes, CONSTRUCTOR, uses.kotlinConstructors, uses.javaConstructors,
            ),
            pair.scope,
        )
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
        val compiler = KotlinCompilerDiagnostics(toolchain)
        var bindings: KotlinJavaPublicTypeRenamePlanner.SavedPropertyBindings? = null
        val library = compiler.compileLibrary(pair.library, cancellation) { jar, classes, catalogue ->
            if (owner !in classes || classes.any(pair::competingClass)) return@compileLibrary
            val compiled = compilePropertyConsumer(context, pair, compiler, jar, setOf(owner), cancellation) { kotlin, java ->
                bindings = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter(compiler)).propertyBindings(
                    snapshot, declarationPath, owner, name, kind, accessors, closedNames, catalogue, java, kotlin,
                )
            }
            if (!compiled) bindings = null
        } ?: return null
        if (library.symbols == null) return null
        return bindings?.let { PropertyEvidence(it, pair.scope) }
    }

    private fun compilePropertyConsumer(
        context: JavaBoundContext,
        pair: ScopedPair,
        compiler: KotlinCompilerDiagnostics,
        jar: Path,
        owners: Set<String>,
        cancellation: SemanticCancellationToken,
        consume: (KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult) -> Unit,
    ): Boolean {
        val app = pair.application
        val javaModule = app.buildModels.single { it.providerId == pair.scope.buildModelProviderId }.modules.single()
        val javaSet = javaModule.sourceSets.single { it.id == pair.scope.javaSourceSetId }
        val javaFiles = app.files.filter { it.languageId == "java" }
        if (javaFiles.size !in 1..256) return false
        val javaInputs = app.copy(files = javaFiles, modules = listOf(Module(
            javaModule.id, app.workspace.root.resolve(javaModule.root), javaSet.sourceRoots,
            javaSet.classpathEntries + listOf(jar) + listOfNotNull(compiler.semanticStandardLibrary()),
            languageSettings = mapOf("java.sourceLevel" to (
                environment(context, pair.scope.buildModelProviderId, javaModule, javaSet)?.sourceLevel
                    ?: return false
            ).toString()),
        )))
        val appCompiler = compiler.withEphemeralClasspath(listOf(jar))
        val bootstrap = KotlinSavedJvmCompiler.bootstrapJava(appCompiler, app, javaInputs,
            canCompile = { !cancellation.isCancellationRequested() }) { javaJar ->
            if (MixedKotlinReadService.hasJavaClassCollision(
                    javaJar, javaInputs.modules.single().classpathEntries, app.workspace.root,
                )
            ) return@bootstrapJava
            var java: JdtJavaSemanticAnalysisResult? = null
            val kotlin = appCompiler.analyzeWithAdditionalClasspathAndCompiledOutput(app, listOf(javaJar)) { output ->
                if (!cancellation.isCancellationRequested() && owners.none { Files.exists(output.resolve(it.replace('.', '/') + ".class")) }) {
                    java = JdtJavaSemanticAnalyzer().analyze(app, cancellation, listOf(jar, output))
                }
            }.clean() ?: return@bootstrapJava
            consume(kotlin, java ?: return@bootstrapJava)
        }
        return bootstrap.java is JavaEphemeralCompilationResult.Available && !cancellation.isCancellationRequested()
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
        val compiler = KotlinCompilerDiagnostics(toolchain)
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
            val compiled = compilePropertyConsumer(context, pair, compiler, jar, owners, cancellation) { kotlin, java ->
                if (java.warnings.isNotEmpty()) return@compilePropertyConsumer
                val selected = targets.singleOrNull { (property, accessors) ->
                    when (selection) {
                        PropertySelection.DECLARATION -> true
                        PropertySelection.KOTLIN_ACCESS -> kotlin.externalCallableUsages.any {
                            cursor.selects(it.location) && it.propertyAccess != null &&
                                it.bindsProperty(accessors.getValue(KotlinSavedPropertyAccess.READ)) &&
                                selectsPropertyName(snapshot, it.location, property.propertyName)
                        }
                        PropertySelection.JAVA_ACCESS -> javaAccessorLocations(java, accessors).any {
                            cursor.selects(it.first)
                        }
                    }
                } ?: return@compilePropertyConsumer
                val (property, accessors) = selected
                val refusal = when {
                    pair.competingClass(property.ownerBinaryName) -> ambiguousDefinition()
                    else -> accessors.values.firstNotNullOfOrNull { identity ->
                        verifyVisibleCallable(pair.visibleOutputs, jar, identity, publicStaticRequired = true)
                    }
                }
                if (refusal != null) {
                    result = PropertyNavigation.Refused(KotlinUpstreamDefinition.Refused(refusal.code, refusal.message))
                    return@compilePropertyConsumer
                }
                val uses = propertyLocations(snapshot, property, accessors, library, kotlin, java)
                if (fromConsumer && uses.keys.none { cursor.selects(it) }) return@compilePropertyConsumer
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

    private fun selectsPropertyName(snapshot: ProjectSnapshot, location: SourceLocation, name: String): Boolean {
        val text = snapshot.files.singleOrNull { it.path == location.path }?.content ?: return false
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
            if (!selectsPropertyName(snapshot, location, property.propertyName)) return@mapNotNull null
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
        val pair = scopedPair(context, context.snapshot, cursor.path, fromConsumer = true) ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain)
        var captured: KotlinCompilerDiagnosticsResult.Available? = null
        var identity: JdtJavaJvmIdentity? = null
        var refusal: MixedKotlinReadResult.Refused? = null
        val owner = compiler.compileLibrary(pair.library, cancellation) { jar, classes, _ ->
            val candidate = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar)).clean()
                ?: return@compileLibrary
            val binding = definitionBinding(candidate, cursor, classes) ?: return@compileLibrary
            refusal = when {
                pair.competingClass(binding.ownerBinaryName) -> ambiguousDefinition()
                else -> verifyVisibleCallable(pair.visibleOutputs, jar,
                    JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, binding.ownerBinaryName, "<init>", CONSTRUCTOR))
            }
            captured = candidate
            identity = binding
        } ?: return null
        refusal?.let { return it }
        val binding = identity ?: return null
        val declaration = ownedClass(owner, binding.ownerBinaryName) ?: return null
        return MixedKotlinReadResult.Available(
            captured ?: return null, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES,
            upstreamDefinition = KotlinUpstreamDefinition.Available(
                declaration, binding, KotlinUpstreamDefinitionOrigin.KOTLIN_SOURCE,
            ),
        )
    }

    fun draftTypeReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        includeDeclaration: Boolean,
        limit: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult {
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
                ownedClass(catalogue, owner) != target.location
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
            requireLibraryDocument = !definition) ?: return null
        if (!documentAuthorityVerified) return KotlinDraftAssistResult.Refused(
            "kotlin.draftAuthorityStale", "Expected Kotlin document version and digest are required",
        )
        val unsupported = if (definition) KotlinDraftAssist.draftDefinitionUnavailable() else KotlinDraftAssistResult.Refused(
            "kotlin.draftShapeUnsupported", "The position has no proven Kotlin dependency member or positional call signature",
        )
        if (kind == KotlinDraftAssistKind.SIGNATURE_HELP && slot == null) return unsupported
        val text = overlay.document(path)?.content ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain)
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
            val binding = verified.externalCallableUsages.filter { usage ->
                usage.location.path == path && if (slot != null) usage.location.range == slot.nameRange
                else point >= usage.location.range.start && point < usage.location.range.end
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
        return response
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
        val compiler = KotlinCompilerDiagnostics(toolchain).withDraftDiagnosticRanges()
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
                compile(site.replaceType(text, KotlinImportCatalog.NEUTRAL_TYPE))
            }
            if (found == KotlinImportCandidateResult.Ambiguous) {
                response = ambiguous
                return@compileLibrary
            }
            val candidate = (found as? KotlinImportCandidateResult.Unique)?.candidate
                ?.takeIf { it.qualifiedName == owner && it.kotlinSymbol == null } ?: return@compileLibrary
            val action = KotlinDraftAssist.proveImport(path, text, site, candidate, ::compile) ?: return@compileLibrary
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
    ): JdtJavaJvmIdentity? {
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val constructors = compiler.externalCallableUsages.filter {
            it.callableName == "<init>" && contains(it.location)
        }.distinct()
        if (constructors.isNotEmpty()) {
            val call = constructors.singleOrNull()?.takeIf { it.jvmOwner in classes && it.jvmDescriptor == CONSTRUCTOR }
                ?: return null
            return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, call.jvmOwner, call.callableName, call.jvmDescriptor)
        }

        val owner = compiler.externalTypeUsages.filter { contains(it.location) }.map { it.jvmBinaryName }
            .distinct().singleOrNull()?.takeIf { it in classes } ?: return null
        return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
    }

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

    private fun ownedClass(compiler: KotlinCompilerDiagnosticsResult.Available, owner: String): SourceLocation? {
        val symbols = compiler.symbols?.symbols ?: return null
        val type = symbols.singleOrNull {
            it.kind == Symbol.Kind.CLASS && compiler.declarations[it.id]?.jvmIdentity == owner
        } ?: return null
        val declaration = compiler.declarations[type.id] ?: return null
        if (!declaration.isTopLevelDeclaration || declaration.visibility != KotlinDeclarationVisibility.PUBLIC ||
            declaration.isDataClass || declaration.isValueClass || declaration.isSealedClass
        ) return null
        val constructor = symbols.filter { it.kind == Symbol.Kind.CONSTRUCTOR }.mapNotNull { compiler.declarations[it.id] }
            .singleOrNull { it.jvmOwner == owner } ?: return null
        if (constructor.visibility != KotlinDeclarationVisibility.PUBLIC || constructor.jvmName != "<init>" ||
            constructor.jvmDescriptor != CONSTRUCTOR
        ) return null
        return type.location
    }

    private fun verifyVisibleCallable(
        outputs: List<Path>,
        jar: Path,
        identity: JdtJavaJvmIdentity,
        publicStaticRequired: Boolean = false,
    ): MixedKotlinReadResult.Refused? {
        val entry = identity.ownerBinaryName.replace('.', '/') + ".class"
        fun stale() = MixedKotlinReadResult.Refused(
            "kotlin.upstreamKotlinDefinitionStale", "The visible upstream binary disagrees with the saved Kotlin callable signatures",
        )
        return try {
            val fresh = KotlinUpstreamJavaDefinition.signatures(jar, entry, identity) ?: return stale()
            if (publicStaticRequired && fresh.none { it.descriptor == identity.descriptor && it.isPublicStatic }) return stale()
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
        if (listOf(appJava, appKotlin).any { environment ->
                val ownedOutputs = environment.compileClasspath.filter { root.resolve(it.path).normalize() in libraryOutputs }
                if (ownedOutputs.isNotEmpty()) {
                    ownedOutputs.none { it.moduleId == library.module.id && it.dependencyScope in compileScopes }
                } else {
                    // Effective Maven exposes the reactor source roots before its first build.
                    provider != "maven-effective-v1" || !environment.sourceRoots.containsAll(library.kotlin.sourceRoots)
                }
            }) return null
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

    private fun environment(context: JavaBoundContext, provider: String, module: BuildModule, set: BuildSourceSet): JavaBuildSourceSetContext? =
        context.view.environments[JavaEffectiveProjectContextProvider.key(provider, module.id, set.id)]
            ?.takeIf { !it.testSource && it.sourceLevel in 8..21 }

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

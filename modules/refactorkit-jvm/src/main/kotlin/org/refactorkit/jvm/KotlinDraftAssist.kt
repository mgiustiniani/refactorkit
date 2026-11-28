package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticCompletionItem
import org.refactorkit.core.SemanticSignature
import org.refactorkit.core.SemanticSignatureParameter
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JdtJavaAnalysisCancelledException
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest

enum class KotlinDraftAssistKind { COMPLETION, HOVER, SIGNATURE_HELP, ADD_MISSING_IMPORT, DEFINITION, REFERENCES }

enum class KotlinDraftDefinitionOrigin(val protocolId: String) {
    LOCAL_KOTLIN_DRAFT("same-source-set-kotlin-draft"),
    LOCAL_KOTLIN_SAVED("same-source-set-kotlin-saved"),
    UPSTREAM_KOTLIN_DRAFT("upstream-kotlin-draft"),
    UPSTREAM_KOTLIN_SAVED("upstream-kotlin-saved"),
    UPSTREAM_JAVA_SAVED("upstream-java-saved"),
    LOCAL_JAVA_SAVED("local-java-saved"),
    LOCAL_JAVA_DRAFT("local-java-draft"),
}

data class KotlinDraftPropertyIdentity(
    val ownerBinaryName: String,
    val propertyName: String,
    val descriptor: String,
    val symbolId: String,
    val declarationKind: KotlinPlainPropertyKind,
)

enum class KotlinDraftPropertyReferenceAccess(val protocolId: String) {
    READ("read"),
    WRITE("write"),
    READ_WRITE("read-write"),
    DECLARATION("declaration"),
}

data class KotlinDraftMutablePropertyReferences(
    val declarationKind: KotlinPlainPropertyKind,
    val accesses: Map<SourceLocation, KotlinDraftPropertyReferenceAccess>,
)

sealed interface KotlinDraftAssistPayload {
    data class Diagnostics(val path: Path, val items: List<Diagnostic>, val total: Int) : KotlinDraftAssistPayload
    data class AddMissingImport(val path: Path, val qualifiedName: String, val edit: TextEdit) : KotlinDraftAssistPayload
    data class Completion(val items: List<SemanticCompletionItem>) : KotlinDraftAssistPayload
    data class Hover(val range: SourceRange, val signature: String) : KotlinDraftAssistPayload
    data class SignatureHelp(val signature: SemanticSignature, val activeParameter: Int?) : KotlinDraftAssistPayload
    data class References(
        val locations: List<SourceLocation>,
        val contentSha256: Map<Path, String>,
        val total: Int,
        val mutableProperty: KotlinDraftMutablePropertyReferences? = null,
        val companionIdentity: JdtJavaJvmIdentity? = null,
        val jvmStaticBridgeIdentity: JdtJavaJvmIdentity? = null,
        val sameModuleSavedJavaCallersAnalyzed: Boolean = false,
        val sameModuleJavaDraftCallersAnalyzed: Boolean = false,
        val sameModuleMixedDraftCallersAnalyzed: Boolean = false,
        val javaMethodIdentity: JdtJavaJvmIdentity? = null,
        val javaMethodSourceNames: Map<SourceLocation, String> = emptyMap(),
    ) : KotlinDraftAssistPayload
    data class Definition(
        val location: SourceLocation,
        val identity: JdtJavaJvmIdentity?,
        val savedContentSha256: String? = null,
        val origin: KotlinDraftDefinitionOrigin = KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_DRAFT,
        val propertyIdentity: KotlinDraftPropertyIdentity? = null,
        val isReadWritePropertyAccess: Boolean = false,
        val isCompanionFunction: Boolean = false,
        val jvmStaticBridgeIdentity: JdtJavaJvmIdentity? = null,
    ) : KotlinDraftAssistPayload {
        init {
            require((identity == null) != (propertyIdentity == null)) { "A definition requires exactly one semantic identity" }
        }
    }
}

sealed interface KotlinDraftAssistResult {
    data class Ready(
        val payload: KotlinDraftAssistPayload,
        val provenanceHash: String,
        val testJavaEvidence: MixedKotlinJavaEvidence?,
        val mainDependencyScope: KotlinDownstreamMainReferenceScope? = null,
    ) : KotlinDraftAssistResult
    data class Refused(val code: String, val message: String) : KotlinDraftAssistResult
}

/** A small read-only Kotlin surface whose answers are validated by the compiler. */
object KotlinDraftAssist {
    const val PROVIDER_ID = "kotlin-k2-draft-assist-v1"
    private const val MAX_PROBES = 4
    private const val MAX_LINE_LENGTH = 4096
    private const val MAX_HEADER_LENGTH = 512
    private const val IDENTIFIER = "[A-Za-z_][A-Za-z_0-9]*"
    private const val TYPE = "[A-Za-z_][A-Za-z_0-9.]*\\??"
    private val argument = Regex("""(?:"[^"\\]*"|[+-]?\d{1,19}|true|false|null)""")
    private val callSlot = """($IDENTIFIER)[ \t]*\(([ \t]*(?:${argument.pattern}(?:[ \t]*,[ \t]*${argument.pattern}){0,7})?[ \t]*)\)"""
    private val openCallSlot = """($IDENTIFIER)[ \t]*\(([ \t]*(?:${argument.pattern}[ \t]*,[ \t]*){0,7})$"""
    private val call = Regex("""(?<![\w.@])$callSlot""")
    private val openCall = Regex("""(?<![\w.@])$openCallSlot""")
    private val memberCall = Regex("""(?<![\w.@])$IDENTIFIER\.$callSlot""")
    private val openMemberCall = Regex("""(?<![\w.@])$IDENTIFIER\.$openCallSlot""")
    private val receiverSlot = Regex("""(?<![\w.@])$IDENTIFIER\.($IDENTIFIER|)$""")
    private val identifier = Regex(IDENTIFIER)
    private val missingImportProperty = Regex("""[ 	]*(?:private[ 	]+)?(?:val|var)[ 	]+$IDENTIFIER[ 	]*:[ 	]*($IDENTIFIER)\??[ 	]*(?:=.*)?""")
    private val packageDirective = Regex("""package[ 	]+$IDENTIFIER(?:\.$IDENTIFIER)*[ 	]*""")
    private val parameter = Regex("""$IDENTIFIER[ \t]*:[ \t]*$TYPE""")
    private val plainCompanionFunctionHeader = Regex("""(?:public\s+)?fun\s+(?:/\*(?:[^*]|\*(?!/))*\*/\s*)*""")
    private val header = Regex("""($IDENTIFIER)[ \t]*\(([ \t]*(?:${parameter.pattern}(?:[ \t]*,[ \t]*${parameter.pattern}){0,7})?[ \t]*)\)[ \t]*:[ \t]*($TYPE)(?=[ \t\r\n={;]|$)""")

    fun diagnostics(
        overlay: ImmutableEditorOverlay,
        path: Path,
        limit: Int,
        contextHash: String,
        cancellation: SemanticCancellationToken,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
    ): KotlinDraftAssistResult {
        if (overlay.document(path) == null) {
            return refused("kotlin.draftDocumentMissing", "Draft diagnostics require the selected Kotlin document")
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val mixed = when (val read = analyze(overlay.providerSnapshot)) {
            is MixedKotlinReadResult.Refused -> return refused(read.code, read.message)
            is MixedKotlinReadResult.Available -> read
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val compiler = when (val result = mixed.compiler) {
            is KotlinCompilerDiagnosticsResult.Refused ->
                return refused(result.reason.code ?: "kotlin.draftDiagnosticsUnavailable", result.reason.message)
            is KotlinCompilerDiagnosticsResult.Error ->
                return refused(result.failure.code ?: "kotlin.draftDiagnosticsUnavailable", result.failure.message)
            is KotlinCompilerDiagnosticsResult.Available -> result
        }
        if (compiler.attestation.process == null) {
            return refused("kotlin.draftDiagnosticsUnavailable", "The Kotlin compiler did not attest diagnostics for the draft")
        }
        if (compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR && it.location?.path != path }) {
            return refused("kotlin.draftDiagnosticsScopeIncomplete", "Compilation reports an error outside the selected Kotlin draft")
        }
        val values = compiler.diagnostics.filter { it.location?.path == path }
        val proof = compiler.attestation
        val fingerprint = hash(listOf(contextHash, overlay.baseSnapshotHash, overlay.overlayHash, "diagnostics", path.toString(),
            proof.snapshotHash, proof.toolchainProjectionHash, proof.buildProjectionHash, proof.ephemeralClasspathHash))
        return KotlinDraftAssistResult.Ready(
            KotlinDraftAssistPayload.Diagnostics(path, values.take(limit), values.size),
            fingerprint, mixed.javaEvidence.takeIf { mixed.testMainClasses != null }, mixed.draftMainDependencyScope,
        )
    }

    fun mainDependencyAssist(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        path: Path,
        point: SourcePosition,
        limit: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documentAuthorityVerified: Boolean,
        includeDeclaration: Boolean = true,
    ): KotlinDraftAssistResult? {
        if (scopeRefusal(overlay, path) == null) return null
        if (kind == KotlinDraftAssistKind.REFERENCES) {
            if (MixedKotlinReadService.isOwnedTestSource(overlay.providerSnapshot, path)) return null
            return KotlinDownstreamPublicTypeRename.draftTypeReferences(
                context, overlay, path, point, includeDeclaration, limit, toolchain, cancellation,
            )
        }
        val text = overlay.document(path)?.content ?: return null
        val line = text.splitToSequence('\n').drop(point.line).firstOrNull()?.removeSuffix("\r") ?: return null
        if (point.character > line.length || line.length > MAX_LINE_LENGTH) return null
        if (kind == KotlinDraftAssistKind.ADD_MISSING_IMPORT) {
            return KotlinDownstreamPublicTypeRename.draftImport(
                context, overlay, path, missingImportSite(line, point, text), toolchain, cancellation,
            )
        }
        if (kind == KotlinDraftAssistKind.HOVER || kind == KotlinDraftAssistKind.SIGNATURE_HELP ||
            kind == KotlinDraftAssistKind.DEFINITION
        ) {
            val call = if (kind == KotlinDraftAssistKind.SIGNATURE_HELP) memberCallSlot(text, line, point) else null
            return KotlinDownstreamPublicTypeRename.draftCallAssist(
                context, overlay, kind, path, point, call, toolchain, cancellation, documentAuthorityVerified,
            )
        }
        if (kind != KotlinDraftAssistKind.COMPLETION || point.character != line.length) return null
        val slot = receiverSlot.find(line) ?: return null
        val prefix = slot.groupValues[1]
        val replacement = SourceRange(SourcePosition(point.line, point.character - prefix.length), point)
        return KotlinDownstreamPublicTypeRename.draftCompletion(
            context, overlay, path, replacement, SourcePosition(point.line, slot.range.first), prefix, minOf(limit, MAX_PROBES),
            toolchain, cancellation, documentAuthorityVerified,
        )
    }

    internal data class MemberCallSlot(
        val name: String,
        val nameRange: SourceRange,
        val argumentCount: Int,
        val activeParameter: Int?,
        val openSuffixRange: IntRange?,
    )

    private fun memberCallSlot(text: String, line: String, point: SourcePosition): MemberCallSlot? {
        val closed = memberCall.findAll(line).singleOrNull {
            val args = requireNotNull(it.groups[2])
            point.character in args.range.first..(args.range.last + 1)
        }
        if (closed != null) {
            val name = requireNotNull(closed.groups[1])
            val args = requireNotNull(closed.groups[2])
            val arguments = argument.findAll(args.value).toList()
            val active = arguments.indexOfFirst { point.character <= args.range.first + it.range.last }
                .takeIf { it >= 0 } ?: arguments.lastIndex.takeIf { it >= 0 }
            return MemberCallSlot(name.value, memberNameRange(point.line, name), arguments.size, active, null)
        }
        val tail = line.substring(point.character).trim(' ', '\t')
        if (tail.isNotEmpty() && tail != ")") return null
        val open = openMemberCall.find(line.substring(0, point.character)) ?: return null
        val offset = TextEdits.offsetOf(text, point)
        val name = requireNotNull(open.groups[1])
        val count = argument.findAll(open.groupValues[2]).count()
        return MemberCallSlot(name.value, memberNameRange(point.line, name), count, count,
            offset until offset + line.length - point.character)
    }

    private fun memberNameRange(line: Int, name: MatchGroup) =
        SourceRange(SourcePosition(line, name.range.first), SourcePosition(line, name.range.last + 1))

    fun kotlinJavaDraftReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
    ): KotlinDraftAssistResult {
        var javaMethod: KotlinDraftAssistResult.Ready? = null
        val result = KotlinSavedJavaJvmStaticDefinitionService.kotlinJavaDraftReferences(
            context, overlay, cursor, toolchain, cancellation,
        ) { snapshot, compiler, analysis, javaOutputHash ->
            javaMethod = localJavaMethodReferences(context, overlay, cursor, snapshot, compiler, analysis, javaOutputHash,
                includeDeclaration, limit)
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val proof = when (result) {
            is KotlinSavedJavaJvmStaticDefinition.Ready -> result
            is KotlinSavedJavaJvmStaticDefinition.Refused -> return refused(result.code, result.message)
            null -> return javaMethod ?: draftReferencesUnavailable()
        }
        val snapshot = overlay.providerSnapshot
        val javaPaths = snapshot.files.filter { it.languageId == "java" }.map { it.path }.toSet()
        val locations = proof.references + listOfNotNull(proof.location.takeIf { includeDeclaration })
        val references = referencePayload(snapshot, locations, limit, javaPaths) ?: return draftReferencesUnavailable()
        val hasKotlinDrafts = context.snapshot.files.any { source ->
            source.languageId == "kotlin" && overlay.document(source.path)?.let { it.content != source.content } == true
        }
        return KotlinDraftAssistResult.Ready(references.copy(
            companionIdentity = proof.identity,
            jvmStaticBridgeIdentity = proof.bridgeIdentity,
            sameModuleJavaDraftCallersAnalyzed = !hasKotlinDrafts,
            sameModuleMixedDraftCallersAnalyzed = hasKotlinDrafts,
        ), proof.provenanceHash, null)
    }

    internal fun localJavaMethodReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay?,
        cursor: SourceLocation,
        snapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        analysis: JdtJavaSemanticAnalysisResult,
        javaOutputHash: String,
        includeDeclaration: Boolean,
        limit: Int,
        javaCursor: Boolean = false,
    ): KotlinDraftAssistResult.Ready? {
        val javaPaths = snapshot.files.filter { it.languageId == "java" }.mapTo(mutableSetOf()) { it.path }
        fun selected(location: SourceLocation) = contains(location, cursor.path, cursor.range.start)
        val jdtCalls = analysis.invocations.filter { use ->
            use.path in javaPaths && !use.methodBindingRecovered && use.evidence == JdtJavaSemanticEvidence.JDT_BINDING
        }
        val identities = if (javaCursor) {
            val declarations = analysis.symbols.asSequence().filter { symbol ->
                symbol.path in javaPaths && symbol.kind == JdtJavaSemanticSymbolKind.METHOD && !symbol.recovered &&
                    symbol.evidence == JdtJavaSemanticEvidence.JDT_BINDING && selected(SourceLocation(symbol.path, symbol.sourceRange))
            }.mapNotNull { it.jvmIdentity }
            declarations + jdtCalls.asSequence().filter { selected(SourceLocation(it.path, it.nameRange)) }
                .mapNotNull { it.methodJvmIdentity }
        } else compiler.externalCallableUsages.asSequence().filter { use ->
            use.propertyAccess == null && use.jvmDescriptor.startsWith("(") && use.callableName != "<init>" &&
                selected(use.location) && overlay?.let { draftCallAt(it, use.location) } == true
        }.map { use ->
            JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, use.jvmOwner, use.callableName, use.jvmDescriptor)
        }
        val candidates = identities.distinct().mapNotNull { identity ->
            MixedKotlinReadService.localJavaStaticMethod(analysis, javaPaths, identity)?.let { identity to it }
        }.toList()
        val (identity, declaration) = candidates.singleOrNull() ?: return null
        val sources = snapshot.files.associateBy { it.path }
        fun sourceLine(location: SourceLocation): String? =
            sources[location.path]?.content?.lineSequence()?.drop(location.range.start.line)?.firstOrNull()
        fun sourceToken(line: String, range: SourceRange): String? =
            if (range.start.line == range.end.line && range.end.character <= line.length) {
                line.substring(range.start.character, range.end.character)
            } else null
        fun exactMember(location: SourceLocation): Boolean =
            sourceLine(location)?.let { sourceToken(it, location.range) } == identity.memberName
        if (!exactMember(declaration)) return null

        val qualifiedOwner = identity.ownerBinaryName.replace('$', '.')
        val qualifiedMember = "$qualifiedOwner.${identity.memberName}"
        val importIdentities = setOf(qualifiedMember, "${identity.ownerBinaryName}\$${identity.memberName}")
        val importPrefix = Regex("""[ 	]*import[ 	]+${Regex.escape(qualifiedOwner)}\.""")
        val importAlias = Regex("""[ \t]+as[ \t]+($IDENTIFIER)[ \t]*(?://.*)?""")
        val aliases = compiler.externalTypeUsages.filter { it.jvmBinaryName in importIdentities }.mapNotNull { use ->
            val line = sourceLine(use.location) ?: return@mapNotNull null
            val range = use.location.range
            if (sourceToken(line, range) != identity.memberName ||
                !importPrefix.matches(line.substring(0, range.start.character))
            ) return@mapNotNull null
            val alias = importAlias.matchEntire(line.substring(range.end.character))?.groupValues?.get(1)
                ?: return@mapNotNull null
            use.location.path to alias
        }.groupBy({ it.first }, { it.second })

        val sourceNames = linkedMapOf<SourceLocation, String>()
        val kotlinUses = compiler.externalCallableUsages.filter { use ->
            use.jvmOwner == identity.ownerBinaryName && use.callableName == identity.memberName &&
                use.jvmDescriptor == identity.descriptor && use.propertyAccess == null
        }.mapNotNull { use ->
            if (sources[use.location.path]?.languageId != "kotlin") return@mapNotNull null
            val range = use.location.range
            val line = sourceLine(use.location) ?: return@mapNotNull null
            val spelling = sourceToken(line, range) ?: return@mapNotNull null
            if (!callAt(line, range, receiverRequired = false)) return@mapNotNull null
            if (spelling != identity.memberName) {
                if (spelling !in aliases[use.location.path].orEmpty() ||
                    line.substring(0, range.start.character).trimEnd().endsWith('.')
                ) return@mapNotNull null
                sourceNames[use.location] = spelling
            }
            use.location
        }
        val javaUses = jdtCalls.filter { it.methodJvmIdentity == identity }
            .mapNotNull { use -> SourceLocation(use.path, use.nameRange).takeIf(::exactMember) }
        val selectedUse = if (javaCursor) selected(declaration) || javaUses.any(::selected) else kotlinUses.any(::selected)
        if (!selectedUse) return null
        val locations = kotlinUses + javaUses + listOfNotNull(declaration.takeIf { includeDeclaration })
        val references = referencePayload(snapshot, locations, limit, javaPaths) ?: return null
        val provenance = hash(listOf(context.view.contextHash, overlay?.overlayHash ?: context.snapshot.hash,
            compiler.attestation.snapshotHash, compiler.attestation.buildProjectionHash, compiler.attestation.toolchainProjectionHash, javaOutputHash,
            identity.toString(), declaration.toString()) + locations.map { it.toString() })
        return KotlinDraftAssistResult.Ready(
            references.copy(javaMethodIdentity = identity, javaMethodSourceNames = sourceNames), provenance, null,
        )
    }

    fun localJavaOverlayDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult {
        val scopeRefusal = refused("kotlin.draftSourceSetScopeUnavailable",
            "Every captured document must belong to the selected evaluated Kotlin and Java MAIN")
        val snapshot = KotlinJvmBuildModelIntegration.attach(overlay.providerSnapshot, toolchain)
        val scoped = KotlinSavedPublicJvmRename.scopedMain(snapshot, path) ?: return scopeRefusal
        val scopedPaths = scoped.files.mapTo(mutableSetOf()) { it.path }
        val javaPaths = scoped.files.filter { it.languageId == "java" }.mapTo(mutableSetOf()) { it.path }
        if (path !in scopedPaths || path in javaPaths || overlay.documents.any { it.path !in scopedPaths }) return scopeRefusal

        var javaAnalysis: JdtJavaSemanticAnalysisResult? = null
        val evaluation = try {
            KotlinSavedJvmCompiler.evaluate(context, scoped, path, toolchain, cancellation) { kotlin ->
                kotlin.compilerDiagnosticsWithOutput(scoped) { kotlinOutput ->
                    javaAnalysis = JavaLanguageAdapter().withDiagnosticsOverlay(scoped) { staged ->
                        JdtJavaSemanticAnalyzer().analyze(staged, cancellation, listOf(kotlinOutput))
                    }
                }
            }
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code == "intelligence.cancelled" || failure.code == "kotlin.mixedJavaBinaryAmbiguous") {
                return refused(failure.code, failure.message.orEmpty())
            }
            context.authority.requireCurrent()
            return draftDefinitionUnavailable()
        } catch (_: JdtJavaAnalysisCancelledException) {
            return cancelled()
        } catch (_: IOException) {
            return draftDefinitionUnavailable()
        } catch (_: IllegalArgumentException) {
            return draftDefinitionUnavailable()
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val compiler = evaluation.value as? KotlinCompilerDiagnosticsResult.Available ?: return draftDefinitionUnavailable()
        val attested = compiler.attestation
        val javaOutputHash = evaluation.javaOutputHash ?: return draftDefinitionUnavailable()
        if (compiler.symbolFailure != null || attested.process == null || attested.snapshotHash != scoped.hash ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return draftDefinitionUnavailable()
        val identity = externalJavaCall(overlay, path, point, compiler) ?: return draftDefinitionUnavailable()
        val target = javaAnalysis?.let { MixedKotlinReadService.localJavaStaticMethod(it, javaPaths, identity) }
            ?: return draftDefinitionUnavailable()
        val source = scoped.files.singleOrNull { it.path == target.path } ?: return draftDefinitionUnavailable()
        val captured = overlay.authority(target.path)
        val digest = captured?.contentSha256 ?: hash(listOf(source.content))
        val origin = if (captured == null) KotlinDraftDefinitionOrigin.LOCAL_JAVA_SAVED else KotlinDraftDefinitionOrigin.LOCAL_JAVA_DRAFT
        val provenance = hash(listOf(context.view.contextHash, overlay.overlayHash, attested.snapshotHash,
            attested.toolchainProjectionHash, attested.buildProjectionHash, javaOutputHash, identity.toString(), target.toString(), digest))
        return KotlinDraftAssistResult.Ready(KotlinDraftAssistPayload.Definition(target, identity, digest, origin), provenance, null)
    }

    fun query(
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        path: Path,
        point: SourcePosition,
        limit: Int,
        contextHash: String,
        cancellation: SemanticCancellationToken,
        boundContext: JavaBoundContext,
        toolchain: KotlinSemanticToolchain,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
        includeDeclaration: Boolean = true,
    ): KotlinDraftAssistResult {
        val document = overlay.document(path) ?: return refused("kotlin.draftDocumentMissing", "The selected Kotlin buffer is required")
        scopeRefusal(overlay, path)?.let { return it }
        val text = document.content
        val line = text.splitToSequence('\n').drop(point.line).firstOrNull()?.removeSuffix("\r")
            ?: return shapeUnavailable()
        if (line.length > MAX_LINE_LENGTH || point.character > line.length) return shapeUnavailable()
        val offset = runCatching { TextEdits.offsetOf(text, point) }.getOrNull() ?: return shapeUnavailable()
        if (offset > 0 && offset < text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()) {
            return shapeUnavailable()
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val proofs = mutableListOf<String>()
        var testJavaEvidence: MixedKotlinJavaEvidence? = null
        fun provenCompiler(mixed: MixedKotlinReadResult.Available): KotlinCompilerDiagnosticsResult.Available? {
            val result = mixed.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return null
            if (result.symbolFailure != null || result.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } ||
                result.attestation.process == null
            ) return null
            if (mixed.testMainClasses != null) testJavaEvidence = mixed.javaEvidence
            proofs += listOf(result.attestation.snapshotHash, result.attestation.toolchainProjectionHash,
                result.attestation.buildProjectionHash, result.attestation.ephemeralClasspathHash).joinToString("\u0000")
            return result
        }
        fun compile(snapshot: ProjectSnapshot): KotlinCompilerDiagnosticsResult.Available? {
            if (cancellation.isCancellationRequested()) return null
            val mixed = analyze(snapshot) as? MixedKotlinReadResult.Available ?: return null
            return provenCompiler(mixed)
        }
        val project = overlay.providerSnapshot
        val payload = when (kind) {
            KotlinDraftAssistKind.REFERENCES -> {
                val compiler = compile(project)
                    ?: return if (cancellation.isCancellationRequested()) cancelled() else compilationUnavailable()
                val testScope = MixedKotlinReadService.isOwnedTestSource(project, path)
                if (testScope && testJavaEvidence == null) return draftReferencesUnavailable()
                sameSourceSetReferences(overlay, path, point, compiler, includeDeclaration, limit, allowJvmStatic = !testScope) {
                    declaration, identity, bridge ->
                    KotlinSavedJavaJvmStaticDefinitionService.draftJavaCallers(
                        boundContext, overlay, declaration, identity, bridge, toolchain, cancellation,
                    )?.also { proofs += it.provenanceHash }
                } ?: return draftReferencesUnavailable()
            }
            KotlinDraftAssistKind.DEFINITION -> {
                val mixed = analyze(project) as? MixedKotlinReadResult.Available
                val compiler = mixed?.let(::provenCompiler)
                val testScope = MixedKotlinReadService.isOwnedTestSource(project, path)
                if (cancellation.isCancellationRequested()) return cancelled()
                val local = if (mixed != null && compiler != null && (!testScope || testJavaEvidence != null)) {
                    localDefinition(overlay, path, point, compiler, allowJvmStatic = !testScope)
                        ?: localJavaDefinition(boundContext, overlay, path, point, mixed, compiler)
                } else null
                if (local == null) {
                    if (testScope) return draftDefinitionUnavailable()
                    val upstreamKotlin = KotlinDownstreamPublicTypeRename.draftCallAssist(
                        boundContext, overlay, kind, path, point, null, toolchain, cancellation,
                        documentAuthorityVerified = true,
                    )
                    if (upstreamKotlin is KotlinDraftAssistResult.Ready ||
                        upstreamKotlin is KotlinDraftAssistResult.Refused && upstreamKotlin.code != "kotlin.draftDefinitionUnavailable"
                    ) return upstreamKotlin
                    return upstreamJavaDefinition(boundContext, overlay, path, point, toolchain, cancellation)
                }
                local
            }
            KotlinDraftAssistKind.ADD_MISSING_IMPORT -> {
                try {
                    missingImport(
                        overlay, path, point, line, text, boundContext, cancellation, analyze, ::compile,
                    )
                        ?: return if (cancellation.isCancellationRequested()) cancelled()
                        else refused("kotlin.missingImportUnavailable", "A single compiler-proven import cannot be proposed for this draft")
                } catch (refusal: MissingImportRefusal) {
                    return refused(refusal.code, refusal.message.orEmpty())
                }
            }
            KotlinDraftAssistKind.COMPLETION -> {
                val slot = call.findAll(line).singleOrNull { match ->
                    val name = requireNotNull(match.groups[1])
                    point.character == name.range.last + 1 && name.value.isNotEmpty()
                }
                val lineStart = offset - point.character
                if (slot == null) {
                    KotlinDraftAssistPayload.Completion(receiverCompletion(project, path, point, line, lineStart, text, limit, ::compile)
                        ?: return shapeUnavailable())
                } else {
                    val name = requireNotNull(slot.groups[1])
                    val repaired = text.replaceRange(lineStart + slot.range.first, lineStart + slot.range.last + 1, "kotlin.TODO()")
                    val catalogue = compile(withSource(project, path, repaired)) ?: return compilationUnavailable()
                    val functions = catalogue.symbols?.symbols.orEmpty().filter {
                        it.kind == Symbol.Kind.FUNCTION && it.name.startsWith(name.value) && it.name.matches(identifier) &&
                            overlay.document(it.location.path) != null
                    }.groupBy(Symbol::name)
                    val replacement = SourceRange(SourcePosition(point.line, name.range.first), point)
                    val entries = buildList {
                        for ((candidate, declarations) in functions.toSortedMap().entries.take(minOf(limit, MAX_PROBES))) {
                            if (cancellation.isCancellationRequested()) return cancelled()
                            val changed = text.replaceRange(lineStart + name.range.first, offset, candidate)
                            val probed = withSource(project, path, changed)
                            val compiler = compile(probed) ?: continue
                            val range = SourceRange(replacement.start, SourcePosition(point.line, name.range.first + candidate.length))
                            val target = functionAt(compiler, path, range) ?: continue
                            if (declarations.none { it.id == target.id }) continue
                            val signature = signature(probed, target) ?: continue
                            add(SemanticCompletionItem(candidate, Symbol.Kind.FUNCTION, detail = signature.label,
                                insertText = candidate, replacementRange = replacement))
                        }
                    }
                    KotlinDraftAssistPayload.Completion(entries)
                }
            }
            KotlinDraftAssistKind.HOVER -> {
                val compiler = compile(project) ?: return compilationUnavailable()
                val usages = compiler.usages.filter { contains(it.location, path, point) }.distinct()
                if (usages.size > 1) return shapeUnavailable()
                val usage = usages.singleOrNull()
                val target = compiler.symbols?.symbols.orEmpty().singleOrNull {
                    it.kind == Symbol.Kind.FUNCTION &&
                        if (usage == null) contains(it.location, path, point) else it.id == usage.targetId
                }
                if (target == null) {
                    jvmHover(compiler, path, point) ?: return shapeUnavailable()
                } else {
                    val signature = signature(project, target) ?: return shapeUnavailable()
                    KotlinDraftAssistPayload.Hover(usage?.location?.range ?: target.location.range, signature.label)
                }
            }
            KotlinDraftAssistKind.SIGNATURE_HELP -> {
                val slot = call.findAll(line).singleOrNull { match ->
                    val args = requireNotNull(match.groups[2])
                    point.character in args.range.first..(args.range.last + 1)
                }
                val compiler = slot?.let { compile(project) }
                val closed = if (slot != null && compiler != null) closedSignature(project, path, point, slot, compiler) else null
                closed ?: openSignature(project, path, point, line, offset, text, ::compile)
                    ?: return if (cancellation.isCancellationRequested()) cancelled()
                    else if (slot != null && compiler == null) compilationUnavailable() else shapeUnavailable()
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val provenance = hash(listOf(contextHash, overlay.baseSnapshotHash, overlay.overlayHash, kind.name, path.toString(), point.toString()) + proofs)
        return KotlinDraftAssistResult.Ready(payload, provenance, testJavaEvidence)
    }

    private fun scopeRefusal(overlay: ImmutableEditorOverlay, selected: Path): KotlinDraftAssistResult.Refused? =
        MixedKotlinReadService.draftScopeRefusal(overlay.providerSnapshot, selected, overlay.documents.map { it.path }.toSet())
            ?.let { refused(it.code, it.message) }

    internal fun hash(values: List<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(values.joinToString("\u0000").toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun missingImport(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        line: String,
        text: String,
        context: JavaBoundContext,
        cancellation: SemanticCancellationToken,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.AddMissingImport? {
        val site = missingImportSite(line, point, text) ?: return null
        val project = overlay.providerSnapshot
        val initial = analyze(project)
        if (initial is MixedKotlinReadResult.Refused && initial.code == "kotlin.mixedJavaBinaryAmbiguous") {
            throw MissingImportRefusal("kotlin.missingImportAmbiguous", "The selected source set has competing Java class origins")
        }
        val evidence = initial as? MixedKotlinReadResult.Available ?: return null
        val observed = evidence.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return null
        val scope = evidence.importScope ?: return null
        if (!unresolvedImportType(observed, path, site)) return null

        val companionDraftPaths = overlay.documents.map { it.path }.toSet() - path
        val found = KotlinImportCatalog.find(project, path, site.offset, site.name, context, scope, companionDraftPaths, cancellation) {
            compile(withSource(project, path, site.replaceType(text, KotlinImportCatalog.NEUTRAL_TYPE)))
        }
        val candidate = when (found) {
            is KotlinImportCandidateResult.Unique -> found.candidate
            KotlinImportCandidateResult.Ambiguous ->
                throw MissingImportRefusal("kotlin.missingImportAmbiguous", "The selected name has multiple qualified JVM candidates")
            KotlinImportCandidateResult.Unavailable -> return null
        }
        return proveImport(path, text, site, candidate) { draft -> compile(withSource(project, path, draft)) }
    }

    internal data class MissingImportSite(
        val name: String,
        val start: SourcePosition,
        val offset: Int,
        val eol: String,
    ) {
        fun replaceType(text: String, replacement: String): String = text.replaceRange(offset, offset + name.length, replacement)
    }

    private fun missingImportSite(line: String, point: SourcePosition, text: String): MissingImportSite? {
        val type = missingImportProperty.matchEntire(line)?.groups?.get(1) ?: return null
        if (point.character !in type.range.first..(type.range.last + 1)) return null
        val headerEnd = text.indexOf('\n')
        if (headerEnd < 0 || !packageDirective.matches(text.substring(0, headerEnd).removeSuffix("\r"))) return null
        val eol = if (text[headerEnd - 1] == '\r') "\r\n" else "\n"
        val start = SourcePosition(point.line, type.range.first)
        return MissingImportSite(type.value, start, TextEdits.offsetOf(text, start), eol)
    }

    internal fun unresolvedImportType(
        observed: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        site: MissingImportSite,
    ): Boolean {
        val error = observed.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }.singleOrNull() ?: return false
        val location = error.location ?: return false
        return observed.attestation.process != null && error.code == "KOTLIN_UNRESOLVED_REFERENCE" &&
            location.path == path && location.range.start == site.start
    }

    internal fun proveImport(
        path: Path,
        text: String,
        site: MissingImportSite,
        candidate: KotlinImportCandidate,
        compile: (String) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.AddMissingImport? {
        val owner = candidate.qualifiedName
        val insertion = SourcePosition(1, 0)
        val edit = TextEdit(SourceRange(insertion, insertion), "${site.eol}import $owner${site.eol}")
        val corrected = TextEdits.apply(text, listOf(edit))
        val qualified = site.replaceType(text, owner)
        val repaired = compile(corrected) ?: return null
        val control = compile(qualified) ?: return null
        val repairedLocation = site.start.copy(line = site.start.line + 2)
        val controlLocation = site.start.copy(character = site.start.character + owner.length - site.name.length)
        fun binds(result: KotlinCompilerDiagnosticsResult.Available, location: SourcePosition): Boolean =
            candidate.kotlinSymbol?.let { id ->
                result.usages.any { it.location.path == path && it.location.range.start == location && it.targetId == id }
            } ?: result.externalTypeUsages.any {
                it.location.path == path && it.location.range.start == location && it.jvmBinaryName == owner
            }
        if (!binds(repaired, repairedLocation) || !binds(control, controlLocation)) return null
        // The qualified control resolves the same reference without changing import scope.
        val repairedTypes = repaired.externalTypeUsages.filterNot {
            it.location.path == path && it.location.range.start.line == 2 && it.jvmBinaryName == owner
        }
        val repairedUsages = repaired.usages.filterNot {
            it.location.path == path && it.location.range.start.line == 2 && it.targetId == candidate.kotlinSymbol
        }
        if (repairedTypes.map { it.location.path to it.jvmBinaryName } != control.externalTypeUsages.map { it.location.path to it.jvmBinaryName } ||
            repairedUsages.map { it.location.path to it.targetId } != control.usages.map { it.location.path to it.targetId } ||
            repaired.externalCallableUsages.map { listOf(it.location.path, it.jvmOwner, it.callableName, it.jvmDescriptor) } !=
            control.externalCallableUsages.map { listOf(it.location.path, it.jvmOwner, it.callableName, it.jvmDescriptor) }
        ) return null
        return KotlinDraftAssistPayload.AddMissingImport(path, owner, edit)
    }

    private class MissingImportRefusal(val code: String, message: String) : RuntimeException(message)

    private fun closedSignature(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        slot: MatchResult,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val name = requireNotNull(slot.groups[1])
        val args = requireNotNull(slot.groups[2])
        val range = SourceRange(SourcePosition(point.line, name.range.first), SourcePosition(point.line, name.range.last + 1))
        val target = functionAt(compiler, path, range) ?: return null
        val signature = signature(project, target) ?: return null
        val arguments = argument.findAll(args.value).toList()
        if (arguments.size != signature.parameters.size) return null
        val active = arguments.indexOfFirst { point.character <= args.range.first + it.range.last }
            .takeIf { it >= 0 } ?: arguments.lastIndex.takeIf { it >= 0 }
        return KotlinDraftAssistPayload.SignatureHelp(signature, active)
    }

    private fun openSignature(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        offset: Int,
        text: String,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val tail = line.substring(point.character).trim(' ', '\t')
        if (tail.isNotEmpty() && tail != ")") return null
        val end = offset + (line.length - point.character)
        val slot = openCall.find(line.substring(0, point.character)) ?: return null
        val name = requireNotNull(slot.groups[1])
        val precedingArguments = argument.findAll(slot.groupValues[2]).count()
        val callStart = offset - point.character + slot.range.first
        // A bare TODO may make an unannotated property infer the unsupported type Nothing.
        // Unit is only a catalogue placeholder. The real call must compile again below.
        val (repaired, catalogue) = listOf("kotlin.TODO()", "kotlin.Unit").firstNotNullOfOrNull { placeholder ->
            val candidate = withSource(project, path, text.replaceRange(callStart, end, placeholder))
            compile(candidate)?.let { candidate to it }
        } ?: return null
        // The inserted arguments prove a single continuation. Refuse a same-name overload instead
        // of letting speculative Nothing arguments select one branch on the user's behalf.
        val declaration = catalogue.symbols?.symbols.orEmpty().singleOrNull {
            it.kind == Symbol.Kind.FUNCTION && it.name == name.value
        } ?: return null
        val signature = signature(repaired, declaration) ?: return null
        val missing = signature.parameters.size - precedingArguments
        if (missing <= 0) return null
        val suffix = (1..missing).joinToString(", ") { "kotlin.TODO()" } + ")"
        val probe = withSource(project, path, text.replaceRange(offset, end, suffix))
        val compiler = compile(probe) ?: return null
        val range = SourceRange(SourcePosition(point.line, name.range.first), SourcePosition(point.line, name.range.last + 1))
        if (functionAt(compiler, path, range)?.id != declaration.id) return null
        return KotlinDraftAssistPayload.SignatureHelp(signature, precedingArguments)
    }

    private fun receiverCompletion(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        lineStart: Int,
        text: String,
        limit: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): List<SemanticCompletionItem>? {
        if (point.character != line.length) return null
        val slot = receiverSlot.find(line) ?: return null
        val prefix = slot.groupValues[1]
        val start = line.length - prefix.length
        val endOffset = lineStart + line.length
        val repaired = withSource(project, path, text.replaceRange(lineStart + slot.range.first, endOffset, "kotlin.TODO()"))
        val catalogue = compile(repaired) ?: return null
        val candidates = catalogue.symbols?.symbols.orEmpty().asSequence()
            .filter { it.kind == Symbol.Kind.FUNCTION && it.name.startsWith(prefix) && it.name.matches(identifier) }
            .filter { signature(repaired, it)?.parameters?.isEmpty() == true }
            .groupBy(Symbol::name)
        val replacement = SourceRange(SourcePosition(point.line, start), point)
        return candidates.toSortedMap().entries.take(minOf(limit, MAX_PROBES)).mapNotNull { (name, declarations) ->
            val insertion = "$name()"
            val probe = withSource(project, path, text.replaceRange(lineStart + start, endOffset, insertion))
            val compiler = compile(probe) ?: return@mapNotNull null
            val range = SourceRange(replacement.start, SourcePosition(point.line, start + name.length))
            val bound = functionAt(compiler, path, range)?.takeIf { symbol -> declarations.any { it.id == symbol.id } }
                ?: return@mapNotNull null
            val signature = signature(probe, bound) ?: return@mapNotNull null
            SemanticCompletionItem(name, Symbol.Kind.FUNCTION, detail = signature.label, insertText = insertion, replacementRange = replacement)
        }
    }

    private fun jvmHover(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        point: SourcePosition,
    ): KotlinDraftAssistPayload.Hover? {
        val calls = compiler.externalCallableUsages.filter { contains(it.location, path, point) }.distinct()
        if (calls.isNotEmpty()) {
            val call = calls.singleOrNull()?.takeIf { it.jvmDescriptor.isNotBlank() } ?: return null
            return KotlinDraftAssistPayload.Hover(call.location.range, "${call.jvmOwner}#${call.callableName}${call.jvmDescriptor}")
        }
        val type = compiler.externalTypeUsages.filter { contains(it.location, path, point) }.distinct().singleOrNull()
            ?: return null
        return KotlinDraftAssistPayload.Hover(type.location.range, type.jvmBinaryName)
    }

    internal fun withSource(snapshot: ProjectSnapshot, path: Path, content: String): ProjectSnapshot =
        snapshot.copy(files = snapshot.files.map { if (it.path == path) it.copy(content = content) else it })

    private fun contains(location: SourceLocation, path: Path, point: SourcePosition) =
        location.path == path && point >= location.range.start && point < location.range.end

    private fun functionAt(result: KotlinCompilerDiagnosticsResult.Available, path: Path, range: SourceRange): Symbol? {
        val target = result.usages.filter { it.location == SourceLocation(path, range) }.map { it.targetId }.distinct().singleOrNull()
            ?: return null
        return result.symbols?.symbols?.singleOrNull { it.id == target && it.kind == Symbol.Kind.FUNCTION }
    }

    private fun sameSourceSetReferences(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        includeDeclaration: Boolean,
        limit: Int,
        allowJvmStatic: Boolean,
        savedJavaCallers: (SourceLocation, JdtJavaJvmIdentity, JdtJavaJvmIdentity) ->
            KotlinSavedJavaJvmStaticDefinitionService.DraftJavaCallers?,
    ): KotlinDraftAssistPayload.References? {
        val snapshot = overlay.providerSnapshot
        val selectedUsages = compiler.usages.filter { contains(it.location, path, point) }
        val selectedIds = selectedUsages.map { it.targetId }.toSet()
        val symbols = compiler.symbols?.symbols ?: return null
        val selected = symbols.filter { it.id in selectedIds || contains(it.location, path, point) }
        val constructorProperty = if (selectedUsages.isEmpty()) constructorPropertyDeclaration(compiler, selected) else null
        val target = constructorProperty ?: selected.map { symbol ->
            if (symbol.kind != Symbol.Kind.CONSTRUCTOR) symbol
            else {
                val owner = compiler.declarations[symbol.id]?.jvmOwner ?: return null
                localClassOwner(compiler, symbol.location.path, owner) ?: return null
            }
        }.distinctBy { it.id }.singleOrNull() ?: return null
        val declaration = compiler.declarations[target.id] ?: return null
        val mutableKind = declaration.plainPropertyKind?.takeIf { it.isMutable }
        val companionIdentity = if (target.kind == Symbol.Kind.FUNCTION &&
            !declaration.isTopLevelFunction && isOwnedCompanionFunction(snapshot, compiler, target, declaration, allowJvmStatic)
        ) callableIdentity(declaration) else null
        val ids = when (target.kind) {
            Symbol.Kind.FUNCTION -> {
                if (companionIdentity != null) {
                    if (!contains(target.location, path, point) && selectedUsages.none {
                            it.targetId == target.id && draftCallAt(overlay, it.location, receiverRequired = true)
                        }
                    ) return null
                } else if (!declaration.isTopLevelFunction &&
                    (!declaration.jvmDescriptor.startsWith("(") || !isOwnedClassMember(compiler, target))
                ) return null
                setOf(target.id)
            }
            Symbol.Kind.PROPERTY -> {
                if (declaration.plainPropertyKind == null) return null
                if (mutableKind != null && selectedUsages.any {
                    it.targetId == target.id && it.propertyAccess.toDraftAccess() == null
                }) return null
                if (!declaration.isTopLevelDeclaration) {
                    if (!isOwnedClassMember(compiler, target)) return null
                    if (!contains(target.location, path, point) &&
                        selectedUsages.none { it.targetId == target.id && draftPropertyReceiverAt(overlay, it.location) }
                    ) return null
                }
                setOf(target.id)
            }
            Symbol.Kind.CLASS -> {
                if (!declaration.isTopLevelDeclaration) return null
                val constructor = symbols.singleOrNull {
                    it.kind == Symbol.Kind.CONSTRUCTOR && it.location.path == target.location.path &&
                        compiler.declarations[it.id]?.jvmOwner == declaration.jvmOwner
                } ?: return null
                val evidence = compiler.declarations[constructor.id] ?: return null
                if (evidence.jvmName != "<init>" || evidence.jvmDescriptor != "(I)V" ||
                    !explicitPrimaryConstructor(snapshot, target.location, constructor.location)
                ) return null
                setOf(target.id, constructor.id)
            }
            else -> return null
        }

        val uses = compiler.usages.filter { it.targetId in ids }.let { targetUses ->
            if (companionIdentity == null) targetUses else {
                val sources = snapshot.files.associateBy { it.path }
                val lines = mutableMapOf<Path, List<String>>()
                targetUses.filter { use ->
                    val pathLines = lines.getOrPut(use.location.path) { sources[use.location.path]?.content?.lines().orEmpty() }
                    val range = use.location.range
                    val line = pathLines.getOrNull(range.start.line) ?: return@filter false
                    callAt(line, range, receiverRequired = true)
                }
            }
        }
        val declarationLocation = target.location.takeIf { includeDeclaration }
        val mutableProperty = mutableKind?.let { kind ->
            val accesses = buildMap<SourceLocation, KotlinDraftPropertyReferenceAccess> {
                uses.forEach { use ->
                    use.propertyAccess.toDraftAccess()?.let { put(use.location, it) }
                }
                declarationLocation?.let { put(it, KotlinDraftPropertyReferenceAccess.DECLARATION) }
            }
            KotlinDraftMutablePropertyReferences(kind, accesses)
        }
        val locations = mutableProperty?.accesses?.keys?.toList() ?: uses.map { it.location } + listOfNotNull(declarationLocation)
        val paths = locations.mapTo(mutableSetOf(path, target.location.path)) { it.path }
        if (MixedKotlinReadService.draftScopeRefusal(snapshot, path, paths) != null) return null
        val bridgeIdentity = companionIdentity?.let { jvmStaticBridgeIdentity(declaration) }
        val java = if (companionIdentity != null && bridgeIdentity != null)
            savedJavaCallers(target.location, companionIdentity, bridgeIdentity) else null
        val javaPaths = java?.locations.orEmpty().map { it.path }.toSet()
        return referencePayload(snapshot, locations + java?.locations.orEmpty(), limit, javaPaths)?.copy(
            mutableProperty = mutableProperty, companionIdentity = companionIdentity,
            jvmStaticBridgeIdentity = bridgeIdentity, sameModuleSavedJavaCallersAnalyzed = java != null,
        )
    }

    private fun KotlinCompilerPropertyAccess?.toDraftAccess(): KotlinDraftPropertyReferenceAccess? = when (this) {
        KotlinCompilerPropertyAccess.READ -> KotlinDraftPropertyReferenceAccess.READ
        KotlinCompilerPropertyAccess.WRITE -> KotlinDraftPropertyReferenceAccess.WRITE
        KotlinCompilerPropertyAccess.READ_WRITE -> KotlinDraftPropertyReferenceAccess.READ_WRITE
        KotlinCompilerPropertyAccess.UNSUPPORTED, null -> null
    }

    private fun constructorPropertyDeclaration(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        candidates: List<Symbol>,
    ): Symbol? {
        if (candidates.size != 2) return null
        val property = candidates.singleOrNull { it.kind == Symbol.Kind.PROPERTY } ?: return null
        val parameter = candidates.singleOrNull { it.kind == Symbol.Kind.PARAMETER } ?: return null
        val propertyEvidence = compiler.declarations[property.id] ?: return null
        val parameterEvidence = compiler.declarations[parameter.id] ?: return null
        return property.takeIf {
            propertyEvidence.plainPropertyKind in setOf(KotlinPlainPropertyKind.CONSTRUCTOR, KotlinPlainPropertyKind.MUTABLE_CONSTRUCTOR) &&
                parameter.location == property.location && parameter.name == property.name &&
                parameterEvidence.jvmName == "<init>" && parameterEvidence.jvmOwner == propertyEvidence.jvmOwner
        }
    }

    internal fun referencePayload(
        snapshot: ProjectSnapshot,
        locations: List<SourceLocation>,
        limit: Int,
        savedJavaPaths: Set<Path> = emptySet(),
    ): KotlinDraftAssistPayload.References? {
        val all = locations.distinct().sortedWith(
            compareBy({ it.path.toString() }, { it.range.start }, { it.range.end }),
        )
        val returned = all.take(limit)
        val sources = snapshot.files.associateBy { it.path }
        val hashes = returned.map { it.path }.distinct().associateWith { locationPath ->
            val source = sources[locationPath]?.takeIf {
                it.languageId == "kotlin" || it.languageId == "java" && locationPath in savedJavaPaths
            } ?: return null
            hash(listOf(source.content))
        }
        return KotlinDraftAssistPayload.References(returned, hashes, all.size)
    }

    private fun localDefinition(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        allowJvmStatic: Boolean,
    ): KotlinDraftAssistPayload.Definition? {
        val usages = compiler.usages.filter { contains(it.location, path, point) }.distinct()
        val ids = usages.map { it.targetId }.toSet()
        val targets = compiler.symbols?.symbols.orEmpty().filter { it.id in ids }
        if (targets.size != ids.size) return null
        val target = selectLocalDefinitionTarget(compiler, targets) ?: return null
        val usage = usages.singleOrNull { it.targetId == target.id } ?: return null
        val declaration = compiler.declarations[target.id]?.takeIf { it.jvmOwner.isNotBlank() } ?: return null
        val owner = declaration.jvmOwner
        val isCompanionFunction = target.kind == Symbol.Kind.FUNCTION && !declaration.isTopLevelFunction &&
            isOwnedCompanionFunction(overlay.providerSnapshot, compiler, target, declaration, allowJvmStatic)
        val (location, identity) = when (target.kind) {
            Symbol.Kind.CLASS -> {
                if (!declaration.isTopLevelDeclaration || draftCallAt(overlay, usage.location) ||
                    compiler.externalCallableUsages.any {
                        it.callableName == "<init>" && it.jvmOwner == owner && contains(it.location, path, point)
                    }
                ) return null
                target.location to JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
            }
            Symbol.Kind.CONSTRUCTOR -> {
                if (declaration.jvmName != "<init>" || !declaration.jvmDescriptor.endsWith(")V") ||
                    !draftCallAt(overlay, usage.location)
                ) return null
                val type = localClassOwner(compiler, target.location.path, owner) ?: return null
                if (!explicitPrimaryConstructor(overlay.providerSnapshot, type.location, target.location)) return null
                type.location to JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, "<init>", declaration.jvmDescriptor)
            }
            Symbol.Kind.FUNCTION -> {
                if (declaration.jvmName.isBlank() || !declaration.jvmDescriptor.startsWith("(")) return null
                if (!declaration.isTopLevelFunction &&
                    (!(isCompanionFunction || isOwnedClassMember(compiler, target)) ||
                        !draftCallAt(overlay, usage.location, receiverRequired = true))
                ) return null
                target.location to callableIdentity(declaration)
            }
            Symbol.Kind.PROPERTY -> {
                val kind = declaration.plainPropertyKind ?: return null
                if (kind.isMutable &&
                    (usage.propertyAccess == null || usage.propertyAccess == KotlinCompilerPropertyAccess.UNSUPPORTED)
                ) return null
                if (!declaration.isTopLevelDeclaration &&
                    (!isOwnedClassMember(compiler, target) || !draftPropertyReceiverAt(overlay, usage.location))
                ) return null
                target.location to null
            }
            else -> return null
        }
        val targetPath = location.path
        val savedDigest = if (overlay.document(targetPath) == null) {
            val snapshot = overlay.providerSnapshot
            if (MixedKotlinReadService.draftScopeRefusal(snapshot, path, setOf(path, targetPath)) != null) return null
            val source = snapshot.files.singleOrNull { it.path == targetPath && it.languageId == "kotlin" } ?: return null
            hash(listOf(source.content))
        } else null
        val origin = if (savedDigest == null) KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_DRAFT
            else KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_SAVED
        val property = if (identity == null) KotlinDraftPropertyIdentity(
            owner, target.name, declaration.jvmDescriptor, target.id.value, requireNotNull(declaration.plainPropertyKind),
        ) else null
        return KotlinDraftAssistPayload.Definition(location, identity, savedDigest, origin, property,
            isReadWritePropertyAccess = usage.propertyAccess == KotlinCompilerPropertyAccess.READ_WRITE,
            isCompanionFunction = isCompanionFunction,
            jvmStaticBridgeIdentity = if (isCompanionFunction) jvmStaticBridgeIdentity(declaration) else null)
    }

    private fun upstreamJavaDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult {
        val cursor = SourceLocation(path, SourceRange(point, point))
        val mixed = MixedKotlinReadService.analyzeDraftUpstreamJavaDefinition(
            context, overlay.providerSnapshot, cursor, overlay.documents.map { it.path }.toSet(), toolchain, cancellation,
        )
        if (cancellation.isCancellationRequested()) return cancelled()
        if (mixed is MixedKotlinReadResult.Refused) return upstreamJavaRefusal(mixed.code, mixed.message)
        mixed as MixedKotlinReadResult.Available
        val proof = when (val resolved = mixed.upstreamDefinition) {
            is KotlinUpstreamDefinition.Available -> resolved
            is KotlinUpstreamDefinition.Refused -> return upstreamJavaRefusal(resolved.code, resolved.message)
            else -> return draftDefinitionUnavailable()
        }
        val scope = proof.mainDependencyScope ?: return draftDefinitionUnavailable()
        val source = context.snapshot.files.singleOrNull { it.path == proof.location.path && it.languageId == "java" }
            ?: return draftDefinitionUnavailable()
        return KotlinDraftAssistResult.Ready(
            KotlinDraftAssistPayload.Definition(proof.location, proof.identity, hash(listOf(source.content)),
                KotlinDraftDefinitionOrigin.UPSTREAM_JAVA_SAVED),
            hash(listOf(overlay.overlayHash, "definition", MixedKotlinReadService.provenance(context, mixed, proof.location))),
            null,
            scope,
        )
    }

    private fun upstreamJavaRefusal(code: String, message: String): KotlinDraftAssistResult.Refused =
        if (code == "kotlin.upstreamDefinitionAmbiguous" || code == "kotlin.upstreamDefinitionStale") refused(code, message)
        else draftDefinitionUnavailable()

    private fun localJavaDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        mixed: MixedKotlinReadResult.Available,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): KotlinDraftAssistPayload.Definition? {
        val identity = externalJavaCall(overlay, path, point, compiler) ?: return null
        val target = MixedKotlinReadService.localDraftJavaStaticMethod(context, mixed, identity) ?: return null
        val source = context.snapshot.files.singleOrNull { it.path == target.path && it.languageId == "java" } ?: return null
        return KotlinDraftAssistPayload.Definition(target, identity, hash(listOf(source.content)),
            KotlinDraftDefinitionOrigin.LOCAL_JAVA_SAVED)
    }

    private fun externalJavaCall(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): JdtJavaJvmIdentity? {
        if (compiler.usages.any { contains(it.location, path, point) }) return null
        val usage = compiler.externalCallableUsages.filter { contains(it.location, path, point) }.distinct().singleOrNull()
            ?: return null
        if (!usage.jvmDescriptor.startsWith("(") || usage.callableName == "<init>" ||
            !draftCallAt(overlay, usage.location, receiverRequired = true)
        ) return null
        return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, usage.jvmOwner, usage.callableName, usage.jvmDescriptor)
    }

    private fun selectLocalDefinitionTarget(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        targets: List<Symbol>,
    ): Symbol? {
        targets.singleOrNull()?.let { return it }
        val constructor = targets.singleOrNull { it.kind == Symbol.Kind.CONSTRUCTOR } ?: return null
        val owner = compiler.declarations[constructor.id]?.jvmOwner ?: return null
        val type = localClassOwner(compiler, constructor.location.path, owner) ?: return null
        return constructor.takeIf { targets.size == 2 && type in targets }
    }

    private fun isOwnedClassMember(compiler: KotlinCompilerDiagnosticsResult.Available, target: Symbol): Boolean {
        val declaration = compiler.declarations[target.id] ?: return false
        if (declaration.isCompanion || declaration.hasExtensionReceiver || declaration.jvmName != target.name) return false
        val owner = localClassOwner(compiler, target.location.path, declaration.jvmOwner) ?: return false
        val ownerRange = compiler.declarations[owner.id]?.declarationRange ?: return false
        return target.location.range.start >= ownerRange.start && target.location.range.end <= ownerRange.end
    }

    private fun callableIdentity(declaration: KotlinCompilerDeclarationEvidence): JdtJavaJvmIdentity =
        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName, declaration.jvmDescriptor)

    private fun jvmStaticBridgeIdentity(declaration: KotlinCompilerDeclarationEvidence): JdtJavaJvmIdentity? =
        declaration.jvmStaticBridgeOwner?.takeIf { declaration.jvmDescriptor == "(I)I" }
            ?.let { callableIdentity(declaration).copy(ownerBinaryName = it) }

    internal fun isOwnedCompanionFunction(
        snapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        function: Symbol,
        declaration: KotlinCompilerDeclarationEvidence,
        allowJvmStatic: Boolean,
        allowJavaDraftBridgeOverloads: Boolean = false,
    ): Boolean {
        val ownerName = declaration.jvmOwner
        val suffix = "\$Companion"
        val supportedDescriptor = declaration.jvmDescriptor in setOf("(I)I", "(Ljava/lang/String;)I") ||
            (allowJvmStatic && allowJavaDraftBridgeOverloads && declaration.jvmStaticBridgeOwner != null && declaration.jvmDescriptor == "(J)I")
        if (!ownerName.endsWith(suffix) || declaration.jvmName != function.name || declaration.hasJvmNameEffect ||
            declaration.hasExtensionReceiver || declaration.isSuspendFunction ||
            declaration.visibility != KotlinDeclarationVisibility.PUBLIC || !supportedDescriptor
        ) return false

        val targetPath = function.location.path
        val outer = localClassOwner(compiler, targetPath, ownerName.removeSuffix(suffix)) ?: return false
        val outerDeclaration = compiler.declarations.getValue(outer.id)
        if (outerDeclaration.isDataClass || outerDeclaration.isSealedClass || outerDeclaration.isValueClass) return false
        val companion = compiler.symbols?.symbols.orEmpty().singleOrNull {
            it.kind == Symbol.Kind.OBJECT && it.location.path == targetPath &&
                compiler.declarations[it.id]?.let { evidence -> evidence.isCompanion && evidence.jvmOwner == ownerName } == true
        } ?: return false
        val outerRange = outerDeclaration.declarationRange ?: return false
        val companionRange = compiler.declarations.getValue(companion.id).declarationRange ?: return false
        val functionRange = declaration.declarationRange ?: return false
        if (outerRange.start >= companionRange.start || companionRange.end >= outerRange.end ||
            companionRange.start >= functionRange.start || functionRange.end >= companionRange.end
        ) return false

        val bridgeOwner = declaration.jvmStaticBridgeOwner?.takeIf {
            declaration.jvmDescriptor == "(I)I" || allowJavaDraftBridgeOverloads
        }
        if (bridgeOwner != null) return allowJvmStatic && bridgeOwner == outerDeclaration.jvmOwner
        val content = snapshot.files.singleOrNull { it.path == targetPath }?.content ?: return false
        val start = TextEdits.offsetOf(content, functionRange.start)
        val name = TextEdits.offsetOf(content, function.location.range.start)
        return start < name && plainCompanionFunctionHeader.matches(content.substring(start, name))
    }

    private fun localClassOwner(compiler: KotlinCompilerDiagnosticsResult.Available, path: Path, owner: String): Symbol? =
        compiler.symbols?.symbols.orEmpty().singleOrNull {
            val evidence = compiler.declarations[it.id]
            it.kind == Symbol.Kind.CLASS && it.location.path == path &&
                evidence?.isTopLevelDeclaration == true && evidence.jvmOwner == owner
        }

    private fun explicitPrimaryConstructor(snapshot: ProjectSnapshot, type: SourceLocation, constructor: SourceLocation): Boolean {
        val nameEnd = type.range.end
        val opening = constructor.range.start
        if (opening.line != nameEnd.line || opening.character < nameEnd.character) return false
        val source = snapshot.files.singleOrNull { it.path == type.path }?.content ?: return false
        val line = source.lineSequence().drop(nameEnd.line).firstOrNull() ?: return false
        return line.getOrNull(opening.character) == '(' &&
            line.substring(nameEnd.character, opening.character).all(Char::isWhitespace)
    }

    private fun draftPropertyReceiverAt(overlay: ImmutableEditorOverlay, usage: SourceLocation): Boolean {
        val source = overlay.document(usage.path)?.content ?: return false
        val start = usage.range.start
        val line = source.lineSequence().drop(start.line).firstOrNull() ?: return false
        return line.take(start.character).trimEnd().endsWith('.')
    }

    private fun draftCallAt(overlay: ImmutableEditorOverlay, usage: SourceLocation, receiverRequired: Boolean = false): Boolean {
        val source = overlay.document(usage.path)?.content ?: return false
        val line = source.lineSequence().drop(usage.range.start.line).firstOrNull() ?: return false
        return callAt(line, usage.range, receiverRequired)
    }

    private fun callAt(line: String, range: SourceRange, receiverRequired: Boolean): Boolean {
        if (range.start.line != range.end.line || range.end.character > line.length) return false
        return (!receiverRequired || line.substring(0, range.start.character).trimEnd().endsWith('.')) &&
            line.substring(range.end.character).trimStart().startsWith('(')
    }

    internal fun signature(snapshot: ProjectSnapshot, symbol: Symbol): SemanticSignature? {
        val text = snapshot.files.singleOrNull { it.path == symbol.location.path }?.content ?: return null
        val offset = TextEdits.offsetOf(text, symbol.location.range.start)
        val declaration = text.substring(offset, (offset + MAX_HEADER_LENGTH).coerceAtMost(text.length))
        val match = header.find(declaration)?.takeIf { it.range.first == 0 && it.groupValues[1] == symbol.name } ?: return null
        val parameters = parameter.findAll(match.groupValues[2]).map { it.value.trim() }.toList()
        val label = StringBuilder("fun ").append(symbol.name).append('(')
        val spans = parameters.mapIndexed { index, value ->
            if (index != 0) label.append(", ")
            val start = label.length
            label.append(value)
            SemanticSignatureParameter(start, label.length)
        }
        label.append("): ").append(match.groupValues[3])
        return SemanticSignature(label.toString(), parameters = spans)
    }

    private fun compilationUnavailable() = refused("kotlin.draftCompilationUnavailable", "The draft could not be proven by K2")
    internal fun draftDefinitionUnavailable() =
        refused("kotlin.draftDefinitionUnavailable", "The call has no compiler-proven declaration in the qualified Kotlin source set")
    private fun draftReferencesUnavailable() =
        refused("kotlin.draftReferencesUnavailable", "The position does not select a supported compiler-proven Kotlin declaration in the owning source set")
    private fun shapeUnavailable() = refused("kotlin.draftShapeUnsupported", "The selected position has no supported Kotlin function or positional call")
    private fun cancelled() = refused("intelligence.cancelled", "Interactive semantic query was cancelled")
    private fun refused(code: String, message: String) = KotlinDraftAssistResult.Refused(code, message)
}

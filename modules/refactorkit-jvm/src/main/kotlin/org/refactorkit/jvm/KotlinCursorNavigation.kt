package org.refactorkit.jvm

import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerCursorProbe
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Chooses compiler evidence for cursor navigation inside one admitted JVM context. */
object KotlinCursorNavigation {
    enum class Kind(val operation: String, val relation: MixedKotlinNavigationQuery? = null) {
        DEFINITION("definition"),
        REFERENCES("references"),
        IMPLEMENTATIONS(MixedKotlinNavigationQuery.IMPLEMENTATIONS),
        TYPE_HIERARCHY(MixedKotlinNavigationQuery.HIERARCHY),
        CALL_HIERARCHY(MixedKotlinNavigationQuery.CALL_HIERARCHY);

        private constructor(relation: MixedKotlinNavigationQuery) : this(relation.wire, relation)
    }

    data class Draft(val snapshot: ProjectSnapshot, val documents: Set<Path>)

    data class ReferenceOptions(
        val includeDeclaration: Boolean,
        val includeNamedFunction: Boolean,
        val includeAliases: Boolean,
        val includeCallableReferences: Boolean,
        val includeJavaMethodReferences: Boolean,
    )

    data class Selection(
        val cursor: SourceLocation,
        val limit: Int,
        val direction: KotlinNavigationDirection?,
        val references: ReferenceOptions?,
        val draft: Draft?,
    )

    sealed interface References {
        data class Usages(val result: MixedKotlinReferenceResult) : References
        data class CompanionBridge(val result: KotlinSavedJavaJvmStaticDefinition) : References
        data class NamedFunction(val result: KotlinSavedJavaJvmStaticDefinitionService.NamedFunctionDefinition) : References
        data class LocalJava(val result: KotlinDraftAssistResult) : References
        data class DownstreamJava(val result: KotlinDraftAssistResult.Ready) : References
    }

    data class Result(
        val evidence: MixedKotlinReadResult,
        val relations: MixedKotlinNavigationResult? = null,
        val references: References? = null,
    )

    internal fun read(
        context: JavaBoundContext,
        kind: Kind,
        selection: Selection,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Result {
        val (cursor, limit, direction, references, draft) = selection
        val relation = kind.relation
        require((kind == Kind.REFERENCES) == (references != null)) { "Reference options must match the admitted cursor operation" }
        require(draft == null || relation != null) { "Structural navigation alone accepts a draft capture" }
        val aliasProbe = if (references != null || relation != null) {
            KotlinCompilerCursorProbe(cursor, objectAliasNavigation = true, typeAliasReferences = references != null)
        } else null
        val testLocal = if (draft == null && (kind == Kind.DEFINITION || kind == Kind.REFERENCES)) {
            MixedKotlinReadService.testLocalJavaNavigation(
                context, cursor, toolchain, cancellation,
                references = references != null, includeDeclaration = references?.includeDeclaration ?: false, limit = limit,
            )
        } else null
        val evidence = testLocal ?: when {
            relation != null -> MixedKotlinReadService.analyzeStructuralNavigation(
                context, draft?.snapshot ?: context.snapshot, cursor.path, toolchain, cancellation,
                draft?.documents ?: setOf(cursor.path), relation.mode, aliasProbe,
            )
            kind == Kind.DEFINITION -> MixedKotlinReadService.analyzeDefinition(context, cursor, toolchain, cancellation)
            else -> MixedKotlinReadService.analyze(
                context, cursor.path, toolchain, cancellation, captureReferenceBinaries = true, propertyNavigation = true,
                cursorProbe = aliasProbe, testMainReferenceCursor = cursor,
            )
        }
        if (references != null) {
            return readReferences(context, selection, toolchain, cancellation, references, evidence, testLocal != null)
        }
        val compiler = (evidence as? MixedKotlinReadResult.Available)?.compiler as? KotlinCompilerDiagnosticsResult.Available
        val relations = if (relation != null && compiler != null) {
            MixedKotlinSavedNavigation.find(cursor, compiler, relation, direction, cancellation)
        } else null
        return Result(evidence, relations = relations)
    }

    private fun readReferences(
        context: JavaBoundContext,
        selection: Selection,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        options: ReferenceOptions,
        evidence: MixedKotlinReadResult,
        testLocal: Boolean,
    ): Result {
        val cursor = selection.cursor
        val limit = selection.limit
        val available = evidence as? MixedKotlinReadResult.Available
        val compiler = available?.compiler as? KotlinCompilerDiagnosticsResult.Available
        val selectsTypeAlias = compiler?.typeAliasDefinition?.references != null
        val bridges = KotlinSavedJavaJvmStaticDefinitionService
        if (!selectsTypeAlias && available?.testMainClasses == null && compiler != null) {
            if (bridges.selectsCompanionBridge(compiler, cursor)) {
                bridges.references(context, cursor, toolchain, cancellation)?.let {
                    return Result(evidence, references = References.CompanionBridge(it))
                }
            }
            if (options.includeNamedFunction && bridges.selectsNamedFunction(compiler, cursor)) {
                val joined = bridges.kotlinNamedReferences(context, cursor, toolchain, cancellation)
                joined.namedFunction?.let { return Result(evidence, references = References.NamedFunction(it)) }
                joined.companionOrRefusal?.let { return Result(evidence, references = References.CompanionBridge(it)) }
            }
            if (KotlinDraftAssist.selectsJavaMethodCall(compiler, cursor)) {
                bridges.kotlinLocalJavaMethodReferences(context, cursor, toolchain, cancellation, options.includeDeclaration, limit)?.let {
                    return Result(evidence, references = References.LocalJava(it))
                }
            }
        }
        if (!testLocal && available != null && compiler != null) {
            val usages = MixedKotlinReferences.find(
                context, cursor, available, compiler, toolchain, cancellation, includeAliases = options.includeAliases,
                includeCallableReferences = options.includeCallableReferences, includeJavaMethodReferences = options.includeJavaMethodReferences,
            )
            if (usages != null) return Result(evidence, references = References.Usages(usages))
        }
        if (selectsTypeAlias) return Result(evidence)
        val javaReferences = available?.testLocalJavaNavigation
            ?: MixedKotlinReadService.kotlinUpstreamJavaMethodReferences(context, cursor, toolchain, cancellation, options.includeDeclaration, limit)
            ?: MixedKotlinReadService.savedLocalJavaMethodReferences(context, cursor, toolchain, cancellation, options.includeDeclaration, limit)
        if (javaReferences != null) return Result(evidence, references = References.DownstreamJava(javaReferences))
        val fallback = MixedKotlinReferences.findFromDownstreamKotlinCall(
            context, cursor, toolchain, cancellation, includeAliases = options.includeAliases,
            includeCallableReferences = options.includeCallableReferences, includeJavaMethodReferences = options.includeJavaMethodReferences,
        ) ?: return Result(evidence)
        return Result(fallback.first, references = References.Usages(fallback.second))
    }
}

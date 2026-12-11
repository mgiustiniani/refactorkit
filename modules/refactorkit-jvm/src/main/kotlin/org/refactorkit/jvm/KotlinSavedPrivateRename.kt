package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinCompilerCursorProbe
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

enum class KotlinSavedPublicJvmTargetKind(val protocolId: String) { FUNCTION("function"), TYPE("type"), PROPERTY("property") }

data class KotlinExtensionRenameBindings(val before: JdtJavaJvmIdentity, val after: JdtJavaJvmIdentity)

sealed interface KotlinSavedPrivateRenameResult {
    data class Ready(
        val plan: PatchPlan,
        val diagnosticsGate: DiagnosticsGate,
        val editedTokens: Int,
        val testJavaEvidence: MixedKotlinJavaEvidence?,
        val publicJvmTargetKind: KotlinSavedPublicJvmTargetKind? = null,
        val privatePropertyKind: KotlinPlainPropertyKind? = null,
        val provenReadWriteTokenCount: Int = 0,
        val provenCallableReferenceTokenCount: Int = 0,
        val standardLazyDelegate: Boolean = false,
        val provenNamedArgumentTokenCount: Int? = null,
        val jvmAccessorBindings: List<KotlinPublicJvmAccessorBinding> = emptyList(),
        val memberFunction: Boolean = false,
        val extensionBindings: KotlinExtensionRenameBindings? = null,
        val privateTypeAlias: Boolean = false,
    ) : KotlinSavedPrivateRenameResult
    data class Refused(val code: String, val message: String) : KotlinSavedPrivateRenameResult
}

/** Snapshot-bound managed rename of file-private Kotlin declarations and their lexical bindings. */
object KotlinSavedPrivateRename {
    const val PUBLIC_JVM_PROPERTY_CAPABILITY = "kotlinSavedPublicJvmPropertyCursorRename"
    const val PUBLIC_JVM_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPublicJvmPropertyRenameVerifiedApply"
    const val PUBLIC_JVM_TYPE_CAPABILITY = "kotlinSavedPublicJvmTypeCursorRename"
    const val PUBLIC_JVM_TYPE_APPLY_CAPABILITY = "kotlinSavedPublicJvmTypeRenameVerifiedApply"
    const val PUBLIC_JVM_PARAMETER_CAPABILITY = "kotlinSavedPublicJvmParameterCursorRename"
    const val PUBLIC_JVM_PARAMETER_APPLY_CAPABILITY = "kotlinSavedPublicJvmParameterRenameVerifiedApply"
    const val PUBLIC_JVM_CAPABILITY = "kotlinSavedPublicJvmFunctionCursorRename"
    const val PUBLIC_JVM_APPLY_CAPABILITY = "kotlinSavedPublicJvmFunctionRenameVerifiedApply"
    const val PUBLIC_JVM_MEMBER_FUNCTION_CAPABILITY = "kotlinSavedPublicJvmMemberFunctionCursorRename"
    const val PUBLIC_JVM_MEMBER_FUNCTION_APPLY_CAPABILITY = "kotlinSavedPublicJvmMemberFunctionRenameVerifiedApply"
    const val PUBLIC_JVM_EXTENSION_FUNCTION_CAPABILITY = "kotlinSavedPublicJvmExtensionFunctionCursorRename"
    const val PUBLIC_JVM_EXTENSION_FUNCTION_APPLY_CAPABILITY = "kotlinSavedPublicJvmExtensionFunctionRenameVerifiedApply"
    const val CAPABILITY = "kotlinSavedPrivateCursorRename"
    const val TEST_CAPABILITY = "kotlinSavedTestPrivateCursorRename"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestPrivateRenameVerifiedApply"
    const val LOCAL_VARIABLE_CAPABILITY = "kotlinSavedLocalVariableCursorRename"
    const val PARAMETER_CAPABILITY = "kotlinSavedParameterCursorRename"
    const val MEMBER_PARAMETER_CAPABILITY = "kotlinSavedPrivateMemberParameterCursorRename"
    const val TEST_MEMBER_PARAMETER_CAPABILITY = "kotlinSavedTestPrivateMemberParameterCursorRename"
    const val EXTENSION_PARAMETER_CAPABILITY = "kotlinSavedPrivateExtensionParameterCursorRename"
    const val TEST_EXTENSION_PARAMETER_CAPABILITY = "kotlinSavedTestPrivateExtensionParameterCursorRename"
    const val CONSTRUCTOR_PARAMETER_CAPABILITY = "kotlinSavedPrivateConstructorParameterCursorRename"
    const val TEST_CONSTRUCTOR_PARAMETER_CAPABILITY = "kotlinSavedTestPrivateConstructorParameterCursorRename"
    const val SUSPEND_PARAMETER_CAPABILITY = "kotlinSavedPrivateSuspendParameterCursorRename"
    const val TEST_SUSPEND_PARAMETER_CAPABILITY = "kotlinSavedTestPrivateSuspendParameterCursorRename"
    const val FIXED_JVM_PARAMETER_CAPABILITY = "kotlinSavedPrivateJvmNameParameterCursorRename"
    const val TEST_FIXED_JVM_PARAMETER_CAPABILITY = "kotlinSavedTestPrivateJvmNameParameterCursorRename"
    const val TEST_PARAMETER_CAPABILITY = "kotlinSavedTestParameterCursorRename"
    const val TEST_LOCAL_VARIABLE_CAPABILITY = "kotlinSavedTestLocalVariableCursorRename"
    const val PROPERTY_CAPABILITY = "kotlinSavedPrivateTopLevelPropertyCursorRename"
    const val TEST_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateTopLevelPropertyCursorRename"
    const val READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedPrivateTopLevelReadWritePropertyCursorRename"
    const val TEST_READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateTopLevelReadWritePropertyCursorRename"
    const val LAZY_PROPERTY_CAPABILITY = "kotlinSavedPrivateStandardLazyPropertyRename"
    const val TEST_LAZY_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateStandardLazyPropertyRename"
    const val LAZY_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateStandardLazyPropertyRenameVerifiedApply"
    const val TEST_LAZY_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateStandardLazyPropertyRenameVerifiedApply"
    const val CALLABLE_PROPERTY_CAPABILITY = "kotlinSavedPrivatePropertyCallableReferenceRename"
    const val TEST_CALLABLE_PROPERTY_CAPABILITY = "kotlinSavedTestPrivatePropertyCallableReferenceRename"
    const val CALLABLE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivatePropertyCallableReferenceRenameVerifiedApply"
    const val TEST_CALLABLE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivatePropertyCallableReferenceRenameVerifiedApply"
    const val MEMBER_PROPERTY_CAPABILITY = "kotlinSavedPrivateMemberPropertyCursorRename"
    const val TEST_MEMBER_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateMemberPropertyCursorRename"
    const val READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateTopLevelReadWritePropertyRenameVerifiedApply"
    const val TEST_READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateTopLevelReadWritePropertyRenameVerifiedApply"
    const val MEMBER_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateMemberPropertyRenameVerifiedApply"
    const val TEST_MEMBER_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateMemberPropertyRenameVerifiedApply"
    const val MEMBER_READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedPrivateMemberReadWritePropertyCursorRename"
    const val MEMBER_READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateMemberReadWritePropertyRenameVerifiedApply"
    const val TEST_MEMBER_READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateMemberReadWritePropertyCursorRename"
    const val TEST_MEMBER_READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateMemberReadWritePropertyRenameVerifiedApply"
    const val CONSTRUCTOR_PROPERTY_CAPABILITY = "kotlinSavedPrivateConstructorPropertyCursorRename"
    const val CONSTRUCTOR_READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedPrivateConstructorReadWritePropertyCursorRename"
    const val CONSTRUCTOR_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateConstructorPropertyRenameVerifiedApply"
    const val CONSTRUCTOR_READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateConstructorReadWritePropertyRenameVerifiedApply"
    const val TEST_CONSTRUCTOR_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateConstructorPropertyCursorRename"
    const val TEST_CONSTRUCTOR_READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateConstructorReadWritePropertyCursorRename"
    const val TEST_CONSTRUCTOR_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateConstructorPropertyRenameVerifiedApply"
    const val TEST_CONSTRUCTOR_READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateConstructorReadWritePropertyRenameVerifiedApply"
    const val MEMBER_FUNCTION_CAPABILITY = "kotlinSavedPrivateMemberFunctionCursorRename"
    const val MEMBER_FUNCTION_APPLY_CAPABILITY = "kotlinSavedPrivateMemberFunctionRenameVerifiedApply"
    const val TEST_MEMBER_FUNCTION_CAPABILITY = "kotlinSavedTestPrivateMemberFunctionCursorRename"
    const val TEST_MEMBER_FUNCTION_APPLY_CAPABILITY = "kotlinSavedTestPrivateMemberFunctionRenameVerifiedApply"
    const val EXTENSION_FUNCTION_CAPABILITY = "kotlinSavedPrivateExtensionFunctionCursorRename"
    const val EXTENSION_FUNCTION_APPLY_CAPABILITY = "kotlinSavedPrivateExtensionFunctionRenameVerifiedApply"
    const val TEST_EXTENSION_FUNCTION_CAPABILITY = "kotlinSavedTestPrivateExtensionFunctionCursorRename"
    const val TEST_EXTENSION_FUNCTION_APPLY_CAPABILITY = "kotlinSavedTestPrivateExtensionFunctionRenameVerifiedApply"
    const val TYPE_ALIAS_CAPABILITY = "kotlinSavedPrivateTypeAliasCursorRename"
    const val TEST_TYPE_ALIAS_CAPABILITY = "kotlinSavedTestPrivateTypeAliasCursorRename"
    const val TYPE_ALIAS_APPLY_CAPABILITY = "kotlinSavedPrivateTypeAliasRenameVerifiedApply"
    const val TEST_TYPE_ALIAS_APPLY_CAPABILITY = "kotlinSavedTestPrivateTypeAliasRenameVerifiedApply"
    const val REBIND_CAPABILITY = "kotlinSavedPrivateRenameLeaseRebind"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedPrivateRenameToolchain"
    private const val GATE = "kotlin-saved-private-function-rename-v1"
    private const val OPERATION = "renameSymbol"
    private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
    private val typeAliasHeader = Regex("""\btypealias(?:\s|/\*(?:[^*]|\*(?!/))*\*/)+([A-Za-z_][A-Za-z0-9_]{0,127})\b""")
    private val cursorIdentifier = Regex("""[\p{L}_][\p{L}\p{M}\p{N}_]*""")
    private val plainPrivateHeader = Regex("""private\s+fun\s+""")
    private val privateSuspendHeader = Regex("""(?:private\s+suspend|suspend\s+private)\s+fun\s+(?:/\*(?:[^*]|\*(?!/))*\*/\s*)*""")
    private val jvmNamedHeader = Regex(
        """@(?:kotlin\.jvm\.)?JvmName\s*\(\s*"([A-Za-z_][A-Za-z0-9_]{0,127})"\s*\)\s+""" +
            """(?:(?:private|public|suspend)\s+)*fun\s+(?:/\*(?:[^*]|\*(?!/))*\*/\s*)*""",
    )
    private val privateSuspendExtensionHeader =
        Regex("""(?:private\s+suspend|suspend\s+private)\s+fun\s+(?:kotlin\.)?(String|Int)\s*\.\s*""")
    private val publicExtensionHeader = Regex("""(?:public\s+)?fun\s+(?:kotlin\.)?(String|Int)\s*\.\s*""")
    private val privateExtensionHeader = Regex("""private\s+fun\s+(?:kotlin\.)?(String|Int)\s*\.\s*""")
    private val extensionParameters = Regex("""\s*\(\s*(?:([A-Za-z_][A-Za-z_0-9]*)\s*:\s*(?:kotlin\.)?Int\s*)?\)""")
    private val plainPrivateMemberHeader = Regex("""private\s+fun\s+(?:/\*(?:[^*]|\*(?!/))*\*/\s*)*""")
    private val plainClassHeader = Regex("""(?:(?:public|internal|private)\s+)?class\s+""")
    private val innerClassHeader = Regex("""(?:(?:public|internal|private)\s+inner|inner(?:\s+(?:public|internal|private))?)\s+class\s+""")
    private val plainCompanionHeader = Regex("""companion\s+(?:object\s+)?""")
    private val plainObjectHeader = Regex("""(?:(?:public|internal|private)\s+)?object\s+""")
    private val fileAnnotation = Regex("""@\s*file\s*:""")
    private val directCall = Regex("""\s*\(""")
    private val singleIntParameterEnd = Regex("""\s*:\s*(?:kotlin\.)?Int\s*,?\s*\)""")
    private val firstArgument = Regex("""\s*\(\s*""")
    private val namedArgumentSeparator = Regex("""\s*=(?!=)""")
    private val keywords = setOf(
        "_", "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface",
        "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias",
        "typeof", "val", "var", "when", "while",
    )

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        newName: String,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        acceptExternalConsumerRisk: Boolean = false,
        includePropertyCallableReferences: Boolean = false,
        includeStandardLazyProperty: Boolean = false,
    ): KotlinSavedPrivateRenameResult {
        val before = context.snapshot
        val text = kotlinSource(before, path) ?: return unsupported()
        val line = text.splitToSequence('\n').drop(cursor.line).firstOrNull()?.removeSuffix("\r") ?: return unsupported()
        if (cursor.character >= line.length) return unsupported()
        if (!identifier.matches(newName) || newName in keywords) return refused(
            "kotlin.renameTargetInvalid", "Choose a non-keyword Kotlin identifier",
        )
        val cursorName = cursorIdentifier.findAll(line).firstOrNull { cursor.character in it.range }?.value
        if (cursorName != null && typeAliasHeader.findAll(text).any { it.groupValues[1] == cursorName }) {
            val selection = SourceLocation(path, SourceRange(cursor, cursor))
            val alias = compileTypeAlias(context, before, selection, toolchain, cancellation)
            if (alias?.compiler?.typeAliasDefinition != null) {
                return previewTypeAlias(context, selection, newName, alias, toolchain, cancellation)
            }
        }
        fun renameDependencyReference(): KotlinSavedPrivateRenameResult? {
            val reference = SourceLocation(path, SourceRange(cursor, cursor))
            val function = KotlinDownstreamPublicTypeRename.functionAtCall(context, reference, toolchain, cancellation)
            if (function != null) return KotlinSavedPublicJvmRename.preview(
                context, function.symbol, function.declaration, newName, acceptExternalConsumerRisk, toolchain, cancellation,
                downstreamFunction = function,
            )
            val selected = KotlinDownstreamPublicTypeRename.typeOrPropertyAtReference(context, reference, toolchain, cancellation)
                ?: return null
            return KotlinSavedPublicJvmRename.preview(
                context, selected.symbol, selected.declaration, newName, acceptExternalConsumerRisk, toolchain, cancellation,
                consumerReference = reference, consumerPropertyAccess = selected.access,
            )
        }
        val catalogue = compile(context, before, path, toolchain, cancellation,
            allowDelegatedSources = true, allowCallableAliasFallback = true)
            ?: return renameDependencyReference() ?: unavailable()
        val testScope = catalogue.testScope
        val indexed = selectedSymbol(catalogue.compiler, path, cursor,
            allowPublicConstructor = testScope == null)
        if (catalogue.functionAliasAnalysis && indexed?.kind !in setOf(Symbol.Kind.FUNCTION, Symbol.Kind.PARAMETER)) {
            return unavailable()
        }
        val needsCallablePropertyAnalysis = !catalogue.propertyNavigation && includePropertyCallableReferences && "::" in text &&
            (indexed == null || indexed.kind == Symbol.Kind.PROPERTY &&
                catalogue.compiler.declarations[indexed.id]?.visibility == KotlinDeclarationVisibility.PRIVATE)
        val propertyCompilation = if (needsCallablePropertyAnalysis) {
            compile(context, before, path, toolchain, cancellation, propertyNavigation = true)
                ?.takeIf { it.testScope == testScope }
        } else null
        val propertySelection = propertyCompilation?.compiler?.let { analysis ->
            selectedSymbol(analysis, path, cursor)?.takeIf {
                it.kind == Symbol.Kind.PROPERTY && (indexed == null || indexed.id == it.id) &&
                    analysis.declarations[it.id]?.visibility == KotlinDeclarationVisibility.PRIVATE
            }
        }
        val propertyNavigation = catalogue.propertyNavigation || propertySelection != null
        val captureLocalVariables = indexed == null && propertySelection == null
        val preimage = when {
            propertySelection != null -> checkNotNull(propertyCompilation)
            captureLocalVariables -> compile(context, before, path, toolchain, cancellation,
                captureLocalVariables = true, propertyNavigation = propertyNavigation)
                ?: return renameDependencyReference() ?: unavailable()
            else -> catalogue
        }
        val compiler = preimage.compiler
        val selection = propertySelection ?: indexed ?: selectedSymbol(compiler, path, cursor)
        val mainClass = selection?.kind == Symbol.Kind.CLASS && testScope == null
        if (selection == null || (!mainClass && selection.kind !in setOf(
                Symbol.Kind.FUNCTION, Symbol.Kind.PARAMETER, Symbol.Kind.VARIABLE, Symbol.Kind.PROPERTY,
            ))
        ) {
            return if (testScope == null) renameDependencyReference() ?: unsupported() else refused(
                "kotlin.renameTestTargetUnsupported",
                "Select a supported private function or property, a value parameter, a simple local val or var, or a proven reference in saved Kotlin TEST",
            )
        }
        val evidence = compiler.declarations[selection.id] ?: return unavailable()
        val publicJvmTarget = when (selection.kind) {
            Symbol.Kind.CLASS -> evidence.isTopLevelDeclaration
            Symbol.Kind.FUNCTION -> true
            Symbol.Kind.PROPERTY -> evidence.isTopLevelDeclaration
            else -> false
        }
        if (testScope == null && publicJvmTarget && evidence.visibility == KotlinDeclarationVisibility.PUBLIC) {
            return KotlinSavedPublicJvmRename.preview(
                context, selection, evidence, newName, acceptExternalConsumerRisk, toolchain, cancellation,
                propertyNavigation = catalogue.propertyNavigation,
            )
        }
        if (catalogue.propertyNavigation && evidence.visibility != KotlinDeclarationVisibility.PRIVATE) return unavailable()
        if (evidence.isDelegatedProperty && !includeStandardLazyProperty) return unavailable()
        if (selection.kind == Symbol.Kind.CLASS) return unsupported()
        val parameterOwner = if (selection.kind == Symbol.Kind.PARAMETER) {
            declaringCallable(compiler, selection, evidence) ?: return unsupported()
        } else null
        if (catalogue.functionAliasAnalysis && selection.kind == Symbol.Kind.PARAMETER &&
            parameterOwner?.kind != Symbol.Kind.FUNCTION
        ) return unavailable()
        val publicConstructor = parameterOwner?.kind == Symbol.Kind.CONSTRUCTOR &&
            constructorParameterClass(compiler, selection, evidence, KotlinDeclarationVisibility.PUBLIC) != null
        if (testScope == null && evidence.visibility == KotlinDeclarationVisibility.PUBLIC &&
            parameterOwner != null && (parameterOwner.kind == Symbol.Kind.FUNCTION || publicConstructor)
        ) {
            val ownerEvidence = compiler.declarations[parameterOwner.id] ?: return unavailable()
            return KotlinSavedPublicJvmRename.previewParameter(
                context, selection, parameterOwner, ownerEvidence, newName, acceptExternalConsumerRisk, toolchain, cancellation,
            )
        }
        val constructorParameter = parameterOwner?.kind == Symbol.Kind.CONSTRUCTOR
        if (constructorParameter && !plainConstructorParameter(compiler, selection, evidence)) return unsupported()
        if (evidence.visibility != KotlinDeclarationVisibility.PRIVATE && !constructorParameter) return refused(
            "kotlin.renameVisibilityUnsupported", "Saved-cursor rename requires a file-private Kotlin declaration or a supported lexical binding",
        )
        if (selection.location.path != path || before.owningBuildSourceRoots(path).any { it.generated }) return unsupported()
        val standardLazyDelegate = includeStandardLazyProperty && evidence.hasStandardLazyDelegate
        val propertyKind = if (selection.kind == Symbol.Kind.PROPERTY) {
            val supportedKind = if (standardLazyDelegate) {
                if (evidence.isTopLevelDeclaration) KotlinPlainPropertyKind.TOP_LEVEL else KotlinPlainPropertyKind.MEMBER
            } else evidence.plainPropertyKind
            supportedKind?.takeIf { evidence.jvmName == selection.name &&
                !fileAnnotation.containsMatchIn(text) } ?: return refused(
                "kotlin.renamePropertyUnsupported", "Select a supported private Kotlin property with implicit accessors or a verified standard lazy delegate",
            )
        } else null
        val scopedParameterOwner = parameterOwner?.takeIf { owner ->
            compiler.declarations[owner.id]?.let {
                !it.isTopLevelFunction || it.hasExtensionReceiver || it.isSuspendFunction || it.hasJvmNameEffect ||
                    fixedJvmNameFunction(owner, it, text, KotlinDeclarationVisibility.PRIVATE)
            } == true
        }
        fun plainScopedParameterOwner(
            analysis: KotlinCompilerDiagnosticsResult.Available, function: Symbol,
            declaration: KotlinCompilerDeclarationEvidence, source: String,
        ) = when {
            function.kind == Symbol.Kind.CONSTRUCTOR -> true
            !declaration.isTopLevelFunction -> plainMemberFunction(analysis, function, declaration, source)
            declaration.hasExtensionReceiver -> plainExtensionFunction(function, declaration, source)
            fixedJvmNameFunction(function, declaration, source, KotlinDeclarationVisibility.PRIVATE) -> true
            else -> plainSuspendFunction(function, declaration, source)
        }

        fun scopedParameterEvidenceMatches(
            analysis: KotlinCompilerDiagnosticsResult.Available, parameter: Symbol, source: String,
        ): Boolean {
            val expected = scopedParameterOwner ?: return true
            val parameterEvidence = analysis.declarations[parameter.id] ?: return false
            if (parameterEvidence.jvmDescriptor != evidence.jvmDescriptor) return false
            val owner = declaringCallable(analysis, parameter, parameterEvidence) ?: return false
            val ownerEvidence = analysis.declarations[owner.id] ?: return false
            val references = analysis.callableReferences ?: return false
            val constructorClass = if (constructorParameter) {
                if (!plainConstructorParameter(analysis, parameter, parameterEvidence)) return false
                constructorParameterClass(analysis, parameter, parameterEvidence)?.id ?: return false
            } else null
            return owner.id == expected.id && plainScopedParameterOwner(analysis, owner, ownerEvidence, source) &&
                references.none {
                    it.targetId == owner.id || (constructorClass != null && it.targetId == constructorClass) ||
                        (it.targetId == null && it.location.path == path)
                }
        }
        val memberFunction = selection.kind == Symbol.Kind.FUNCTION && !evidence.isTopLevelFunction
        val extensionFunction = selection.kind == Symbol.Kind.FUNCTION && evidence.isTopLevelFunction && evidence.hasExtensionReceiver
        val suspendFunction = selection.kind == Symbol.Kind.FUNCTION && evidence.isTopLevelFunction &&
            evidence.isSuspendFunction && !evidence.hasExtensionReceiver
        val fixedJvmFunction = selection.kind == Symbol.Kind.FUNCTION && fixedJvmNameFunction(selection, evidence, text, KotlinDeclarationVisibility.PRIVATE)
        val scopedFunction = memberFunction || extensionFunction || suspendFunction || fixedJvmFunction
        fun supportedScopedFunction(
            analysis: KotlinCompilerDiagnosticsResult.Available, function: Symbol,
            declaration: KotlinCompilerDeclarationEvidence, source: String,
        ): Boolean = when {
            fixedJvmFunction -> fixedJvmNameFunction(function, declaration, source, KotlinDeclarationVisibility.PRIVATE) &&
                declaration.jvmOwner == evidence.jvmOwner && declaration.jvmName == evidence.jvmName &&
                declaration.jvmDescriptor == evidence.jvmDescriptor
            memberFunction -> plainMemberFunction(analysis, function, declaration, source)
            extensionFunction -> plainExtensionFunction(function, declaration, source)
            else -> plainSuspendFunction(function, declaration, source)
        }
        if (selection.kind != Symbol.Kind.VARIABLE && propertyKind == null) {
            val function = parameterOwner ?: selection
            val functionEvidence = compiler.declarations[function.id] ?: return unavailable()
            val plain = when {
                scopedParameterOwner != null -> plainScopedParameterOwner(compiler, function, functionEvidence, text)
                scopedFunction -> supportedScopedFunction(compiler, function, functionEvidence, text)
                else -> plainFunction(function, functionEvidence, text)
            }
            if (!plain) return unsupported()
            if (!scopedParameterEvidenceMatches(compiler, selection, text)) return incomplete()
            if (parameterOwner != null && scopedParameterOwner == null) {
                val callableReference = Regex("::\\s*${Regex.escape(function.name)}\\b")
                val functionToken = token(function.name)
                if (before.trackedFiles.any { source ->
                    if (isKotlinSource(source.languageId, source.path)) callableReference.containsMatchIn(source.content)
                    else functionToken.containsMatchIn(source.content)
                }) return incomplete()
            }
        }
        val bindingPath = path.takeIf { testScope != null || propertyKind != null || scopedFunction || scopedParameterOwner != null }
        fun collectBindings(
            snapshot: ProjectSnapshot,
            analysis: KotlinCompilerDiagnosticsResult.Available,
            name: String,
            parameter: Pair<SymbolId, SymbolId>?,
        ) = bindings(snapshot, analysis, name, bindingPath, parameter, includeCallableReferences = scopedFunction)
        val oldName = selection.name
        if (oldName == newName) return refused("kotlin.renameNoChange", "Kotlin rename target is unchanged")
        val newToken = token(newName)
        val oldToken = token(oldName)
        val nameCollision = if (bindingPath != null) newToken.containsMatchIn(text)
        else before.trackedFiles.any { newToken.containsMatchIn(it.content) }
        if (nameCollision) return refused("kotlin.renameConflict", "The new Kotlin name already occurs in an input of the rename scope")
        if (before.trackedFiles.any { !isKotlinSource(it.languageId, it.path) && oldToken.containsMatchIn(it.content) }) {
            return refused("kotlin.renameCrossLanguageIncomplete", "A tracked input outside Kotlin contains a potential consumer")
        }
        val constructorProperty = if (propertyKind.isConstructorProperty()) {
            constructorProperty(compiler, selection, text) ?: return incomplete()
        } else null
        val originalPair = constructorProperty?.parameterId?.let { it to selection.id }
        val oldBindings = collectBindings(before, compiler, oldName, originalPair) ?: return incomplete()
        val locations = oldBindings.filterValues { it == setOf(selection.id) }.keys
        val usages = locations - selection.location
        if (selection.location !in locations || usages.any { it.path != path } ||
            (selection.kind == Symbol.Kind.FUNCTION && usages.any { !isDirectCall(it, path, text) })
        ) return incomplete()

        fun scopedFunctionEvidenceMatches(
            analysis: KotlinCompilerDiagnosticsResult.Available,
            target: Symbol,
            source: String,
            expectedUses: Set<SourceLocation>,
        ): Boolean {
            if (!scopedFunction) return true
            val declaration = analysis.declarations[target.id] ?: return false
            if (!supportedScopedFunction(analysis, target, declaration, source)) return false
            val references = analysis.callableReferences ?: return false
            if (references.any { it.targetId == target.id || (it.targetId == null && it.location.path == path) }) return false
            return analysis.usages.filter { it.targetId == target.id }.map { it.location }.toSet() == expectedUses
        }
        if (!scopedFunctionEvidenceMatches(compiler, selection, text, usages)) return incomplete()

        val propertyAccesses = propertyKind?.let { kind ->
            propertyAccessesForRename(compiler, selection.id, kind, includePropertyCallableReferences && propertyNavigation, standardLazyDelegate)
                ?.takeIf { it.keys + constructorProperty?.namedArguments.orEmpty() == usages } ?: return incomplete()
        }
        val sorted = locations.sortedBy { it.range.start }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, sorted.map { TextEdit(it.range, newName) })))
        val staged = WorkspaceEditSimulator.apply(before, edit)
        val stagedText = checkNotNull(kotlinSource(staged, path))
        val edits = sorted.map { TextEdits.offsetOf(text, it.range.start) }
        fun moved(location: SourceLocation, length: Int): SourceLocation {
            if (location.path != path) return location
            val offset = TextEdits.offsetOf(text, location.range.start)
            val index = edits.binarySearch(offset)
            val preceding = if (index >= 0) index else -index - 1
            return SourceLocation(path, TextEdits.rangeForOffset(stagedText, offset + preceding * (newName.length - oldName.length), length))
        }

        val after = compile(context, staged, path, toolchain, cancellation, captureLocalVariables, propertyNavigation,
            functionAliasAnalysis = catalogue.functionAliasAnalysis)
            ?.takeIf { it.testScope == testScope }?.compiler ?: return unavailable()
        val renamedLocation = moved(selection.location, newName.length)
        val renamed = after.symbols?.symbols?.singleOrNull {
            it.kind == selection.kind && it.name == newName && it.location == renamedLocation
        } ?: return incomplete()
        val renamedEvidence = after.declarations[renamed.id] ?: return incomplete()
        val changesJvmName = (selection.kind == Symbol.Kind.FUNCTION && !fixedJvmFunction) || propertyKind != null
        val expectedJvmName = if (changesJvmName) newName else evidence.jvmName
        if (renamedEvidence.visibility != evidence.visibility || renamedEvidence.jvmName != expectedJvmName ||
            evidence.jvmOwner != renamedEvidence.jvmOwner || evidence.jvmDescriptor != renamedEvidence.jvmDescriptor ||
            evidence.plainPropertyKind != renamedEvidence.plainPropertyKind ||
            (!changesJvmName && renamed.id != selection.id)
        ) return incomplete()
        val expectedOld = oldBindings.filterKeys { it !in locations }.mapKeys { moved(it.key, oldName.length) }
        val expectedNew = sorted.associate { moved(it, newName.length) to setOf(renamed.id) }
        val stagedAccesses = propertyAccesses?.mapKeys { moved(it.key, newName.length) }
        val stagedConstructorProperty = constructorProperty?.let { proof ->
            proof.copy(
                calls = proof.calls.mapTo(mutableSetOf()) { moved(it, it.range.end.character - it.range.start.character) },
                namedArguments = proof.namedArguments.mapTo(mutableSetOf()) { moved(it, newName.length) },
            )
        }
        val stagedPair = stagedConstructorProperty?.parameterId?.let { it to renamed.id }
        fun propertyEvidenceMatches(
            compiler: KotlinCompilerDiagnosticsResult.Available,
            target: Symbol,
            source: String,
            accesses: Map<SourceLocation, KotlinCompilerPropertyAccess>?,
            constructorProof: ConstructorProperty?,
        ): Boolean = propertyKind == null ||
            (propertyAccessesForRename(compiler, target.id, propertyKind, includePropertyCallableReferences && propertyNavigation, standardLazyDelegate) == accesses &&
                (constructorProof == null || constructorProperty(compiler, target, source) == constructorProof))
        val stagedScopedUses = if (scopedFunction) usages.map { moved(it, newName.length) }.toSet() else emptySet()
        if (collectBindings(staged, after, oldName, stagedPair) != expectedOld ||
            collectBindings(staged, after, newName, stagedPair) != expectedNew ||
            !scopedFunctionEvidenceMatches(after, renamed, stagedText, stagedScopedUses) ||
            !scopedParameterEvidenceMatches(after, renamed, stagedText) ||
            !propertyEvidenceMatches(after, renamed, stagedText, stagedAccesses, stagedConstructorProperty)
        ) return incomplete()

        val editHash = WorkspaceEditIdentity.sha256(edit)
        val evidenceHash = sha256(listOfNotNull(
            context.view.contextHash, before.hash, staged.hash, selection.id.value, editHash, testScope?.mainClasspathHash,
        ))
        val lease = OperationAuthorityLease(
            kind = GATE, operation = OPERATION, snapshotHash = before.hash, evidenceHash = evidenceHash,
            workspaceEditSha256 = editHash, requiredClasspathEvidence = before.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
            ) + KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(before, preimage.hasCleanDiagnostics),
        )
        val gate = DiagnosticsGate.authoritative(GATE, AuthoritativeDiagnosticsProvider { candidate ->
            context.authority.requireCurrent()
            val replay = compile(context, candidate, path, toolchain, SemanticCancellationToken.NONE, captureLocalVariables, propertyNavigation,
                functionAliasAnalysis = catalogue.functionAliasAnalysis)
                ?.takeIf { it.testScope == testScope }?.compiler
            val proven = replay != null && when (candidate.hash) {
                before.hash -> collectBindings(candidate, replay, oldName, originalPair) == oldBindings &&
                    collectBindings(candidate, replay, newName, originalPair) == emptyMap<SourceLocation, Set<SymbolId>>() &&
                    scopedFunctionEvidenceMatches(replay, selection, text, usages) &&
                    scopedParameterEvidenceMatches(replay, selection, text) &&
                    propertyEvidenceMatches(replay, selection, text, propertyAccesses, constructorProperty)
                staged.hash -> collectBindings(candidate, replay, oldName, stagedPair) == expectedOld &&
                    collectBindings(candidate, replay, newName, stagedPair) == expectedNew &&
                    scopedFunctionEvidenceMatches(replay, renamed, stagedText, stagedScopedUses) &&
                    scopedParameterEvidenceMatches(replay, renamed, stagedText) &&
                    propertyEvidenceMatches(replay, renamed, stagedText, stagedAccesses, stagedConstructorProperty)
                else -> false
            }
            context.authority.requireCurrent()
            // Missing binding proof is an authority failure. It cannot be treated
            // as a baseline diagnostic that the same staged diagnostic may cancel.
            check(proven) { "kotlin.renameEvidenceChanged: Kotlin rename bindings no longer match the preview" }
            AuthoritativeDiagnosticsEvaluation(candidate, emptyList())
        })
        val extensionBindings = if (extensionFunction) KotlinExtensionRenameBindings(
            JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, evidence.jvmOwner, evidence.jvmName, evidence.jvmDescriptor),
            JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, renamedEvidence.jvmOwner, renamedEvidence.jvmName, renamedEvidence.jvmDescriptor),
        ) else null
        return KotlinSavedPrivateRenameResult.Ready(PatchPlan(
            operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = before.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Rename private Kotlin ${selection.kind.name.lowercase()} '$oldName' to '$newName' across ${sorted.size} proven tokens.",
            workspaceEdit = edit, affectedFiles = edit.affectedFiles(), riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST, authorityLease = lease,
        ), gate, sorted.size, testScope?.javaEvidence, privatePropertyKind = propertyKind,
            provenReadWriteTokenCount = propertyAccesses?.values?.count { it == KotlinCompilerPropertyAccess.READ_WRITE } ?: 0,
            provenCallableReferenceTokenCount = propertyAccesses?.values?.count { it == KotlinCompilerPropertyAccess.CALLABLE_REFERENCE } ?: 0,
            provenNamedArgumentTokenCount = constructorProperty?.namedArguments?.size,
            standardLazyDelegate = standardLazyDelegate,
            memberFunction = memberFunction,
            extensionBindings = extensionBindings,
        )
    }

    private fun compileTypeAlias(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        selection: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Compilation? = compile(
        context, snapshot, selection.path, toolchain, cancellation,
        cursorProbe = KotlinCompilerCursorProbe(selection, typeAliasReferences = true),
    )

    private fun previewTypeAlias(
        context: JavaBoundContext,
        selection: SourceLocation,
        newName: String,
        proof: Compilation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedPrivateRenameResult {
        val before = context.snapshot
        val alias = proof.compiler.typeAliasDefinition ?: return incomplete()
        val declaration = alias.location
        val path = declaration.path
        val oldName = alias.name
        if (!alias.filePrivate || path != selection.path || !identifier.matches(oldName)) return unsupported()
        if (newName == oldName) return refused("kotlin.renameNoChange", "Kotlin rename target is unchanged")
        val text = kotlinSource(before, path) ?: return unavailable()
        if (token(newName).containsMatchIn(text)) return refused(
            "kotlin.renameConflict", "The new Kotlin name already occurs in the declaring source file",
        )
        fun occurrences(source: String, name: String): Set<SourceLocation> = token(name).findAll(source)
            .map { SourceLocation(path, TextEdits.rangeForOffset(source, it.range.first, name.length)) }.toSet()
        val references = alias.references ?: return incomplete()
        val locations = references.toSet() + declaration
        // References queries are partial. Require a binding for every occurrence before editing.
        if (locations != occurrences(text, oldName)) return incomplete()
        val sorted = locations.sortedBy { it.range.start }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, sorted.map { TextEdit(it.range, newName) })))
        val staged = WorkspaceEditSimulator.apply(before, edit)
        val stagedText = checkNotNull(kotlinSource(staged, path))
        val moved = sorted.mapIndexed { index, location ->
            val start = TextEdits.offsetOf(text, location.range.start) + index * (newName.length - oldName.length)
            SourceLocation(path, TextEdits.rangeForOffset(stagedText, start, newName.length))
        }
        val renamed = moved[sorted.indexOf(declaration)]
        fun proves(
            candidate: ProjectSnapshot,
            target: SourceLocation,
            name: String,
            expected: Set<SourceLocation>,
            token: SemanticCancellationToken,
        ): Boolean {
            val current = compileTypeAlias(context, candidate, target, toolchain, token) ?: return false
            val selected = current.compiler.typeAliasDefinition ?: return false
            return current.testScope == proof.testScope && selected.name == name &&
                selected.filePrivate && selected.location == target &&
                selected.references?.toSet() == expected - target
        }
        val stagedLocations = moved.toSet()
        if (stagedLocations != occurrences(stagedText, newName) ||
            !proves(staged, renamed, newName, stagedLocations, cancellation)
        ) return incomplete()

        val editHash = WorkspaceEditIdentity.sha256(edit)
        val evidenceHash = sha256(listOfNotNull(
            context.view.contextHash, before.hash, staged.hash, path.toString(), declaration.range.toString(),
            editHash, proof.testScope?.mainClasspathHash,
        ))
        val lease = OperationAuthorityLease(
            kind = GATE, operation = OPERATION, snapshotHash = before.hash, evidenceHash = evidenceHash,
            workspaceEditSha256 = editHash, requiredClasspathEvidence = before.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
            ) + KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(before, proof.hasCleanDiagnostics),
        )
        val gate = DiagnosticsGate.authoritative(GATE, AuthoritativeDiagnosticsProvider { candidate ->
            context.authority.requireCurrent()
            val proven = when (candidate.hash) {
                before.hash -> proves(candidate, declaration, oldName, locations, SemanticCancellationToken.NONE)
                staged.hash -> proves(candidate, renamed, newName, stagedLocations, SemanticCancellationToken.NONE)
                else -> false
            }
            context.authority.requireCurrent()
            check(proven) { "kotlin.renameEvidenceChanged: Kotlin type alias bindings no longer match the preview" }
            AuthoritativeDiagnosticsEvaluation(candidate, emptyList())
        })
        return KotlinSavedPrivateRenameResult.Ready(PatchPlan(
            operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = before.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Rename private Kotlin type alias '$oldName' to '$newName'.",
            workspaceEdit = edit, affectedFiles = edit.affectedFiles(), riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST, authorityLease = lease,
        ), gate, sorted.size, proof.testScope?.javaEvidence, privateTypeAlias = true)
    }

    private data class TestScope(val javaEvidence: MixedKotlinJavaEvidence, val mainClasspathHash: String)
    private data class Compilation(
        val compiler: KotlinCompilerDiagnosticsResult.Available,
        val testScope: TestScope?,
        val propertyNavigation: Boolean,
        val functionAliasAnalysis: Boolean,
        val hasCleanDiagnostics: Boolean,
    )

    private fun compile(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureLocalVariables: Boolean = false,
        propertyNavigation: Boolean = false,
        allowDelegatedSources: Boolean = false,
        allowCallableAliasFallback: Boolean = false,
        functionAliasAnalysis: Boolean = false,
        cursorProbe: KotlinCompilerCursorProbe? = null,
    ): Compilation? {
        if (snapshot.workspace != context.snapshot.workspace || snapshot.buildModels != context.snapshot.buildModels ||
            snapshot.classpathEvidence != context.snapshot.classpathEvidence
        ) return null
        // The compiler's argument mapping also reports labels on explicit this(...) delegation.
        val hasSecondaryConstructor = kotlinSource(snapshot, path)?.let { token("constructor").containsMatchIn(it) } == true
        val result = MixedKotlinReadService.analyzeDraft(context, snapshot, path, toolchain, cancellation,
            captureLocalVariables, testEditorDocuments = setOf(path), propertyNavigation = propertyNavigation,
            captureInitializerExpressions = hasSecondaryConstructor, allowFunctionTypeAliases = functionAliasAnalysis,
            cursorProbe = cursorProbe,
        ) as? MixedKotlinReadResult.Available ?: return null
        val compiler = result.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return null
        if (compiler.attestation.process == null || compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return null
        if (allowDelegatedSources && !propertyNavigation && compiler.symbolFailure?.code == "kotlin.symbolDelegatedPropertyUnsupported") {
            return compile(context, snapshot, path, toolchain, cancellation, captureLocalVariables, propertyNavigation = true,
                allowCallableAliasFallback = allowCallableAliasFallback, functionAliasAnalysis = functionAliasAnalysis)
        }
        if (allowCallableAliasFallback && !functionAliasAnalysis &&
            compiler.symbolFailure?.code == "kotlin.usageTypeAliasUnsupported"
        ) {
            return compile(context, snapshot, path, toolchain, cancellation, captureLocalVariables, propertyNavigation,
                allowDelegatedSources = allowDelegatedSources, functionAliasAnalysis = true)
        }
        if (compiler.symbols == null || compiler.symbolFailure != null) return null
        val testScope = if (result.testMainClasses == null) null else {
            val classpath = compiler.attestation.ephemeralClasspathHash.takeIf(String::isNotBlank) ?: return null
            TestScope(result.javaEvidence, classpath)
        }
        val verifiedJava = testScope != null || result.javaEvidence == MixedKotlinJavaEvidence.NO_JAVA_SOURCES ||
            result.javaOutputHash != null
        return Compilation(compiler, testScope, propertyNavigation, functionAliasAnalysis,
            hasCleanDiagnostics = verifiedJava && compiler.diagnostics.isEmpty())
    }

    private fun selectedSymbol(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        point: SourcePosition,
        allowPublicConstructor: Boolean = false,
    ): Symbol? {
        fun matches(location: SourceLocation) = location.path == path && point >= location.range.start && point < location.range.end
        val symbols = compiler.symbols?.symbols.orEmpty()
        val byId = symbols.associateBy { it.id }
        fun usageTarget(id: SymbolId): SymbolId {
            val constructor = byId[id]?.takeIf { allowPublicConstructor && it.kind == Symbol.Kind.CONSTRUCTOR } ?: return id
            val evidence = compiler.declarations[id]?.takeIf {
                it.visibility == KotlinDeclarationVisibility.PUBLIC && it.jvmName == "<init>" && it.jvmDescriptor in setOf("()V", "(I)V")
            } ?: return id
            return symbols.singleOrNull { candidate ->
                val type = compiler.declarations[candidate.id]
                candidate.kind == Symbol.Kind.CLASS && candidate.location.path == constructor.location.path &&
                    type?.visibility == KotlinDeclarationVisibility.PUBLIC && type.isTopLevelDeclaration && type.jvmIdentity == evidence.jvmOwner
            }?.id ?: id
        }
        val matches = symbols.filter { matches(it.location) }.map { it.id } +
            compiler.usages.filter { matches(it.location) }.map { usageTarget(it.targetId) }
        return matches.map { id ->
            val parameter = byId[id]?.takeIf { it.kind == Symbol.Kind.PARAMETER } ?: return@map id
            symbols.singleOrNull { isConstructorPropertyParameterPair(compiler, it, parameter) }?.id ?: id
        }.distinct().singleOrNull()?.let(byId::get)
    }

    private fun isConstructorPropertyParameterPair(
        compiler: KotlinCompilerDiagnosticsResult.Available, property: Symbol, parameter: Symbol,
    ): Boolean {
        if (property.kind != Symbol.Kind.PROPERTY || parameter.kind != Symbol.Kind.PARAMETER ||
            property.name != parameter.name || property.location != parameter.location
        ) return false
        val propertyEvidence = compiler.declarations[property.id] ?: return false
        val parameterEvidence = compiler.declarations[parameter.id] ?: return false
        return propertyEvidence.plainPropertyKind.isConstructorProperty() && propertyEvidence.jvmName == property.name &&
            parameterEvidence.jvmName == "<init>" && parameterEvidence.jvmOwner == propertyEvidence.jvmOwner
    }

    private fun KotlinPlainPropertyKind?.isConstructorProperty(): Boolean =
        this == KotlinPlainPropertyKind.CONSTRUCTOR || this == KotlinPlainPropertyKind.MUTABLE_CONSTRUCTOR

    private data class ConstructorProperty(
        val parameterId: SymbolId,
        val calls: Set<SourceLocation>,
        val namedArguments: Set<SourceLocation>,
    )

    private fun constructorProperty(
        compiler: KotlinCompilerDiagnosticsResult.Available, property: Symbol, text: String,
    ): ConstructorProperty? {
        val evidence = compiler.declarations[property.id] ?: return null
        if (!evidence.plainPropertyKind.isConstructorProperty() || evidence.visibility != KotlinDeclarationVisibility.PRIVATE ||
            evidence.jvmDescriptor != "I"
        ) return null
        val symbols = compiler.symbols?.symbols.orEmpty()
        val owner = symbols.singleOrNull {
            it.kind == Symbol.Kind.CLASS && compiler.declarations[it.id]?.jvmIdentity == evidence.jvmOwner
        } ?: return null
        val ownerEvidence = compiler.declarations[owner.id] ?: return null
        val ownerStart = ownerEvidence.declarationRange?.start ?: return null
        val path = property.location.path
        if (owner.location.path != path || !ownerEvidence.isTopLevelDeclaration ||
            ownerEvidence.visibility != KotlinDeclarationVisibility.PRIVATE || ownerEvidence.isDataClass ||
            ownerEvidence.isValueClass || ownerEvidence.isSealedClass
        ) return null
        val sameOwner = symbols.filter {
            it.location.path == path && compiler.declarations[it.id]?.jvmOwner == evidence.jvmOwner
        }
        val primary = sameOwner.singleOrNull { it.kind == Symbol.Kind.CONSTRUCTOR } ?: return null
        if (compiler.declarations[primary.id]?.jvmDescriptor != "(I)V") return null
        val header = text.substring(TextEdits.offsetOf(text, ownerStart), TextEdits.offsetOf(text, primary.location.range.start))
        if (!Regex("""private\s+class\s+${Regex.escape(owner.name)}\s*""").matches(header) ||
            !singleIntParameterEnd.matchesAt(text, TextEdits.offsetOf(text, property.location.range.end))
        ) return null
        val parameter = sameOwner.singleOrNull {
            it.kind == Symbol.Kind.PARAMETER && compiler.declarations[it.id]?.jvmName == "<init>"
        } ?: return null
        if (parameter.name != property.name || parameter.location != property.location ||
            compiler.declarations[parameter.id]?.jvmDescriptor != "(I)V@0"
        ) return null

        val callableReferences = compiler.callableReferences ?: return null
        if (callableReferences.any { it.targetId == primary.id || it.targetId == owner.id || it.targetId == parameter.id } ||
            Regex("""::\s*${Regex.escape(owner.name)}""").containsMatchIn(text)
        ) return null
        val calls = compiler.usages.filter { it.targetId == primary.id }.map { it.location }
        if (calls.any { !isDirectCall(it, path, text) }) return null
        val callEnds = calls.map { TextEdits.offsetOf(text, it.range.end) }.sorted()
        val labels = compiler.usages.filter { it.targetId == parameter.id }.map { it.location }
        for (label in labels) {
            if (label.path != path) return null
            val start = TextEdits.offsetOf(text, label.range.start)
            val end = TextEdits.offsetOf(text, label.range.end)
            val callEnd = callEnds.lastOrNull { it <= start } ?: return null
            if (!firstArgument.matches(text.substring(callEnd, start)) || !namedArgumentSeparator.matchesAt(text, end)) return null
        }
        if (labels.toSet().size != labels.size) return null
        return ConstructorProperty(parameter.id, calls.toSet(), labels.toSet())
    }

    private fun propertyAccessesForRename(
        compiler: KotlinCompilerDiagnosticsResult.Available, id: SymbolId, kind: KotlinPlainPropertyKind,
        includeCallableReferences: Boolean,
        standardLazyDelegate: Boolean,
    ): Map<SourceLocation, KotlinCompilerPropertyAccess>? {
        val callableReferences = compiler.callableReferences ?: return null
        val declaration = compiler.declarations[id] ?: return null
        if (standardLazyDelegate) {
            if (!declaration.hasStandardLazyDelegate || declaration.isTopLevelDeclaration != kind.isTopLevel) return null
        } else if (declaration.plainPropertyKind != kind) return null
        val targetReferences = callableReferences.filter { it.targetId == id }.map { it.location }.toSet()
        if (!includeCallableReferences && targetReferences.isNotEmpty()) return null
        val accesses = mutableMapOf<SourceLocation, KotlinCompilerPropertyAccess>()
        for (usage in compiler.usages.filter { it.targetId == id }) {
            val access = when (usage.propertyAccess) {
                KotlinCompilerPropertyAccess.CALLABLE_REFERENCE -> usage.propertyAccess.takeIf { includeCallableReferences }
                KotlinCompilerPropertyAccess.IMPORT -> null
                else -> if (kind.isMutable) usage.propertyAccess else KotlinCompilerPropertyAccess.READ
            }
            when (access) {
                KotlinCompilerPropertyAccess.READ, KotlinCompilerPropertyAccess.WRITE, KotlinCompilerPropertyAccess.READ_WRITE,
                KotlinCompilerPropertyAccess.CALLABLE_REFERENCE -> Unit
                else -> return null
            }
            if (accesses.put(usage.location, access) != null) return null
        }
        return accesses.takeIf {
            accesses.filterValues { it == KotlinCompilerPropertyAccess.CALLABLE_REFERENCE }.keys == targetReferences &&
                callableReferences.none { it.targetId == null && it.location in accesses }
        }
    }

    private fun declaringCallable(
        compiler: KotlinCompilerDiagnosticsResult.Available, parameter: Symbol, evidence: KotlinCompilerDeclarationEvidence,
    ): Symbol? = compiler.symbols?.symbols?.singleOrNull { function ->
        val declaration = compiler.declarations[function.id]
        (function.kind == Symbol.Kind.FUNCTION || function.kind == Symbol.Kind.CONSTRUCTOR) &&
            function.location.path == parameter.location.path &&
            declaration?.jvmOwner == evidence.jvmOwner && declaration.jvmName == evidence.jvmName &&
            declaration.jvmDescriptor == evidence.jvmDescriptor.substringBeforeLast('@')
    }

    private fun constructorParameterClass(
        compiler: KotlinCompilerDiagnosticsResult.Available, parameter: Symbol, evidence: KotlinCompilerDeclarationEvidence,
        visibility: KotlinDeclarationVisibility = KotlinDeclarationVisibility.PRIVATE,
    ): Symbol? = compiler.symbols?.symbols?.singleOrNull { candidate ->
        val type = compiler.declarations[candidate.id]
        candidate.kind == Symbol.Kind.CLASS && candidate.location.path == parameter.location.path &&
            type?.jvmOwner == evidence.jvmOwner && type.isTopLevelDeclaration &&
            type.visibility == visibility
    }

    private fun plainConstructorParameter(
        compiler: KotlinCompilerDiagnosticsResult.Available, parameter: Symbol, evidence: KotlinCompilerDeclarationEvidence,
    ): Boolean = evidence.jvmName == "<init>" &&
        evidence.parameterSyntax?.declaration?.start == parameter.location.range.start &&
        constructorParameterClass(compiler, parameter, evidence) != null &&
        compiler.symbols?.symbols.orEmpty().none { it.kind == Symbol.Kind.PROPERTY && it.location == parameter.location }

    internal fun plainFunction(
        symbol: Symbol,
        evidence: KotlinCompilerDeclarationEvidence,
        text: String,
        declarationStart: SourcePosition? = evidence.declarationRange?.start,
    ): Boolean {
        if (!identifier.matches(symbol.name) || !evidence.isTopLevelFunction || evidence.hasExtensionReceiver ||
            evidence.isSuspendFunction || evidence.hasJvmNameEffect || evidence.jvmName != symbol.name || fileAnnotation.containsMatchIn(text)
        ) return false
        val start = TextEdits.offsetOf(text, declarationStart ?: return false)
        val name = TextEdits.offsetOf(text, symbol.location.range.start)
        return start <= name && plainPrivateHeader.matches(text.substring(start, name))
    }

    internal fun extensionReceiverDescriptor(
        function: Symbol, evidence: KotlinCompilerDeclarationEvidence, text: String,
        allowSuspend: Boolean = false,
        visibility: KotlinDeclarationVisibility = KotlinDeclarationVisibility.PRIVATE,
    ): String? {
        if (!identifier.matches(function.name) || evidence.visibility != visibility ||
            !evidence.isTopLevelFunction || !evidence.hasExtensionReceiver || evidence.isSuspendFunction && !allowSuspend ||
            evidence.hasJvmNameEffect || evidence.jvmName != function.name || evidence.jvmOwner.isBlank() ||
            evidence.bodyRange == null || fileAnnotation.containsMatchIn(text)
        ) return null
        val declaration = evidence.declarationRange ?: return null
        val start = TextEdits.offsetOf(text, declaration.start)
        val name = TextEdits.offsetOf(text, function.location.range.start)
        if (start > name) return null
        val pattern = when {
            visibility == KotlinDeclarationVisibility.PUBLIC && !evidence.isSuspendFunction -> publicExtensionHeader
            visibility != KotlinDeclarationVisibility.PRIVATE -> return null
            evidence.isSuspendFunction -> privateSuspendExtensionHeader
            else -> privateExtensionHeader
        }
        val header = pattern.matchEntire(text.substring(start, name)) ?: return null
        val receiver = if (header.groupValues[1] == "String") "Ljava/lang/String;" else "I"
        return receiver.takeIf { evidence.jvmDescriptor.startsWith("($it") }
    }

    private fun plainExtensionFunction(
        function: Symbol, evidence: KotlinCompilerDeclarationEvidence, text: String,
    ): Boolean {
        val receiver = extensionReceiverDescriptor(function, evidence, text) ?: return false
        val signature = extensionParameters.matchAt(text, TextEdits.offsetOf(text, function.location.range.end)) ?: return false
        val argument = if (signature.groups[1] == null) "" else "I"
        return evidence.jvmDescriptor == "($receiver$argument)I"
    }

    internal fun fixedJvmNameFunction(
        function: Symbol, evidence: KotlinCompilerDeclarationEvidence, text: String, visibility: KotlinDeclarationVisibility,
    ): Boolean = fixedJvmNameLocation(function, evidence, text, visibility) != null

    internal fun fixedJvmNameLocation(
        function: Symbol, evidence: KotlinCompilerDeclarationEvidence, text: String, visibility: KotlinDeclarationVisibility,
    ): SourceLocation? {
        if (!identifier.matches(function.name) || evidence.visibility != visibility ||
            !evidence.isTopLevelFunction || evidence.hasExtensionReceiver || evidence.jvmOwner.isBlank() ||
            evidence.bodyRange == null || fileAnnotation.containsMatchIn(text)
        ) return null
        val declaration = evidence.declarationRange ?: return null
        val start = TextEdits.offsetOf(text, declaration.start)
        val name = TextEdits.offsetOf(text, function.location.range.start)
        if (start > name) return null
        val annotation = jvmNamedHeader.matchEntire(text.substring(start, name)) ?: return null
        val literal = annotation.groups[1]?.takeIf { it.value == evidence.jvmName } ?: return null
        return SourceLocation(function.location.path, TextEdits.rangeForOffset(text, start + literal.range.first, literal.value.length))
    }

    internal fun plainSuspendFunction(
        function: Symbol, evidence: KotlinCompilerDeclarationEvidence, text: String,
    ): Boolean {
        if (!identifier.matches(function.name) || evidence.visibility != KotlinDeclarationVisibility.PRIVATE ||
            !evidence.isTopLevelFunction || !evidence.isSuspendFunction || evidence.hasExtensionReceiver ||
            evidence.hasJvmNameEffect || evidence.jvmName != function.name || evidence.jvmOwner.isBlank() ||
            evidence.bodyRange == null || fileAnnotation.containsMatchIn(text) ||
            !evidence.jvmDescriptor.startsWith("(") ||
            !evidence.jvmDescriptor.endsWith("Lkotlin/coroutines/Continuation;)Ljava/lang/Object;")
        ) return false
        val declaration = evidence.declarationRange ?: return false
        val start = TextEdits.offsetOf(text, declaration.start)
        val name = TextEdits.offsetOf(text, function.location.range.start)
        return start <= name && privateSuspendHeader.matches(text.substring(start, name))
    }

    internal fun plainMemberFunction(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        function: Symbol,
        evidence: KotlinCompilerDeclarationEvidence,
        text: String,
        declarationStart: SourcePosition? = evidence.declarationRange?.start,
        allowSafeDeleteOwner: Boolean = false,
        allowSuspend: Boolean = false,
    ): Boolean {
        if (!identifier.matches(function.name) || evidence.visibility != KotlinDeclarationVisibility.PRIVATE ||
            evidence.isTopLevelFunction || evidence.isCompanion || evidence.isHierarchyMember ||
            evidence.hasExternalHierarchyBoundary || evidence.hasExtensionReceiver ||
            evidence.isSuspendFunction && !allowSuspend ||
            evidence.hasJvmNameEffect || evidence.jvmName != function.name || !evidence.jvmDescriptor.startsWith("(") ||
            evidence.bodyRange == null
        ) return false
        if (!plainMemberOwner(compiler, function, evidence, text, allowSafeDeleteOwner)) return false
        val start = TextEdits.offsetOf(text, declarationStart ?: return false)
        val name = TextEdits.offsetOf(text, function.location.range.start)
        val header = if (evidence.isSuspendFunction) privateSuspendHeader else plainPrivateMemberHeader
        return start <= name && header.matches(text.substring(start, name))
    }

    internal fun plainMemberOwner(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        memberSymbol: Symbol,
        evidence: KotlinCompilerDeclarationEvidence,
        text: String,
        allowSafeDeleteOwner: Boolean = false,
    ): Boolean {
        if (fileAnnotation.containsMatchIn(text)) return false
        val owner = compiler.symbols?.symbols.orEmpty().singleOrNull {
            (it.kind == Symbol.Kind.CLASS || allowSafeDeleteOwner && it.kind == Symbol.Kind.OBJECT) &&
                it.location.path == memberSymbol.location.path &&
                compiler.declarations[it.id]?.jvmIdentity == evidence.jvmOwner
        } ?: return false
        var currentOwner = owner
        var childRange = evidence.declarationRange ?: return false
        while (true) {
            val declaration = compiler.declarations[currentOwner.id] ?: return false
            val range = declaration.declarationRange ?: return false
            if (childRange.start <= currentOwner.location.range.end || childRange.end >= range.end ||
                declaration.isDataClass || declaration.isValueClass || declaration.isSealedClass ||
                declaration.hasExternalHierarchyBoundary
            ) return false
            val start = TextEdits.offsetOf(text, range.start)
            val name = TextEdits.offsetOf(text, currentOwner.location.range.start)
            val ownerHeader = when {
                declaration.isCompanion -> plainCompanionHeader
                currentOwner.kind == Symbol.Kind.OBJECT -> plainObjectHeader
                else -> plainClassHeader
            }
            if (start > name) return false
            val header = text.substring(start, name)
            val innerClass = allowSafeDeleteOwner && currentOwner.kind == Symbol.Kind.CLASS &&
                !declaration.isTopLevelDeclaration && innerClassHeader.matches(header)
            if (!ownerHeader.matches(header) && !innerClass) return false
            if (declaration.isTopLevelDeclaration) return !declaration.isCompanion
            if (!allowSafeDeleteOwner) return false
            val enclosingIdentity = declaration.jvmIdentity.substringBeforeLast('$', "")
            val enclosing = compiler.symbols?.symbols.orEmpty().singleOrNull {
                (it.kind == Symbol.Kind.CLASS || it.kind == Symbol.Kind.OBJECT) &&
                    it.location.path == owner.location.path && compiler.declarations[it.id]?.jvmIdentity == enclosingIdentity
            } ?: return false
            if (declaration.isCompanion && enclosing.kind != Symbol.Kind.CLASS) return false
            currentOwner = enclosing
            childRange = range
        }
    }

    internal fun bindings(
        snapshot: ProjectSnapshot, compiler: KotlinCompilerDiagnosticsResult.Available, name: String, bindingPath: Path?,
        normalizedParameter: Pair<SymbolId, SymbolId>?,
        includeCallableReferences: Boolean,
        annotationLiterals: Set<SourceLocation> = emptySet(),
    ): Map<SourceLocation, Set<SymbolId>>? {
        val references = if (includeCallableReferences) (compiler.callableReferences ?: return null).mapNotNull { reference ->
            reference.targetId?.let { reference.location to it }
        } else emptyList()
        val declarations = compiler.symbols?.symbols.orEmpty().filter { it.name == name }.associateBy { it.id }
        val known = (declarations.values.map { it.location to it.id } +
            compiler.usages.map { it.location to it.targetId } + references).groupBy({ it.first }) {
                if (it.second == normalizedParameter?.first) normalizedParameter.second else it.second
            }
        val token = token(name)
        val result = mutableMapOf<SourceLocation, Set<SymbolId>>()
        // Limit name closure to the selected file when its declaration scope proves that boundary.
        for (source in snapshot.files.filter { isKotlinSource(it.languageId, it.path) &&
            (bindingPath == null || it.path == bindingPath) }) {
            for (match in token.findAll(source.content)) {
                val location = SourceLocation(source.path, TextEdits.rangeForOffset(source.content, match.range.first, name.length))
                if (location in annotationLiterals) continue
                val ids = known[location]?.toSet() ?: return null
                if (ids.size != 1) {
                    val pair = ids.mapNotNull(declarations::get)
                    val property = pair.singleOrNull { it.kind == Symbol.Kind.PROPERTY } ?: return null
                    val parameter = pair.singleOrNull { it.kind == Symbol.Kind.PARAMETER } ?: return null
                    // A primary-constructor declaration has two bindings at one token.
                    // Keep both for an unrelated declaration so replay checks both identities.
                    if (ids.size != 2 || property.location != location ||
                        !isConstructorPropertyParameterPair(compiler, property, parameter)
                    ) return null
                }
                result[location] = ids
            }
        }
        return result
    }

    private fun isDirectCall(location: SourceLocation, path: Path, text: String): Boolean =
        location.path == path && directCall.matchAt(text, TextEdits.offsetOf(text, location.range.end)) != null

    private fun kotlinSource(snapshot: ProjectSnapshot, path: Path): String? =
        snapshot.files.singleOrNull { it.path == path && isKotlinSource(it.languageId, path) }?.content

    private fun isKotlinSource(languageId: String, path: Path) = languageId == "kotlin" && path.toString().endsWith(".kt")

    private fun token(name: String) = Regex("(?<![\\p{L}\\p{M}\\p{N}_])${Regex.escape(name)}(?![\\p{L}\\p{M}\\p{N}_])")

    private fun sha256(parts: List<String>) = MessageDigest.getInstance("SHA-256")
        .digest(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun incomplete() = refused("kotlin.renameReferenceCompletenessUnavailable", "A Kotlin name occurrence or binding could not be proven")
    private fun unavailable() = refused("kotlin.renameEvidenceUnavailable", "An error-free compiler result with bound Kotlin declarations is required")
    private fun unsupported() = refused("kotlin.renameCursorUnsupported", "Select a supported private Kotlin function or property, a value parameter, a simple local val or var, or a proven reference in the same saved file")
    private fun refused(code: String, message: String) = KotlinSavedPrivateRenameResult.Refused(code, message)
}

package org.refactorkit.java

import org.eclipse.jdt.core.compiler.IProblem
import org.eclipse.jdt.core.dom.ASTVisitor
import org.eclipse.jdt.core.dom.AnnotationTypeDeclaration
import org.eclipse.jdt.core.dom.EnumDeclaration
import org.eclipse.jdt.core.dom.ITypeBinding
import org.eclipse.jdt.core.dom.Modifier
import org.eclipse.jdt.core.dom.Name
import org.eclipse.jdt.core.dom.QualifiedName
import org.eclipse.jdt.core.dom.RecordDeclaration
import org.eclipse.jdt.core.dom.SimpleName
import org.eclipse.jdt.core.dom.TypeDeclaration
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildSourceRootOwnership
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticCompletionItem
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdits
import java.nio.file.Path

/** A deliberately partial, compiler-bound completion for direct static source members. */
internal object JavaEditorMemberCompletion {
    private const val MAX_SOURCE_FILES = 64
    private const val MAX_SOURCE_CHARACTERS = 2_000_000

    sealed interface Result
    data class Available(val items: List<SemanticCompletionItem>, val provenanceHash: String) : Result
    data class Refused(val code: String, val message: String) : Result
    private data class BoundTarget(val name: SimpleName, val type: ITypeBinding)
    private sealed interface TargetResolution {
        data class Bound(val target: BoundTarget) : TargetResolution
        data class Refused(val code: String, val message: String) : TargetResolution
    }

    fun query(
        snapshot: ProjectSnapshot,
        path: Path,
        position: SourcePosition,
        limit: Int,
        providerSnapshotHash: String,
        overlayHash: String,
        contextHash: String,
        cancellation: SemanticCancellationToken,
    ): Result {
        val selected = snapshot.files.singleOrNull { it.path == path && it.languageId == "java" }
            ?: return Refused("java.completion.selectionMissing", "Selected Java document is absent")
        val owner = snapshot.owningJavaBuildSourceRoots(path).singleOrNull()
            ?: return Refused("java.completion.scopeUnavailable", "Completion requires one authoritative Java MAIN source set")
        if (owner.modelStatus != BuildModelStatus.AVAILABLE || owner.generated || owner.sourceSet.kind != SourceSetKind.MAIN) {
            return Refused("java.completion.scopeUnavailable", "Completion is limited to declared Java MAIN sources")
        }
        val sourceFiles = sourceSetFiles(snapshot, owner) ?: return Refused(
            "java.completion.scopeUnavailable", "The owning Java MAIN source set is ambiguous or includes generated sources",
        )
        if (sourceFiles.size > MAX_SOURCE_FILES || sourceFiles.sumOf { it.content.length.toLong() } > MAX_SOURCE_CHARACTERS) {
            return Refused("java.completion.limitExceeded", "The owning Java MAIN source set exceeds the completion analysis bound")
        }
        val offset = runCatching { TextEdits.offsetOf(selected.content, position) }.getOrNull()
            ?: return Refused("java.completion.positionUnavailable", "Completion position is outside the selected document")
        val target = when (val resolution = bindTarget(snapshot.copy(files = sourceFiles), path, offset, cancellation)) {
            is TargetResolution.Bound -> resolution.target
            is TargetResolution.Refused -> return Refused(resolution.code, resolution.message)
        }
        val methods = matchingMethods(target.type, target.name.identifier, limit)
        val items = methods.map { method ->
            SemanticCompletionItem(
                label = method.name,
                kind = Symbol.Kind.METHOD,
                detail = methodDetail(method),
                sortText = method.name,
                filterText = method.name,
                insertText = method.name,
                replacementRange = TextEdits.rangeForOffset(selected.content, target.name.startPosition, target.name.length),
            )
        }
        if (items.any { it.label.length > 512 || (it.detail?.length ?: 0) > 4_096 }) return Refused(
            "java.completion.limitExceeded", "A compiler-bound completion item exceeds the public response bounds",
        )
        return Available(items, provenance(providerSnapshotHash, overlayHash, contextHash, path, position))
    }

    private fun bindTarget(
        target: ProjectSnapshot,
        path: Path,
        offset: Int,
        cancellation: SemanticCancellationToken,
    ): TargetResolution {
        var selectedName: SimpleName? = null
        var receiver: ITypeBinding? = null
        val sourceTypes = mutableSetOf<String>()
        val errors = mutableListOf<Pair<Path, IProblem>>()
        JdtJavaSemanticAnalyzer().analyzeWithBoundUnit(target, cancellation, emptyList()) { file, unit ->
            unit.accept(sourceTypeCollector(sourceTypes))
            if (file.path == path) {
                val cursor = typeMemberCursor(unit, offset)
                    ?: return@analyzeWithBoundUnit
                selectedName = cursor.name
                receiver = cursor.receiver.resolveTypeBinding()
            }
            unit.problems.filter { it.isError }.forEach { errors += file.path to it }
        }
        val name = selectedName ?: return TargetResolution.Refused(
            "java.completion.bindingUnavailable", "Cursor must follow a member-name prefix qualified by a Java source type",
        )
        val type = receiver?.typeDeclaration?.takeUnless { it.isRecovered || it.key.isNullOrBlank() }
            ?: return TargetResolution.Refused("java.completion.bindingUnavailable", "The completion receiver has no exact compiler binding")
        if (type.key !in sourceTypes) {
            return TargetResolution.Refused("java.completion.bindingUnavailable", "The receiver is not an exact source type in this MAIN overlay")
        }
        if (errors.any { (errorPath, problem) -> !isAllowedPrefixError(errorPath, problem, path, name) }) {
            return TargetResolution.Refused("java.completion.analysisIncomplete", "Compiler errors outside the selected unresolved member prevent completion")
        }
        val selectedBinding = name.resolveBinding()
        if (selectedBinding != null && !selectedBinding.isRecovered) {
            return TargetResolution.Refused("java.completion.positionUnavailable", "The cursor is not on an unresolved member prefix")
        }
        return TargetResolution.Bound(BoundTarget(name, type))
    }

    private fun matchingMethods(type: ITypeBinding, prefix: String, limit: Int) = type.declaredMethods.asSequence()
            .filter { method ->
                !method.isConstructor && !method.isRecovered && !method.key.isNullOrBlank() &&
                    Modifier.isPublic(method.modifiers) && Modifier.isStatic(method.modifiers) &&
                    method.name.startsWith(prefix) && method.declaringClass?.typeDeclaration?.key == type.key
            }
            .distinctBy(::stableMethodIdentity)
            .sortedWith(compareBy({ it.name }, { methodDetail(it) }, ::stableMethodIdentity))
            .take(limit)
            .toList()

    private fun provenance(
        providerSnapshotHash: String,
        overlayHash: String,
        contextHash: String,
        path: Path,
        position: SourcePosition,
    ): String {
        val provenanceInput =
            "java-member-completion-v1\u0000$providerSnapshotHash\u0000$overlayHash\u0000$contextHash\u0000" +
                "${ProtocolPath.serialize(path)}\u0000${position.line}:${position.character}"
        return editorPlanSha256(provenanceInput)
    }

    private data class Cursor(val name: SimpleName, val receiver: Name)

    private fun typeMemberCursor(unit: org.eclipse.jdt.core.dom.CompilationUnit, offset: Int): Cursor? {
        var found: Cursor? = null
        unit.accept(object : ASTVisitor() {
            override fun visit(node: SimpleName): Boolean {
                if (node.startPosition + node.length == offset) {
                    val qualified = node.parent as? QualifiedName
                    if (qualified?.name === node && qualified.qualifier.resolveBinding() is ITypeBinding) {
                        if (found != null) return false
                        found = Cursor(node, qualified.qualifier)
                    }
                }
                return true
            }
        })
        return found
    }

    private fun sourceTypeCollector(keys: MutableSet<String>) = object : ASTVisitor() {
        private fun retain(binding: ITypeBinding?) {
            binding?.takeUnless { it.isRecovered || it.key.isNullOrBlank() }?.let { keys += it.typeDeclaration.key }
        }
        override fun visit(node: TypeDeclaration): Boolean { retain(node.resolveBinding()); return true }
        override fun visit(node: EnumDeclaration): Boolean { retain(node.resolveBinding()); return true }
        override fun visit(node: RecordDeclaration): Boolean { retain(node.resolveBinding()); return true }
        override fun visit(node: AnnotationTypeDeclaration): Boolean { retain(node.resolveBinding()); return true }
    }

    private fun isAllowedPrefixError(errorPath: Path, problem: IProblem, selectedPath: Path, name: SimpleName): Boolean =
        errorPath == selectedPath && problem.id == IProblem.UndefinedField &&
            problem.sourceStart == name.startPosition && problem.sourceEnd + 1 == name.startPosition + name.length

    private fun sourceSetFiles(snapshot: ProjectSnapshot, owner: BuildSourceRootOwnership): List<SourceFile>? {
        val files = mutableListOf<SourceFile>()
        for (file in snapshot.files.filter { it.languageId == "java" }) {
            val owners = snapshot.owningJavaBuildSourceRoots(file.path)
            if (owners.none { sameSourceSet(it, owner) }) continue
            if (owners.size != 1 || owners.single().generated) return null
            files += file
        }
        return files.takeIf { selected -> selected.isNotEmpty() }
    }

    private fun sameSourceSet(left: BuildSourceRootOwnership, right: BuildSourceRootOwnership): Boolean =
        left.providerId == right.providerId && left.module.id == right.module.id && left.sourceSet.id == right.sourceSet.id

    private fun methodDetail(method: org.eclipse.jdt.core.dom.IMethodBinding): String =
        "${typeName(method.returnType)} ${method.name}(${method.parameterTypes.joinToString(", ", transform = ::typeName)})"

    private fun stableMethodIdentity(method: org.eclipse.jdt.core.dom.IMethodBinding): String = listOf(
        method.declaringClass.typeDeclaration.qualifiedName,
        method.name,
        method.typeParameters.joinToString(",", transform = { parameter ->
            "${parameter.name}:${parameter.typeBounds.joinToString("&", transform = ::stableTypeName)}"
        }),
        method.parameterTypes.joinToString(",", transform = ::stableTypeName),
        stableTypeName(method.returnType),
    ).joinToString("#")

    private fun stableTypeName(type: ITypeBinding): String = when {
        type.isArray -> "${stableTypeName(type.elementType)}[]"
        type.isPrimitive -> type.name
        type.isTypeVariable -> "${type.name}:${type.typeBounds.joinToString("&", transform = ::stableTypeName)}"
        type.isWildcardType -> "?" + (type.bound?.let { bound ->
            "${if (type.isUpperbound) " extends " else " super "}${stableTypeName(bound)}"
        } ?: "")
        type.isParameterizedType -> "${stableTypeName(type.erasure)}<${type.typeArguments.joinToString(",", transform = ::stableTypeName)}>"
        else -> type.qualifiedName.ifBlank { type.name }
    }

    private fun typeName(type: ITypeBinding): String = when {
        type.isArray -> "${typeName(type.elementType)}[]"
        type.isPrimitive || type.isTypeVariable -> type.name
        type.isWildcardType -> "?" + (type.bound?.let { bound ->
            "${if (type.isUpperbound) " extends " else " super "}${typeName(bound)}"
        } ?: "")
        type.isParameterizedType -> "${typeName(type.erasure)}<${type.typeArguments.joinToString(", ", transform = ::typeName)}>"
        else -> type.qualifiedName.removePrefix("java.lang.").ifBlank { type.name }
    }
}

package org.refactorkit.java

import org.eclipse.jdt.core.JavaCore
import org.eclipse.jdt.core.ToolFactory
import org.eclipse.jdt.core.compiler.ITerminalSymbols
import org.eclipse.jdt.core.dom.ASTNode
import org.eclipse.jdt.core.dom.ASTVisitor
import org.eclipse.jdt.core.dom.CompilationUnit
import org.eclipse.jdt.core.dom.IMethodBinding
import org.eclipse.jdt.core.dom.ITypeBinding
import org.eclipse.jdt.core.dom.MethodInvocation
import org.eclipse.jdt.core.dom.Modifier
import org.eclipse.jdt.core.dom.Name
import org.eclipse.jdt.core.dom.NullLiteral
import org.eclipse.jdt.core.dom.NodeFinder
import org.eclipse.jdt.core.dom.TypeDeclaration
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildSourceRootOwnership
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticSignature
import org.refactorkit.core.SemanticSignatureParameter
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.TextEdits
import java.nio.file.Path

/** Projects JDT signatures for complete calls and explicitly requested synthetic proofs. */
internal object JavaEditorSignatureHelp {
    private const val MAX_PARAMETERS = 64
    private const val MAX_LABEL_LENGTH = 8_192
    private const val MAX_OPEN_SOURCE_FILES = 64
    private const val MAX_OPEN_SOURCE_CHARACTERS = 2_000_000

    fun query(
        staged: ProjectSnapshot,
        providerHash: String,
        contextHash: String,
        path: Path,
        position: SourcePosition,
        cancellation: SemanticCancellationToken,
        allowOpenCall: Boolean = false,
    ): JavaEditorQueryPayload {
        val file = staged.files.singleOrNull { it.path == path && it.languageId == "java" } ?: unavailable()
        val offset = runCatching { TextEdits.offsetOf(file.content, position) }.getOrNull() ?: unavailable()
        val selected = staged.copy(files = listOf(file))
        var result: JavaEditorQueryPayload.SignatureHelp? = null
        JdtJavaSemanticAnalyzer().analyzeWithBoundUnit(selected, cancellation, emptyList()) { _, unit ->
            val call = CallCursor(file.content, offset).select(unit) ?: if (allowOpenCall) return@analyzeWithBoundUnit else unavailable()
            val binding = provenBinding(unit, call.invocation) ?: if (allowOpenCall) return@analyzeWithBoundUnit else unavailable()
            val signature = renderSignature(binding)
            val index = signature.parameters.lastIndex.takeIf { it >= 0 }?.let(call.argument::coerceAtMost)
            val provenance = editorPlanSha256(listOf(providerHash, contextHash, binding.key, path, position).joinToString("\u0000"))
            result = JavaEditorQueryPayload.SignatureHelp(signature, index, provenance)
        }
        result?.let { return it }
        if (!allowOpenCall) unavailable()
        val filled = file.copy(content = file.content.substring(0, offset) + "null" + file.content.substring(offset))
        val scope = openSourceFiles(staged, path) ?: unavailable()
        val synthetic = staged.copy(files = staged.files.map { if (it.path == path) filled else it })
        val proof = JavaLanguageAdapter().withDiagnosticsOverlay(synthetic) { overlay ->
            proveOpenCall(overlay.copy(files = scope.map { if (it.path == path) filled else it }),
                path, file.content, offset, cancellation)
        } ?: unavailable()
        val binding = proof.binding
        val provenance = editorPlanSha256(listOf(providerHash, contextHash, binding.key, path, position,
            "unique-synthetic-completion").joinToString("\u0000"))
        return JavaEditorQueryPayload.OpenCallSignatureHelp(renderSignature(binding), proof.argument, provenance)
    }

    private data class OpenProof(val binding: IMethodBinding, val argument: Int, val sourceTypes: Set<String>)

    private fun proveOpenCall(
        snapshot: ProjectSnapshot, path: Path, original: String, offset: Int, cancellation: SemanticCancellationToken,
    ): OpenProof? {
        var proof: OpenProof? = null
        val sourceTypes = mutableSetOf<String>()
        JdtJavaSemanticAnalyzer().analyzeWithBoundUnit(snapshot, cancellation, emptyList()) { file, unit ->
            if (unit.problems.any { it.isError }) unavailable()
            unit.accept(object : ASTVisitor() {
                override fun visit(node: TypeDeclaration): Boolean {
                    node.resolveBinding()?.takeUnless { it.isRecovered }?.key?.let(sourceTypes::add)
                    return true
                }
            })
            if (file.path != path) return@analyzeWithBoundUnit
            val call = CallCursor(file.content, offset).select(unit) ?: return@analyzeWithBoundUnit
            val binding = provenBinding(unit, call.invocation) ?: return@analyzeWithBoundUnit
            proof = openProof(original, offset, call.invocation, binding)
        }
        return proof?.takeIf { sourceTypes.containsAll(it.sourceTypes) }
    }

    private fun openSourceFiles(snapshot: ProjectSnapshot, path: Path): List<SourceFile>? {
        val owner = snapshot.owningJavaBuildSourceRoots(path).singleOrNull() ?: return null
        if (owner.modelStatus != BuildModelStatus.AVAILABLE || owner.generated || owner.sourceSet.kind != SourceSetKind.MAIN) return null
        val files = mutableListOf<SourceFile>()
        for (file in snapshot.files.filter { it.languageId == "java" }) {
            val owners = snapshot.owningJavaBuildSourceRoots(file.path)
            if (owners.none { sameSourceSet(it, owner) }) continue
            if (owners.size != 1 || owners.single().generated) return null
            files += file
        }
        if (files.none { it.path == path } || files.size > MAX_OPEN_SOURCE_FILES ||
            files.sumOf { it.content.length.toLong() } > MAX_OPEN_SOURCE_CHARACTERS) return null
        return files
    }

    private fun sameSourceSet(left: BuildSourceRootOwnership, right: BuildSourceRootOwnership): Boolean =
        left.providerId == right.providerId && left.module.id == right.module.id && left.sourceSet.id == right.sourceSet.id

    private fun openProof(content: String, offset: Int, call: MethodInvocation, resolved: IMethodBinding): OpenProof? {
        val binding = resolved.methodDeclaration
        if (binding.isRecovered || binding.key.isNullOrBlank() || !Modifier.isStatic(binding.modifiers) ||
            binding.isVarargs || binding.typeParameters.isNotEmpty()) return null
        val receiver = (call.expression as? Name)?.resolveBinding() as? ITypeBinding ?: return null
        val owner = binding.declaringClass?.typeDeclaration ?: return null
        if (receiver.isRecovered || receiver.typeDeclaration.key != owner.key || owner.typeParameters.isNotEmpty() ||
            owner.key.isNullOrBlank()) return null
        val sourceTypes = uniqueHierarchySourceTypes(receiver, binding.name) ?: return null
        val arguments = call.arguments().filterIsInstance<ASTNode>()
        if (arguments.size < 2 || arguments.size != binding.parameterTypes.size || arguments.last() !is NullLiteral ||
            arguments.last().startPosition != offset || arguments.last().length != 4 ||
            binding.parameterTypes.last().isPrimitive || arguments[arguments.lastIndex - 1].length == 0) return null
        val previous = arguments[arguments.lastIndex - 1]
        val originalEnd = call.end - 4
        if (offset !in previous.end..originalEnd || originalEnd > content.length ||
            content.substring(previous.end, offset).trim() != "," || content.substring(offset, originalEnd).trim() != ")") return null
        return OpenProof(resolved, arguments.lastIndex, sourceTypes)
    }

    private fun uniqueHierarchySourceTypes(receiver: ITypeBinding, name: String): Set<String>? {
        val pending = ArrayDeque<ITypeBinding>()
        val visited = mutableSetOf<String>()
        val sourceTypes = mutableSetOf<String>()
        pending.add(receiver.typeDeclaration)
        var matches = 0
        while (pending.isNotEmpty()) {
            val type = pending.removeFirst().typeDeclaration
            if (type.isRecovered || type.key.isNullOrBlank()) return null
            if (!visited.add(type.key)) continue
            if (visited.size > 128) return null
            if (type.isFromSource || type.key == receiver.typeDeclaration.key) sourceTypes += type.key
            matches += type.declaredMethods.count { !it.isConstructor && it.name == name }
            if (matches > 1) return null
            type.superclass?.let(pending::addLast)
            type.interfaces.forEach(pending::addLast)
        }
        return sourceTypes.takeIf { matches == 1 }
    }

    private fun provenBinding(unit: CompilationUnit, call: MethodInvocation): IMethodBinding? {
        if (call.flags and (ASTNode.MALFORMED or ASTNode.RECOVERED) != 0) return null
        if (unit.problems.any { it.isError && it.sourceStart < call.end && it.sourceEnd >= call.startPosition }) return null
        val binding = call.resolveMethodBinding()?.takeUnless { it.isRecovered || it.key.isNullOrBlank() } ?: return null
        if (binding.declaringClass?.isRecovered != false || binding.returnType.isRecovered ||
            binding.parameterTypes.any { it.isRecovered }) return null
        return binding
    }

    private fun renderSignature(binding: IMethodBinding): SemanticSignature {
        val label = StringBuilder().append(binding.returnType.name).append(' ').append(binding.name).append('(')
        val names = binding.parameterNames
        val types = binding.parameterTypes
        if (types.size > MAX_PARAMETERS) limitExceeded()
        val spans = types.mapIndexed { index, type ->
            if (index != 0) label.append(", ")
            val start = label.length
            label.append(if (binding.isVarargs && index == types.lastIndex) type.componentType.name + "..." else type.name)
            names.getOrNull(index)?.takeIf(String::isNotBlank)?.let { label.append(' ').append(it) }
            SemanticSignatureParameter(start, label.length)
        }
        label.append(')')
        if (label.length > MAX_LABEL_LENGTH) limitExceeded()
        return SemanticSignature(label.toString(), parameters = spans)
    }

    private fun unavailable(): Nothing = throw JavaContextAuthorityException(
        "java.signatureHelp.bindingUnavailable", "The cursor has no complete compiler-proven Java method invocation",
    )

    private fun limitExceeded(): Nothing = throw JavaContextAuthorityException(
        "java.signatureHelp.limitExceeded", "The compiler-proven Java signature exceeds the result limits",
    )

    private data class Call(val invocation: MethodInvocation, val argument: Int)

    private class CallCursor(content: String, private val offset: Int) {
        private val scanner = ToolFactory.createScanner(false, false, false, JavaCore.VERSION_25).apply { setSource(content.toCharArray()) }

        fun select(unit: CompilationUnit): Call? {
            val containing = generateSequence(NodeFinder.perform(unit, offset, 0), ASTNode::getParent)
            val invocation = containing.filterIsInstance<MethodInvocation>().firstOrNull {
                offset < it.end && firstToken(it.name.end, offset) == ITerminalSymbols.TokenNameLPAREN
            } ?: return null
            return Call(invocation, argumentAt(invocation))
        }

        private fun argumentAt(invocation: MethodInvocation): Int {
            val arguments = invocation.arguments().filterIsInstance<ASTNode>()
            val previous = arguments.indexOfLast { it.startPosition < offset }
            if (previous < 0) return 0
            return if (firstToken(arguments[previous].end, offset) == ITerminalSymbols.TokenNameCOMMA) previous + 1 else previous
        }

        private fun firstToken(start: Int, end: Int): Int? {
            if (start >= end) return null
            scanner.resetTo(start, end - 1)
            return runCatching { scanner.nextToken }.getOrNull()
        }
    }

    private val ASTNode.end: Int get() = startPosition + length
}

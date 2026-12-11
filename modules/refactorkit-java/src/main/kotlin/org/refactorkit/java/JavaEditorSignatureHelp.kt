package org.refactorkit.java

import org.eclipse.jdt.core.JavaCore
import org.eclipse.jdt.core.ToolFactory
import org.eclipse.jdt.core.compiler.ITerminalSymbols
import org.eclipse.jdt.core.dom.ASTNode
import org.eclipse.jdt.core.dom.CompilationUnit
import org.eclipse.jdt.core.dom.IMethodBinding
import org.eclipse.jdt.core.dom.MethodInvocation
import org.eclipse.jdt.core.dom.NodeFinder
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticSignature
import org.refactorkit.core.SemanticSignatureParameter
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.TextEdits
import java.nio.file.Path

/** Projects a signature only after JDT confirms the complete invocation. */
internal object JavaEditorSignatureHelp {
    private const val MAX_PARAMETERS = 64
    private const val MAX_LABEL_LENGTH = 8_192

    fun query(
        staged: ProjectSnapshot,
        providerHash: String,
        contextHash: String,
        path: Path,
        position: SourcePosition,
        cancellation: SemanticCancellationToken,
    ): JavaEditorQueryPayload.SignatureHelp {
        val file = staged.files.singleOrNull { it.path == path && it.languageId == "java" } ?: unavailable()
        val offset = runCatching { TextEdits.offsetOf(file.content, position) }.getOrNull() ?: unavailable()
        val selected = staged.copy(files = listOf(file))
        var result: JavaEditorQueryPayload.SignatureHelp? = null
        JdtJavaSemanticAnalyzer().analyzeWithBoundUnit(selected, cancellation, emptyList()) { _, unit ->
            val call = CallCursor(file.content, offset).select(unit) ?: unavailable()
            val binding = provenBinding(unit, call.invocation) ?: unavailable()
            val signature = renderSignature(binding)
            val index = signature.parameters.lastIndex.takeIf { it >= 0 }?.let(call.argument::coerceAtMost)
            val provenance = editorPlanSha256(listOf(providerHash, contextHash, binding.key, path, position).joinToString("\u0000"))
            result = JavaEditorQueryPayload.SignatureHelp(signature, index, provenance)
        }
        return result ?: unavailable()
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

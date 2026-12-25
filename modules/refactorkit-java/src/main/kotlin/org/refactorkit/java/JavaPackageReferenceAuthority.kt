package org.refactorkit.java

import org.eclipse.jdt.core.dom.ASTVisitor
import org.eclipse.jdt.core.dom.ITypeBinding
import org.eclipse.jdt.core.dom.QualifiedName
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import java.nio.file.Path

/** UTF-16 offset of the type-name token in a qualified name. */
internal data class JavaPackageTypeSite(val offset: Int, val typeName: String)

internal enum class JavaPackageReferenceBinding {
    PACKAGE_TYPE,
    OTHER,
    UNRESOLVED,
}

internal class JavaPackageReferenceAuthority(private val adapter: JavaLanguageAdapter) {
    fun classify(
        snapshot: ProjectSnapshot,
        packageName: String,
        sites: Map<Path, Set<JavaPackageTypeSite>>,
    ): Map<Path, Map<JavaPackageTypeSite, JavaPackageReferenceBinding>> {
        if (sites.isEmpty()) return emptyMap()

        val bindings = sites.mapValues { (_, names) ->
            names.associateWith { JavaPackageReferenceBinding.UNRESOLVED }.toMutableMap()
        }
        adapter.withDiagnosticsOverlay(snapshot) { overlay ->
            val selected = overlay.copy(files = overlay.files.filter { it.path in sites })
            JdtJavaSemanticAnalyzer().analyzeWithBoundUnit(selected, SemanticCancellationToken.NONE, emptyList()) { file, unit ->
                val fileBindings = bindings.getValue(file.path)
                unit.accept(object : ASTVisitor() {
                    override fun visit(node: QualifiedName): Boolean {
                        val site = JavaPackageTypeSite(node.name.startPosition, node.name.identifier)
                        if (site in fileBindings) fileBindings[site] = classify(node, packageName, site.typeName)
                        return true
                    }
                })
            }
        }
        return bindings
    }

    private fun classify(node: QualifiedName, packageName: String, typeName: String): JavaPackageReferenceBinding {
        val binding = node.resolveBinding()?.takeUnless { it.isRecovered }
            ?: return JavaPackageReferenceBinding.UNRESOLVED
        val type = (binding as? ITypeBinding)?.typeDeclaration
            ?: return JavaPackageReferenceBinding.OTHER
        if (type.isRecovered) return JavaPackageReferenceBinding.UNRESOLVED
        if (type.declaringClass != null || type.`package`?.name != packageName || type.name != typeName) {
            return JavaPackageReferenceBinding.OTHER
        }
        return if (type.isFromSource) JavaPackageReferenceBinding.PACKAGE_TYPE else JavaPackageReferenceBinding.UNRESOLVED
    }
}

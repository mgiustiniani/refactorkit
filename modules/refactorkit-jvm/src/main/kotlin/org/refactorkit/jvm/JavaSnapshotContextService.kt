package org.refactorkit.jvm

import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.Reference
import org.refactorkit.core.Symbol
import org.refactorkit.java.JavaDiagnosticsPlatformSelection
import org.refactorkit.java.JavaLanguageAdapter
import java.nio.file.Path

data class JavaSnapshotContext(
    val totalSymbols: Int,
    val symbols: List<Symbol>,
    val references: List<Reference>?,
    val buildDescriptors: List<Path>,
    val diagnostics: List<Diagnostic>,
)

/** Assembles a read-only Java context using one already captured workspace. */
class JavaSnapshotContextService(private val adapter: JavaLanguageAdapter) {
    private val registry = JvmLanguageAdapters.javaRegistry(adapter)

    fun collect(snapshot: ProjectSnapshot, query: String, maxSymbols: Int): JavaSnapshotContext {
        val index = checkNotNull(registry.snapshotIndex("java", snapshot))
        val symbols = (if (query.isBlank()) index.symbols else index.search(query)).take(maxSymbols)
        val references = symbols.singleOrNull()?.let { symbol ->
            checkNotNull(registry.scopedSymbolQueries("java", "references"))
                .findReferences(snapshot, symbol.id).take(25)
        }
        val diagnostics = adapter.authoritativeDiagnosticsWithPlatformSelection(
            snapshot,
            JavaDiagnosticsPlatformSelection.withConfiguredReleaseFallback(projectSdkHome = null),
        )
        return JavaSnapshotContext(index.symbols.size, symbols, references, buildDescriptors(snapshot), diagnostics)
    }

    fun buildDescriptors(snapshot: ProjectSnapshot): List<Path> {
        val root = snapshot.workspace.root.toAbsolutePath().normalize()
        val declarationPaths = snapshot.classpathEvidence.asSequence()
            .filter { it.kind == ClasspathEvidenceKind.DECLARATION_FILE && it.fingerprint != "missing" }
            .map { it.path }
        return (snapshot.auxiliaryFiles.asSequence().map { it.path } + declarationPaths)
            .filter { it.fileName?.toString() in descriptorNames }
            .map { root.resolve(it).normalize() }
            .filter { it.startsWith(root) }
            .map(root::relativize)
            .filter { path -> path.none { it.toString() in snapshot.ignoredDirectories } }
            .distinct()
            .sortedBy(Path::toString)
            .toList()
    }

    private companion object {
        val descriptorNames = setOf("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
    }
}

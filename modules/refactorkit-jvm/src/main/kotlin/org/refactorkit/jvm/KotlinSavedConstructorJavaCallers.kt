package org.refactorkit.jvm

import org.refactorkit.core.FileEdit
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JdtJavaConstructorReferenceTarget
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticInvocation
import org.refactorkit.java.JdtJavaSemanticMethodReferenceKind
import java.nio.file.Path

/** Keeps widening and any unboxing inside the selected Java argument's evaluation. */
internal object KotlinSavedConstructorJavaCallers {
    data class DownstreamScope(
        val buildModelProviderId: String,
        val ownerModuleId: String,
        val ownerSourceSetId: String,
        val consumerModuleId: String,
        val javaSourceSetId: String,
        val kotlinSourceSetId: String?,
        val compileModuleIds: List<String>,
    )

    data class Invocation(
        val name: SourceLocation,
        val method: JdtJavaJvmIdentity,
        val caller: JdtJavaJvmIdentity?,
        val arguments: List<SourceRange>,
        val argumentTypes: List<String?>,
        val castOperandTypes: List<String?>,
    )

    data class Reference(
        val location: SourceLocation,
        val method: JdtJavaJvmIdentity,
        val kind: JdtJavaSemanticMethodReferenceKind,
        val constructorTarget: JdtJavaConstructorReferenceTarget?,
    )

    data class Bindings(
        val paths: Set<Path>,
        val invocations: Set<Invocation>,
        val uses: Set<Pair<SourceLocation, JdtJavaJvmIdentity>>,
        val references: Set<Reference>,
        val downstreamScopes: List<DownstreamScope>,
    )

    data class Review(
        val beforeOutputHash: String,
        val afterOutputHash: String,
        val before: Bindings,
        val after: Bindings,
    ) {
        fun matches(staged: Boolean, compilation: KotlinSavedLocalInitializerAuthority.Compilation): Boolean {
            val (hash, bindings) = if (staged) afterOutputHash to after else beforeOutputHash to before
            return compilation.javaOutputHash == hash && capture(compilation, bindings.paths) == bindings
        }
    }

    data class Insert(val offset: Int, val text: String)

    class Plan(
        val snapshot: ProjectSnapshot,
        val bindings: Bindings,
        val target: JdtJavaJvmIdentity,
        val selectedOrdinal: Int,
        val insertions: Map<Path, List<Insert>>,
    ) {
        val files: Set<Path> get() = bindings.paths
        val edits: List<FileEdit.Modify> get() = insertions.map { (path, inserts) ->
            val text = snapshot.files.single { it.path == path }.content
            FileEdit.Modify(path, inserts.map { TextEdit(TextEdits.rangeForOffset(text, it.offset, 0), it.text) })
        }

        fun verify(
            staged: ProjectSnapshot,
            descriptor: String,
            before: KotlinSavedLocalInitializerAuthority.Compilation,
            after: KotlinSavedLocalInitializerAuthority.Compilation,
        ): Review? {
            val observed = capture(after, files) ?: return null
            val targetAfter = target.copy(descriptor = descriptor)
            fun project(path: Path, range: SourceRange, argument: Boolean = false): SourceRange {
                val edits = insertions[path].orEmpty()
                if (edits.isEmpty()) return range
                val source = snapshot.files.single { it.path == path }.content
                val changed = staged.files.single { it.path == path }.content
                val start = TextEdits.offsetOf(source, range.start)
                val end = TextEdits.offsetOf(source, range.end)
                val newStart = start + edits.filter { it.offset < start ||
                    it.offset == start && (!argument || it.text == ")") }.sumOf { it.text.length }
                val newEnd = end + edits.filter { it.offset < end ||
                    it.offset == end && argument && it.text == ")" }.sumOf { it.text.length }
                return TextEdits.rangeForOffset(changed, newStart, newEnd - newStart)
            }
            val invocations = bindings.invocations.map { original ->
                val isTarget = original.method == target
                original.copy(
                    name = original.name.copy(range = project(original.name.path, original.name.range)),
                    method = if (isTarget) targetAfter else original.method,
                    arguments = original.arguments.map { project(original.name.path, it, argument = true) },
                    argumentTypes = original.argumentTypes.mapIndexed { index, type ->
                        if (isTarget && index == selectedOrdinal) "long" else type
                    },
                    castOperandTypes = original.castOperandTypes.mapIndexed { index, type ->
                        if (isTarget && index == selectedOrdinal) original.argumentTypes[index] else type
                    },
                )
            }.toSet()
            val uses = bindings.uses.map { (location, identity) ->
                location.copy(range = project(location.path, location.range)) to
                    if (identity == target) targetAfter else identity
            }.toSet()
            val references = bindings.references.map { reference ->
                val location = reference.location
                reference.copy(
                    location = location.copy(range = project(location.path, location.range)),
                    method = if (reference.method == target) targetAfter else reference.method,
                )
            }.toSet()
            if (Bindings(files, invocations, uses, references, bindings.downstreamScopes) != observed) return null
            val savedHash = before.javaOutputHash ?: return null
            val stageHash = after.javaOutputHash ?: return null
            return Review(savedHash, stageHash, bindings, observed)
        }
    }

    fun plan(
        snapshot: ProjectSnapshot,
        compilation: KotlinSavedLocalInitializerAuthority.Compilation,
        declarationPath: Path,
        className: String,
        owner: String,
        descriptor: String,
        selectedOrdinal: Int,
        propertyParameter: Boolean,
    ): Plan? {
        val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])${Regex.escape(className)}(?![\\p{L}\\p{M}\\p{N}_])")
        val java = compilation.java.takeIf { it.isNotEmpty() } ?: return null
        val sources = snapshot.trackedFiles.filter { it.languageId == "java" && token.containsMatchIn(it.content) }
        if (sources.isEmpty() || propertyParameter || sources.any { it.path !in compilation.localJavaPaths } ||
            compilation.downstreamScopes.isEmpty() && KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(
                KotlinSavedJvmCompiler.withoutOwnOutputs(snapshot, declarationPath), owner,
            )
        ) return null
        val paths = sources.map { it.path }.toSet()
        val target = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, "<init>", descriptor)
        val bindings = capture(compilation, paths) ?: return null
        val invocations = bindings.invocations.filter { it.method == target }
        val references = bindings.references.filter { it.method == target }
        if ((invocations.isEmpty() && references.isEmpty()) ||
            references.any { it.kind != JdtJavaSemanticMethodReferenceKind.CONSTRUCTOR ||
                it.constructorTarget?.parameterTypes?.getOrNull(selectedOrdinal) !in JAVA_INT_INPUTS } ||
            java.flatMap { it.bindingUses }.any { it.path in paths && it.isClassLiteral && it.jvmIdentity?.ownerBinaryName == owner }
        ) return null
        for (source in sources) {
            val proven = java.flatMap { it.bindingUses }.filter { use ->
                use.path == source.path && !use.recovered && use.simpleName == className &&
                    use.jvmIdentity?.let { it.kind == JdtJavaJvmIdentityKind.TYPE || it.memberName == "<init>" } == true
            }.map { it.sourceRange }.toSet()
            if (token.findAll(source.content).any {
                    TextEdits.rangeForOffset(source.content, it.range.first, className.length) !in proven
                }) return null
        }
        val insertions = invocations.groupBy { it.name.path }.mapValues { (path, calls) ->
            val source = sources.single { it.path == path }.content
            val edits = calls.flatMap { call ->
                val range = call.arguments.getOrNull(selectedOrdinal) ?: return null
                if (call.argumentTypes.getOrNull(selectedOrdinal) !in JAVA_INT_INPUTS) return null
                listOf(Insert(TextEdits.offsetOf(source, range.start), "(long) ("), Insert(TextEdits.offsetOf(source, range.end), ")"))
            }.sortedBy(Insert::offset)
            if (edits.map(Insert::offset).distinct().size != edits.size) return null
            edits
        }
        return Plan(snapshot, bindings, target, selectedOrdinal, insertions)
    }

    private fun capture(compilation: KotlinSavedLocalInitializerAuthority.Compilation, paths: Set<Path>): Bindings? {
        val java = compilation.java.takeIf { it.isNotEmpty() } ?: return null
        if (!compilation.localJavaPaths.containsAll(paths)) return null
        val invocations = java.flatMap { it.invocations }.filter { it.path in paths }.map { call ->
            if (call.evidence != JdtJavaSemanticEvidence.JDT_BINDING || call.methodBindingRecovered || call.callerBindingRecovered)
                return null
            call.binding() ?: return null
        }.toSet()
        val uses = java.flatMap { it.bindingUses }.filter { it.path in paths }.mapNotNull { use ->
            use.jvmIdentity?.let { identity -> SourceLocation(use.path, use.sourceRange) to identity }
        }.toSet()
        val references = java.flatMap { it.methodReferences }.filter { it.path in paths }.map {
            if (it.evidence != JdtJavaSemanticEvidence.JDT_BINDING || it.recovered) return null
            val method = it.methodJvmIdentity ?: return null
            Reference(SourceLocation(it.path, it.sourceRange), method, it.kind, it.constructorTarget)
        }.toSet()
        return Bindings(paths, invocations, uses, references, compilation.downstreamScopes)
    }

    private fun JdtJavaSemanticInvocation.binding(): Invocation? = methodJvmIdentity?.let {
        Invocation(SourceLocation(path, nameRange), it, callerMethodJvmIdentity, argumentRanges, argumentTypes,
            argumentCastOperandTypes)
    }

    private val JAVA_INT_INPUTS = setOf(
        "byte", "short", "char", "int",
        "java.lang.Byte", "java.lang.Short", "java.lang.Character", "java.lang.Integer",
    )
}

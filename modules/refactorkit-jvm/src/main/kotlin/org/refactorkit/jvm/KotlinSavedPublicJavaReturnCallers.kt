package org.refactorkit.jvm

import org.refactorkit.core.FileEdit
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticMethodReferenceKind
import java.nio.file.Path

/** Preserves the original Java result type at direct calls to a Kotlin facade method. */
internal object KotlinSavedPublicJavaReturnCallers {
    private const val OPTIONAL_PREFIX = "java.util.Optional.ofNullable("
    private const val CHECKED_PREFIX = "java.lang.Math.toIntExact("
    private val checkedMethod = method("java.lang.Math", "toIntExact", "(J)I")
    private val longValue = method("java.lang.Integer", "longValue", "()J")
    private val ofNullable = method("java.util.Optional", "ofNullable", "(Ljava/lang/Object;)Ljava/util/Optional;")
    private val map = method("java.util.Optional", "map", "(Ljava/util/function/Function;)Ljava/util/Optional;")
    private val orElse = method("java.util.Optional", "orElse", "(Ljava/lang/Object;)Ljava/lang/Object;")

    private fun method(owner: String, name: String, descriptor: String) =
        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, name, descriptor)

    private fun type(owner: String) =
        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")

    enum class Adapter(val prefix: String, val suffix: String) {
        CHECKED(CHECKED_PREFIX, ")"),
        WIDEN("((long) ", ")"),
        CHECKED_BOXED(OPTIONAL_PREFIX, ").<java.lang.Integer>map(java.lang.Math::toIntExact).orElse(null)"),
        WIDEN_BOXED(OPTIONAL_PREFIX, ").<java.lang.Long>map(java.lang.Integer::longValue).orElse(null)"),
    }

    private data class WrapperEvidence(
        val path: Path,
        val prefix: SourceRange,
        val suffix: SourceRange,
        val invocations: List<KotlinSavedConstructorJavaCallers.Invocation>,
        val uses: Set<JdtJavaJvmIdentity>,
        val reference: KotlinSavedConstructorJavaCallers.Reference? = null,
        val conversion: Pair<SourceLocation, JdtJavaJvmIdentity>? = null,
    ) {
        fun covers(site: SourceLocation, identity: JdtJavaJvmIdentity): Boolean =
            identity in uses && site.path == path && listOf(prefix, suffix).any {
                it.start <= site.range.start && site.range.end <= it.end
            }
    }

    data class Call(val invocation: KotlinSavedConstructorJavaCallers.Invocation, val range: SourceRange)

    data class Insert(val offset: Int, val text: String, val closesWrapper: Boolean = false)

    class Plan(
        private val saved: ProjectSnapshot,
        private val bindings: KotlinSavedConstructorJavaCallers.Bindings,
        private val target: JdtJavaJvmIdentity,
        private val calls: List<Call>,
        private val adapter: Adapter,
        private val insertions: Map<Path, List<Insert>>,
    ) {
        val files: Set<Path> get() = bindings.paths
        val edits: List<FileEdit.Modify> get() = insertions.map { (path, inserts) ->
            val text = saved.files.single { it.path == path }.content
            FileEdit.Modify(path, inserts.map { TextEdit(TextEdits.rangeForOffset(text, it.offset, 0), it.text) })
        }

        fun verify(
            staged: ProjectSnapshot,
            descriptor: String,
            before: KotlinSavedLocalInitializerAuthority.Compilation,
            after: KotlinSavedLocalInitializerAuthority.Compilation,
        ): KotlinSavedConstructorJavaCallers.Review? {
            val observed = KotlinSavedConstructorJavaCallers.capture(after, files) ?: return null
            val targetAfter = target.copy(descriptor = descriptor)
            fun moved(identity: JdtJavaJvmIdentity) = if (identity == target) targetAfter else identity
            fun project(path: Path, range: SourceRange, argument: Boolean = false): SourceRange {
                val edits = insertions[path].orEmpty()
                if (edits.isEmpty()) return range
                val source = saved.files.single { it.path == path }.content
                val changed = staged.files.single { it.path == path }.content
                val start = TextEdits.offsetOf(source, range.start)
                val end = TextEdits.offsetOf(source, range.end)
                val newStart = start + edits.filter { it.offset < start ||
                    it.offset == start && (!argument || it.closesWrapper) }.sumOf { it.text.length }
                val newEnd = end + edits.filter { it.offset < end ||
                    it.offset == end && argument && it.closesWrapper }.sumOf { it.text.length }
                return TextEdits.rangeForOffset(changed, newStart, newEnd - newStart)
            }
            fun location(site: SourceLocation) = site.copy(range = project(site.path, site.range))
            val retainedInvocations = bindings.invocations.map { original ->
                original.copy(name = location(original.name), method = moved(original.method),
                    arguments = original.arguments.map { project(original.name.path, it, argument = true) })
            }.toSet()
            val wrappers = calls.map { call ->
                val path = call.invocation.name.path
                val source = staged.files.single { it.path == path }.content
                wrapperEvidence(adapter, call, source, project(path, call.range))
            }
            val retainedUses = bindings.uses.map { (site, identity) -> location(site) to moved(identity) }.toSet()
            val generatedUses = observed.uses - retainedUses
            if (generatedUses.any { (site, identity) -> wrappers.none { it.covers(site, identity) } } ||
                !generatedUses.containsAll(wrappers.mapNotNull { it.conversion })
            ) return null
            val references = bindings.references.map { it.copy(location = location(it.location)) }.toSet()
            if (observed.invocations != retainedInvocations + wrappers.flatMap { it.invocations } ||
                !observed.uses.containsAll(retainedUses) ||
                observed.references != references + wrappers.mapNotNull { it.reference } ||
                observed.downstreamScopes != bindings.downstreamScopes
            ) return null
            return KotlinSavedConstructorJavaCallers.Review(
                before.javaOutputHash ?: return null, after.javaOutputHash ?: return null, bindings, observed,
            )
        }
    }

    private fun wrapperEvidence(
        adapter: Adapter, call: Call, source: String, argument: SourceRange,
    ): WrapperEvidence {
        val path = call.invocation.name.path
        val prefixStart = TextEdits.offsetOf(source, argument.start) - adapter.prefix.length
        val suffixStart = TextEdits.offsetOf(source, argument.end)
        val prefix = TextEdits.rangeForOffset(source, prefixStart, adapter.prefix.length)
        val suffix = TextEdits.rangeForOffset(source, suffixStart, adapter.suffix.length)
        fun token(text: String, start: Int, fragment: String): SourceRange =
            TextEdits.rangeForOffset(source, start + text.indexOf(fragment), fragment.length)
        fun invocation(name: SourceRange, method: JdtJavaJvmIdentity, argument: SourceRange) =
            KotlinSavedConstructorJavaCallers.Invocation(
                SourceLocation(path, name), method, call.invocation.caller, listOf(argument), emptyList(), emptyList(),
            )
        return when (adapter) {
            Adapter.CHECKED -> WrapperEvidence(path, prefix, suffix,
                listOf(invocation(token(adapter.prefix, prefixStart, "toIntExact"), checkedMethod, argument)),
                setOf(checkedMethod, type("java.lang.Math")))
            Adapter.WIDEN -> WrapperEvidence(path, prefix, suffix, emptyList(), emptySet())
            Adapter.CHECKED_BOXED, Adapter.WIDEN_BOXED -> {
                val checked = adapter == Adapter.CHECKED_BOXED
                val conversion = if (checked) checkedMethod else longValue
                val referenceText = "${conversion.ownerBinaryName}::${conversion.memberName}"
                val referenceLocation = SourceLocation(path, token(adapter.suffix, suffixStart, referenceText))
                val conversionLocation = SourceLocation(path, token(adapter.suffix, suffixStart, conversion.memberName))
                WrapperEvidence(path, prefix, suffix, listOf(
                    invocation(token(adapter.prefix, prefixStart, "ofNullable"), ofNullable, argument),
                    invocation(token(adapter.suffix, suffixStart, "map"), map, referenceLocation.range),
                    invocation(token(adapter.suffix, suffixStart, "orElse"), orElse, token(adapter.suffix, suffixStart, "null")),
                ), setOf(ofNullable, map, orElse, conversion, type("java.util.Optional"),
                    type(conversion.ownerBinaryName), type(if (checked) "java.lang.Integer" else "java.lang.Long")),
                    reference = if (checked) KotlinSavedConstructorJavaCallers.Reference(
                        referenceLocation, conversion, JdtJavaSemanticMethodReferenceKind.STATIC_METHOD, null,
                    ) else null,
                    conversion = conversionLocation to conversion,
                )
            }
        }
    }

    fun plan(
        snapshot: ProjectSnapshot,
        compilation: KotlinSavedLocalInitializerAuthority.Compilation,
        declarationPath: Path,
        target: JdtJavaJvmIdentity,
    ): Plan? {
        if (compilation.downstreamScopes.isEmpty() && KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(
                KotlinSavedJvmCompiler.withoutOwnOutputs(snapshot, declarationPath), target.ownerBinaryName,
            )) return null
        val adapter = when (target.descriptor.substringAfter(')')) {
            "I" -> Adapter.CHECKED
            "J" -> Adapter.WIDEN
            "Ljava/lang/Integer;" -> Adapter.CHECKED_BOXED
            "Ljava/lang/Long;" -> Adapter.WIDEN_BOXED
            else -> return null
        }
        val name = target.memberName
        val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])${Regex.escape(name)}(?![\\p{L}\\p{M}\\p{N}_])")
        val sources = snapshot.trackedFiles.filter { it.languageId == "java" && token.containsMatchIn(it.content) }
        if (sources.isEmpty() || sources.any { it.path !in compilation.localJavaPaths }) return null
        val paths = sources.map { it.path }.toSet()
        val bindings = KotlinSavedConstructorJavaCallers.capture(compilation, paths) ?: return null
        if (bindings.references.any { it.method == target }) return null
        val targetInvocations = bindings.invocations.filter { it.method == target }
        if (targetInvocations.isEmpty()) return null
        val jdt = compilation.java.flatMap { it.invocations }
        val calls = targetInvocations.map { invocation ->
            val site = invocation.name
            val range = jdt.singleOrNull { it.path == site.path && it.nameRange == site.range &&
                it.methodJvmIdentity == target }?.invocationRange ?: return null
            Call(invocation, range)
        }
        for (source in sources) {
            val proven = bindings.uses.filter { (location, identity) -> location.path == source.path &&
                identity.memberName == name }.map { it.first.range }.toSet() +
                bindings.invocations.filter { it.name.path == source.path && it.method.memberName == name }.map { it.name.range }
            if (token.findAll(source.content).any {
                    TextEdits.rangeForOffset(source.content, it.range.first, name.length) !in proven
                }) return null
        }
        if (bindings.uses.any { (site, identity) -> identity == target && calls.none { it.invocation.name == site } })
            return null
        val insertions = calls.groupBy { it.invocation.name.path }.mapValues { (path, sites) ->
            val source = sources.single { it.path == path }.content
            val edits = sites.flatMap { call ->
                listOf(Insert(TextEdits.offsetOf(source, call.range.start), adapter.prefix),
                    Insert(TextEdits.offsetOf(source, call.range.end), adapter.suffix, closesWrapper = true))
            }.sortedBy(Insert::offset)
            if (edits.map(Insert::offset).distinct().size != edits.size) return null
            edits
        }
        return Plan(snapshot, bindings, target, calls, adapter, insertions)
    }
}

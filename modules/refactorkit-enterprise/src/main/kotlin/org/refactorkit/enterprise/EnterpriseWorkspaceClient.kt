package org.refactorkit.enterprise

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import org.refactorkit.core.TextEdit
import java.io.Closeable
import java.nio.file.Path

data class EnterpriseResolvedBean(
    val declaration: EnterpriseBeanDeclaration,
    val dependencies: List<String>,
    val consumers: List<String>,
)

data class EnterpriseResolvedInjection(
    val point: EnterpriseInjectionPoint,
    val candidateBeanNames: List<String>,
    val status: String, // "SATISFIED" | "AMBIGUOUS" | "UNSATISFIED" | "EXTERNAL_OR_OPTIONAL"
)

data class EnterpriseConfigProfileValue(
    val profile: String,
    val value: String,
    val file: Path,
    val range: SourceRange,
)

data class EnterpriseResolvedConfigProperty(
    val canonicalKey: String,
    val displayKey: String,
    val declaredType: String?,
    val ownerClass: String?,
    val javaFieldLocation: SourceLocation?,
    val valueAnnotationCount: Int,
    val profileValues: List<EnterpriseConfigProfileValue>,
    val typeMismatchWarning: String?,
)

data class EnterpriseWorkspaceModel(
    val frameworks: List<String>,
    val serverPort: Int,
    val contextPath: String,
    val beans: List<EnterpriseResolvedBean>,
    val injections: List<EnterpriseResolvedInjection>,
    val endpoints: List<EnterpriseEndpoint>,
    val configProperties: List<EnterpriseResolvedConfigProperty>,
    val inspections: List<Diagnostic>,
)

enum class ConfigOccurrenceKind {
    PROPERTIES_KEY,
    YAML_LEAF_KEY,
    JAVA_CONFIG_FIELD,
    JAVA_VALUE_REF,
    PLACEHOLDER_REF,
}

data class ConfigKeyOccurrence(
    val kind: ConfigOccurrenceKind,
    val canonicalKey: String,
    val rawKey: String,
    val file: Path,
    val range: SourceRange,
    val isDeclaration: Boolean,
    val detail: String? = null,
    val yamlEntry: YamlConfigEntry? = null,
)

/**
 * Workspace-scoped Enterprise JVM & Configuration semantic index spanning
 * `.java`, `.kt`, `.properties`, `.yml`, and `.yaml` with bounded in-memory
 * unsaved buffer overlays (`syncDocument`).
 */
class EnterpriseWorkspaceClient(
    val workspaceRoot: Path,
) : Closeable {
    private val lock = Any()
    private val documents = LinkedHashMap<Path, String>()
    private val propsCache = HashMap<Path, Pair<Int, PropertiesDocumentAst>>()
    private val yamlCache = HashMap<Path, Pair<Int, YamlDocumentAst>>()
    private val jvmCache = HashMap<Path, Pair<Int, JvmCompilationUnitEnterpriseAst>>()
    @Volatile
    private var closed = false

    fun isAlive(): Boolean = !closed

    override fun close() {
        synchronized(lock) {
            closed = true
            documents.clear()
            propsCache.clear()
            yamlCache.clear()
            jvmCache.clear()
        }
    }

    fun syncDocument(relativePath: Path, content: String) {
        val norm = relativePath.normalize()
        synchronized(lock) {
            val prev = documents.put(norm, content)
            if (prev != content) {
                propsCache.remove(norm)
                yamlCache.remove(norm)
                jvmCache.remove(norm)
            }
        }
    }

    fun inspectModel(): EnterpriseWorkspaceModel = synchronized(lock) {
        buildWorkspaceModelLocked()
    }

    fun diagnostics(
        relativePath: Path? = null,
        languageFilter: String? = null,
    ): List<Diagnostic> = synchronized(lock) {
        val model = buildWorkspaceModelLocked()
        val normTarget = relativePath?.normalize()
        model.inspections.filter { diag ->
            val locPath = diag.location?.path?.normalize()
            val pathOk = normTarget == null || locPath == normTarget
            val langOk = languageFilter == null || (locPath != null && matchesLanguageFilter(locPath, languageFilter))
            pathOk && langOk
        }
    }

    fun documentSymbols(relativePath: Path): List<StdioLspClient.LspDocumentSymbol> = synchronized(lock) {
        val norm = relativePath.normalize()
        when {
            isPropertiesPath(norm) -> {
                val ast = getPropsAstLocked(norm) ?: return@synchronized emptyList()
                ast.entries.map { entry ->
                    StdioLspClient.LspDocumentSymbol(
                        name = entry.key,
                        kind = "property",
                        detail = entry.value.take(64),
                        range = entry.fullRange,
                        selectionRange = entry.keyRange,
                        children = emptyList(),
                    )
                }
            }
            isYamlPath(norm) -> {
                val ast = getYamlAstLocked(norm) ?: return@synchronized emptyList()
                buildYamlSymbolTree(ast.entries)
            }
            else -> emptyList()
        }
    }

    fun workspaceSymbols(
        query: String,
        languageFilter: String? = null,
    ): List<StdioLspClient.LspWorkspaceSymbol> = synchronized(lock) {
        val needle = query.trim().lowercase()
        val out = ArrayList<StdioLspClient.LspWorkspaceSymbol>()

        for (path in documents.keys) {
            if (isPropertiesPath(path) && (languageFilter == null || languageFilter == "properties")) {
                val ast = getPropsAstLocked(path) ?: continue
                for (entry in ast.entries) {
                    if (needle.isEmpty() || entry.key.lowercase().contains(needle)) {
                        out.add(
                            StdioLspClient.LspWorkspaceSymbol(
                                name = entry.key,
                                kind = "property",
                                containerName = "${path.fileName} (${ast.profile})",
                                location = SourceLocation(path, entry.keyRange),
                            ),
                        )
                    }
                }
            } else if (isYamlPath(path) && (languageFilter == null || languageFilter == "yaml")) {
                val ast = getYamlAstLocked(path) ?: continue
                for (entry in ast.entries) {
                    if (!entry.isContainer && (needle.isEmpty() || entry.dottedKey.lowercase().contains(needle))) {
                        out.add(
                            StdioLspClient.LspWorkspaceSymbol(
                                name = entry.dottedKey,
                                kind = "property",
                                containerName = "${path.fileName} (${entry.profile})",
                                location = SourceLocation(path, entry.leafKeyRange),
                            ),
                        )
                    }
                }
            }
        }

        // Also surface Spring/Jakarta endpoints & beans when searching across enterprise config
        val model = buildWorkspaceModelLocked()
        for (ep in model.endpoints) {
            val label = "${ep.httpMethod} ${ep.fullPath}"
            if (needle.isEmpty() || label.lowercase().contains(needle) || ep.handlerMethod.lowercase().contains(needle)) {
                out.add(
                    StdioLspClient.LspWorkspaceSymbol(
                        name = label,
                        kind = "method",
                        containerName = ep.controllerClass,
                        location = SourceLocation(ep.file, ep.selectionRange),
                    ),
                )
            }
        }

        out.distinctBy {
            listOf(ProtocolPath.serialize(it.location.path), it.name, it.location.range.start.line)
        }.take(200)
    }

    fun definition(relativePath: Path, position: SourcePosition): List<SourceLocation> = synchronized(lock) {
        val norm = relativePath.normalize()
        val canonicalKey = resolveCanonicalConfigKeyAtCursorLocked(norm, position) ?: return@synchronized emptyList()
        val all = findConfigKeyOccurrencesLocked(canonicalKey)
        val javaFieldDecls = all.filter { it.kind == ConfigOccurrenceKind.JAVA_CONFIG_FIELD }
        val configFileDecls = all.filter {
            it.kind == ConfigOccurrenceKind.PROPERTIES_KEY || it.kind == ConfigOccurrenceKind.YAML_LEAF_KEY
        }
        val chosen = when {
            (isPropertiesPath(norm) || isYamlPath(norm)) && javaFieldDecls.isNotEmpty() -> {
                // If cursor is on a `${placeholder}` inside .properties/.yml, jump to the config value declaration first!
                val onPlaceholder = all.any {
                    it.kind == ConfigOccurrenceKind.PLACEHOLDER_REF &&
                        it.file == norm &&
                        ConfigLineIndex.contains(it.range, position)
                }
                if (onPlaceholder && configFileDecls.isNotEmpty()) configFileDecls else javaFieldDecls
            }
            configFileDecls.isNotEmpty() -> configFileDecls
            else -> javaFieldDecls
        }
        chosen.map { SourceLocation(it.file, it.range) }
    }

    fun typeDefinition(relativePath: Path, position: SourcePosition): List<SourceLocation> = synchronized(lock) {
        val norm = relativePath.normalize()
        val canonicalKey = resolveCanonicalConfigKeyAtCursorLocked(norm, position) ?: return@synchronized emptyList()
        val javaFields = findConfigKeyOccurrencesLocked(canonicalKey)
            .filter { it.kind == ConfigOccurrenceKind.JAVA_CONFIG_FIELD }
        (javaFields.ifEmpty { null })?.map { SourceLocation(it.file, it.range) } ?: definition(norm, position)
    }

    fun implementation(relativePath: Path, position: SourcePosition): List<SourceLocation> = synchronized(lock) {
        val norm = relativePath.normalize()
        val canonicalKey = resolveCanonicalConfigKeyAtCursorLocked(norm, position) ?: return@synchronized emptyList()
        val all = findConfigKeyOccurrencesLocked(canonicalKey)
        val configDecls = all.filter {
            it.kind == ConfigOccurrenceKind.PROPERTIES_KEY || it.kind == ConfigOccurrenceKind.YAML_LEAF_KEY
        }
        val jvmConsumers = all.filter {
            it.kind == ConfigOccurrenceKind.JAVA_CONFIG_FIELD || it.kind == ConfigOccurrenceKind.JAVA_VALUE_REF
        }
        val chosen = if (isPropertiesPath(norm) || isYamlPath(norm)) jvmConsumers.ifEmpty { configDecls } else configDecls
        chosen.map { SourceLocation(it.file, it.range) }
    }

    fun references(
        relativePath: Path,
        position: SourcePosition,
        includeDeclaration: Boolean,
    ): List<SourceLocation> = synchronized(lock) {
        val norm = relativePath.normalize()
        val canonicalKey = resolveCanonicalConfigKeyAtCursorLocked(norm, position) ?: return@synchronized emptyList()
        findConfigKeyOccurrencesLocked(canonicalKey)
            .filter { includeDeclaration || !it.isDeclaration }
            .map { SourceLocation(it.file, it.range) }
    }

    fun callHierarchy(
        relativePath: Path,
        position: SourcePosition,
        direction: String,
    ): StdioLspClient.LspCallHierarchyResult = synchronized(lock) {
        val norm = relativePath.normalize()
        val canonicalKey = resolveCanonicalConfigKeyAtCursorLocked(norm, position)
            ?: return@synchronized StdioLspClient.LspCallHierarchyResult(null, emptyList(), emptyList())
        val occs = findConfigKeyOccurrencesLocked(canonicalKey)
        val primary = occs.firstOrNull { it.isDeclaration } ?: occs.firstOrNull()
            ?: return@synchronized StdioLspClient.LspCallHierarchyResult(null, emptyList(), emptyList())

        val targetNode = StdioLspClient.LspCallHierarchyNode(
            name = canonicalKey,
            kind = "property",
            detail = primary.detail,
            file = primary.file,
            range = primary.range,
            selectionRange = primary.range,
        )
        val incoming = ArrayList<StdioLspClient.LspCallHierarchyEdge>()
        if (direction != "outgoing") {
            for (occ in occs.filter { !it.isDeclaration }) {
                val node = StdioLspClient.LspCallHierarchyNode(
                    name = occ.detail ?: occ.rawKey,
                    kind = if (occ.kind == ConfigOccurrenceKind.JAVA_VALUE_REF) "field" else "property",
                    detail = ProtocolPath.serialize(occ.file),
                    file = occ.file,
                    range = occ.range,
                    selectionRange = occ.range,
                )
                incoming.add(StdioLspClient.LspCallHierarchyEdge(node, listOf(occ.range)))
            }
        }
        StdioLspClient.LspCallHierarchyResult(targetNode, incoming, emptyList())
    }

    fun hover(relativePath: Path, position: SourcePosition): StdioLspClient.LspHoverResult? = synchronized(lock) {
        val norm = relativePath.normalize()
        val hit = resolveConfigKeyAndRangeAtCursorLocked(norm, position) ?: return@synchronized null
        val (canonicalKey, range) = hit
        val model = buildWorkspaceModelLocked()
        val prop = model.configProperties.firstOrNull { it.canonicalKey == canonicalKey }
        val occs = findConfigKeyOccurrencesLocked(canonicalKey)

        val md = buildString {
            append("**Configuration Property** `").append(canonicalKey).append("`")
            if (prop?.declaredType != null) {
                append(" (`").append(prop.declaredType).append("`)")
            }
            append("\n\n")
            if (prop?.ownerClass != null && prop.javaFieldLocation != null) {
                append("- **Bound `@ConfigurationProperties`:** `")
                    .append(prop.ownerClass).append("` (`")
                    .append(ProtocolPath.serialize(prop.javaFieldLocation.path)).append("`)\n")
            }
            if ((prop?.valueAnnotationCount ?: 0) > 0) {
                append("- **`@Value` / `@ConfigProperty` consumers:** ").append(prop!!.valueAnnotationCount).append("\n")
            }
            val values = prop?.profileValues.orEmpty()
            if (values.isNotEmpty()) {
                append("- **Profile values:**\n")
                for (pv in values.take(6)) {
                    append("  - `[").append(pv.profile).append("]` `").append(pv.value)
                        .append("` *(").append(ProtocolPath.serialize(pv.file)).append(")*\n")
                }
            } else if (occs.isEmpty()) {
                append("*(No profile values declared in workspace)*")
            }
            if (prop?.typeMismatchWarning != null) {
                append("\n> Warning: ").append(prop.typeMismatchWarning)
            }
        }.trim()

        StdioLspClient.LspHoverResult(markdown = md, range = range)
    }

    fun completion(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String?,
    ): StdioLspClient.LspCompletionResult = synchronized(lock) {
        val _unused = triggerCharacter
        val norm = relativePath.normalize()
        if (!isPropertiesPath(norm) && !isYamlPath(norm)) {
            return@synchronized StdioLspClient.LspCompletionResult(false, emptyList())
        }
        val text = documents[norm] ?: return@synchronized StdioLspClient.LspCompletionResult(false, emptyList())
        val idx = ConfigLineIndex(text)
        val cursorOffset = idx.offsetAt(position)
        val lineStart = idx.lineStartOffset(position.line)
        val linePrefix = text.substring(lineStart, cursorOffset)

        val model = buildWorkspaceModelLocked()
        val insidePlaceholder = Regex("""\$\{[A-Za-z0-9_.-]*$""").containsMatchIn(linePrefix)

        val allKnownKeys = LinkedHashMap<String, Pair<String, String?>>() // key -> (detail, doc)
        for (cp in model.configProperties) {
            val detail = buildString {
                if (cp.declaredType != null) append(cp.declaredType)
                if (cp.ownerClass != null) {
                    if (isNotEmpty()) append(" · ")
                    append(cp.ownerClass)
                }
            }.ifEmpty { "Workspace configuration property" }
            val doc = cp.profileValues.firstOrNull()?.let { "Default/active value: `${it.value}` (${it.profile})" }
            allKnownKeys[cp.canonicalKey] = detail to doc
        }
        for ((stdKey, stdDesc) in STANDARD_SPRING_BOOT_PROPERTIES) {
            allKnownKeys.putIfAbsent(stdKey, stdDesc to "Standard Spring Boot property `$stdKey`")
        }

        if (insidePlaceholder || isPropertiesPath(norm)) {
            val items = allKnownKeys.entries.sortedBy { it.key }.map { (key, info) ->
                val (detail, doc) = info
                val insert = if (insidePlaceholder) key else if (linePrefix.contains('=') || linePrefix.contains(':')) key else "$key="
                StdioLspClient.LspCompletionItem(
                    label = key,
                    kind = "property",
                    detail = detail,
                    documentation = doc,
                    insertText = insert,
                    filterText = key,
                    sortText = "0_$key",
                    replaceRange = null,
                )
            }
            return@synchronized StdioLspClient.LspCompletionResult(false, items)
        }

        // YAML key completion aware of current parent indentation prefix
        val yamlAst = getYamlAstLocked(norm)
        val currentIndent = linePrefix.takeWhile { it == ' ' }.length
        val parentEntry = yamlAst?.entries
            ?.filter { it.fullLineRange.start.line < position.line && it.isContainer && it.indent < currentIndent }
            ?.lastOrNull()
        val parentPrefix = parentEntry?.canonicalKey?.let { "$it." }.orEmpty()

        val items = allKnownKeys.entries
            .filter { parentPrefix.isEmpty() || it.key.startsWith(parentPrefix) }
            .map { (fullKey, info) ->
                val remainder = fullKey.removePrefix(parentPrefix)
                val nextSeg = remainder.substringBefore('.')
                val isLeaf = !remainder.contains('.')
                val (detail, doc) = info
                Triple(nextSeg, isLeaf, fullKey to (detail to doc))
            }
            .distinctBy { it.first }
            .sortedBy { it.first }
            .map { (seg, isLeaf, meta) ->
                val (fullKey, info) = meta
                val (detail, doc) = info
                StdioLspClient.LspCompletionItem(
                    label = seg,
                    kind = if (isLeaf) "property" else "module",
                    detail = if (isLeaf) "$detail ($fullKey)" else "Configuration group ($parentPrefix$seg.*)",
                    documentation = doc,
                    insertText = if (linePrefix.contains(':')) seg else if (isLeaf) "$seg: " else "$seg:",
                    filterText = "$seg $fullKey",
                    sortText = "0_$seg",
                    replaceRange = null,
                )
            }

        StdioLspClient.LspCompletionResult(false, items)
    }

    fun signatureHelp(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String?,
    ): StdioLspClient.LspSignatureHelpResult? {
        val _u1 = relativePath
        val _u2 = position
        val _u3 = triggerCharacter
        return null
    }

    fun codeActions(
        relativePath: Path,
        range: SourceRange,
        diagnostics: List<StdioLspClient.LspDiagnosticInput>,
        only: List<String>? = null,
    ): List<StdioLspClient.LspCodeAction> = synchronized(lock) {
        val _u1 = range
        val _u2 = diagnostics
        val norm = relativePath.normalize()
        val text = documents[norm] ?: return@synchronized emptyList()
        val allowOrganize = only == null || only.any { it == "source" || it.startsWith("source.") }
        if (allowOrganize && isPropertiesPath(norm)) {
            val sorted = PropertiesSemanticParser.organizePropertiesKeys(norm, text)
            if (sorted != null && sorted != text) {
                val endPos = ConfigLineIndex(text).positionAt(text.length)
                return@synchronized listOf(
                    StdioLspClient.LspCodeAction(
                        title = "Sort .properties configuration keys alphabetically",
                        kind = "source.organizeImports",
                        isPreferred = true,
                        edits = listOf(
                            StdioLspClient.LspFileTextEdits(
                                norm,
                                listOf(TextEdit(SourceRange(SourcePosition(0, 0), endPos), sorted)),
                            ),
                        ),
                    ),
                )
            }
        }
        emptyList()
    }

    internal fun resolveOccurrencesForRename(
        relativePath: Path?,
        position: SourcePosition?,
        explicitKey: String?,
    ): Pair<String, List<ConfigKeyOccurrence>>? = synchronized(lock) {
        val canonicalKey = when {
            !explicitKey.isNullOrBlank() -> PropertiesSemanticParser.canonicalizeConfigKey(explicitKey)
            relativePath != null && position != null ->
                resolveCanonicalConfigKeyAtCursorLocked(relativePath.normalize(), position)
            else -> null
        } ?: return@synchronized null

        val occs = findConfigKeyOccurrencesLocked(canonicalKey)
        if (occs.isEmpty()) return@synchronized null
        canonicalKey to occs
    }

    // ── Model Assembly & Inspection Engine ───────────────────────────────────

    private fun buildWorkspaceModelLocked(): EnterpriseWorkspaceModel {
        val frameworks = LinkedHashSet<String>()
        val allBeans = ArrayList<EnterpriseBeanDeclaration>()
        val allInjections = ArrayList<EnterpriseInjectionPoint>()
        val allEndpoints = ArrayList<EnterpriseEndpoint>()
        val allConfigFields = ArrayList<EnterpriseConfigFieldBinding>()
        val allValueRefs = ArrayList<EnterpriseValueAnnotationRef>()
        val workspaceTypes = HashSet<String>()
        val inspections = ArrayList<Diagnostic>()

        val profileValuesByKey = LinkedHashMap<String, MutableList<EnterpriseConfigProfileValue>>()
        val allPlaceholders = ArrayList<Pair<Path, ConfigPlaceholderRef>>()

        for (path in documents.keys) {
            when {
                EnterpriseJvmScanner.isJvmSourcePath(path) -> {
                    val jvm = getJvmAstLocked(path) ?: continue
                    frameworks.addAll(jvm.detectedFrameworks)
                    workspaceTypes.addAll(jvm.declaredWorkspaceTypes)
                    allBeans.addAll(jvm.beans)
                    allInjections.addAll(jvm.injectionPoints)
                    allEndpoints.addAll(jvm.endpoints)
                    allConfigFields.addAll(jvm.configFields)
                    allValueRefs.addAll(jvm.valueRefs)
                }
                isPropertiesPath(path) -> {
                    val props = getPropsAstLocked(path) ?: continue
                    inspections.addAll(props.parseDiagnostics)
                    for (entry in props.entries) {
                        profileValuesByKey.getOrPut(entry.canonicalKey) { ArrayList() }.add(
                            EnterpriseConfigProfileValue(props.profile, entry.value, path, entry.keyRange),
                        )
                        entry.placeholders.forEach { allPlaceholders.add(path to it) }
                    }
                }
                isYamlPath(path) -> {
                    val yaml = getYamlAstLocked(path) ?: continue
                    inspections.addAll(yaml.parseDiagnostics)
                    for (entry in yaml.entries) {
                        if (!entry.isContainer && entry.scalarValue != null) {
                            profileValuesByKey.getOrPut(entry.canonicalKey) { ArrayList() }.add(
                                EnterpriseConfigProfileValue(entry.profile, entry.scalarValue, path, entry.leafKeyRange),
                            )
                            entry.placeholders.forEach { allPlaceholders.add(path to it) }
                        }
                    }
                }
            }
        }

        // 1. Resolve Dependency Injection Graph
        val outgoingDepsByClass = HashMap<String, MutableSet<String>>()
        val incomingConsumersByBean = HashMap<String, MutableSet<String>>()
        val constructorGraph = HashMap<String, MutableSet<String>>() // ownerClass -> targetBeanOwnerClasses

        val resolvedInjections = allInjections.map { pt ->
            val typeCandidates = allBeans.filter { bean ->
                bean.declaredTypeSimple == pt.targetTypeSimple || pt.targetTypeSimple in bean.supertypesSimple
            }
            val qualCandidates = if (!pt.qualifier.isNullOrBlank()) {
                typeCandidates.filter { pt.qualifier in it.qualifiers || it.beanName == pt.qualifier }
            } else {
                typeCandidates
            }
            val effective = if (qualCandidates.size > 1 && qualCandidates.count { it.isPrimary } == 1) {
                qualCandidates.filter { it.isPrimary }
            } else {
                qualCandidates
            }

            val status = when {
                effective.size == 1 -> {
                    val targetBean = effective.single()
                    outgoingDepsByClass.getOrPut(pt.ownerClass) { LinkedHashSet() }.add(targetBean.beanName)
                    incomingConsumersByBean.getOrPut(targetBean.beanName) { LinkedHashSet() }.add(pt.ownerClass)
                    if (pt.isConstructorInjection && targetBean.ownerClass != pt.ownerClass) {
                        constructorGraph.getOrPut(pt.ownerClass) { LinkedHashSet() }.add(targetBean.ownerClass)
                    }
                    "SATISFIED"
                }
                effective.size > 1 -> {
                    effective.forEach { b ->
                        outgoingDepsByClass.getOrPut(pt.ownerClass) { LinkedHashSet() }.add(b.beanName)
                    }
                    val names = effective.joinToString(", ") { "'${it.beanName}' (${it.declaredTypeSimple})" }
                    inspections.add(
                        Diagnostic(
                            message = "Ambiguous dependency injection for '${pt.targetTypeSimple}' in ${pt.ownerClass}.${pt.memberName}: multiple beans match ($names) without @Primary or @Qualifier",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(pt.file, pt.range),
                            code = "enterprise.ambiguous-bean",
                        ),
                    )
                    "AMBIGUOUS"
                }
                !pt.optional && pt.targetTypeSimple in workspaceTypes -> {
                    inspections.add(
                        Diagnostic(
                            message = "Unsatisfied workspace dependency '${pt.targetTypeSimple}' in ${pt.ownerClass}.${pt.memberName}: no @Component/@Service/@Bean implementation found",
                            severity = Diagnostic.Severity.WARNING,
                            location = SourceLocation(pt.file, pt.range),
                            code = "enterprise.unsatisfied-bean",
                        ),
                    )
                    "UNSATISFIED"
                }
                else -> "EXTERNAL_OR_OPTIONAL"
            }

            EnterpriseResolvedInjection(
                point = pt,
                candidateBeanNames = effective.map { it.beanName },
                status = status,
            )
        }

        // Detect constructor-injection cycles (`A -> B -> A`)
        val reportedCycleEdges = HashSet<String>()
        for (startClass in constructorGraph.keys) {
            val cyclePath = findCycleFrom(startClass, constructorGraph)
            if (cyclePath != null) {
                val cycleKey = cyclePath.dropLast(1).sorted().joinToString("->")
                if (reportedCycleEdges.add(cycleKey)) {
                    val bean = allBeans.firstOrNull { it.ownerClass == startClass }
                    if (bean != null) {
                        inspections.add(
                            Diagnostic(
                                message = "Circular constructor bean dependency: ${cyclePath.joinToString(" -> ")}",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(bean.file, bean.selectionRange),
                                code = "enterprise.circular-bean-dependency",
                            ),
                        )
                    }
                }
            }
        }

        val resolvedBeans = allBeans.map { b ->
            val deps = if (b.factoryMethod == null) {
                outgoingDepsByClass[b.ownerClass]?.toList().orEmpty()
            } else {
                emptyList()
            }
            val consumers = incomingConsumersByBean[b.beanName]?.toList().orEmpty()
            EnterpriseResolvedBean(b, deps, consumers)
        }

        // 2. Duplicate HTTP route inspection
        val endpointsByRouteShape = allEndpoints.groupBy { ep ->
            val shape = ep.fullPath.replace(Regex("""\{[^}]+\}"""), "{}")
            "${ep.httpMethod} $shape"
        }
        for ((routeShape, group) in endpointsByRouteShape) {
            if (group.size > 1) {
                for (ep in group.drop(1)) {
                    val first = group.first()
                    inspections.add(
                        Diagnostic(
                            message = "Duplicate HTTP endpoint '$routeShape' (also mapped by ${first.controllerClass}.${first.handlerMethod})",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(ep.file, ep.selectionRange),
                            code = "enterprise.duplicate-endpoint",
                        ),
                    )
                }
            }
        }

        // 3. Correlate Configuration Properties + Type-Mismatch & Placeholder Validation
        val allCanonicalKeys = LinkedHashSet<String>()
        allConfigFields.forEach { allCanonicalKeys.add(it.canonicalKey) }
        allValueRefs.forEach { allCanonicalKeys.add(it.canonicalKey) }
        profileValuesByKey.keys.forEach { allCanonicalKeys.add(it) }

        val declaredKeySet = profileValuesByKey.keys
        for ((pFile, ph) in allPlaceholders) {
            val phCanon = PropertiesSemanticParser.canonicalizeConfigKey(ph.key)
            val isEnvLike = ph.key.all { it.isUpperCase() || it.isDigit() || it == '_' }
            if (ph.defaultValue == null && !isEnvLike && phCanon !in declaredKeySet) {
                inspections.add(
                    Diagnostic(
                        message = "Placeholder '\${${ph.key}}' has no default and is not declared in workspace configuration files",
                        severity = Diagnostic.Severity.WARNING,
                        location = SourceLocation(pFile, ph.keyRange),
                        code = "config.unresolved-placeholder",
                    ),
                )
            }
        }

        val resolvedConfigProps = allCanonicalKeys.sorted().map { canon ->
            val field = allConfigFields.firstOrNull { it.canonicalKey == canon }
            val vRefs = allValueRefs.filter { it.canonicalKey == canon }
            val pVals = profileValuesByKey[canon].orEmpty()
            var mismatchWarning: String? = null

            if (field != null) {
                for (pv in pVals) {
                    if (pv.value.contains("\${")) continue
                    val mismatch = validateScalarAgainstJavaType(field.declaredType, pv.value)
                    if (mismatch != null) {
                        mismatchWarning = mismatch
                        inspections.add(
                            Diagnostic(
                                message = "Configuration property '$canon' expects ${field.declaredType} (${field.ownerClass}.${field.fieldName}), got '${pv.value}' ($mismatch)",
                                severity = Diagnostic.Severity.WARNING,
                                location = SourceLocation(pv.file, pv.range),
                                code = "config.type-mismatch",
                            ),
                        )
                    }
                }
            }

            EnterpriseResolvedConfigProperty(
                canonicalKey = canon,
                displayKey = field?.canonicalKey ?: vRefs.firstOrNull()?.rawKey ?: canon,
                declaredType = field?.declaredType,
                ownerClass = field?.ownerClass ?: vRefs.firstOrNull()?.ownerClass,
                javaFieldLocation = field?.let { SourceLocation(it.file, it.range) },
                valueAnnotationCount = vRefs.size,
                profileValues = pVals,
                typeMismatchWarning = mismatchWarning,
            )
        }

        val portStr = listOf("server.port", "micronaut.server.port", "quarkus.http.port")
            .firstNotNullOfOrNull { key ->
                profileValuesByKey[key]?.firstOrNull { it.profile == "default" }?.value
                    ?: profileValuesByKey[key]?.firstOrNull()?.value
            }
        val serverPort = portStr?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8080
        val contextPath = profileValuesByKey["server.servlet.context-path"]
            ?.firstOrNull()?.value?.trim()?.takeIf { it.startsWith("/") }.orEmpty()

        return EnterpriseWorkspaceModel(
            frameworks = frameworks.toList(),
            serverPort = serverPort,
            contextPath = contextPath,
            beans = resolvedBeans,
            injections = resolvedInjections,
            endpoints = allEndpoints,
            configProperties = resolvedConfigProps,
            inspections = inspections,
        )
    }

    private fun resolveCanonicalConfigKeyAtCursorLocked(path: Path, pos: SourcePosition): String? =
        resolveConfigKeyAndRangeAtCursorLocked(path, pos)?.first

    private fun resolveConfigKeyAndRangeAtCursorLocked(
        path: Path,
        pos: SourcePosition,
    ): Pair<String, SourceRange>? {
        if (isPropertiesPath(path)) {
            val ast = getPropsAstLocked(path) ?: return null
            for (entry in ast.entries) {
                for (ph in entry.placeholders) {
                    if (ConfigLineIndex.contains(ph.keyRange, pos)) {
                        return PropertiesSemanticParser.canonicalizeConfigKey(ph.key) to ph.keyRange
                    }
                }
                if (ConfigLineIndex.contains(entry.fullRange, pos)) {
                    return entry.canonicalKey to entry.keyRange
                }
            }
            return null
        }

        if (isYamlPath(path)) {
            val ast = getYamlAstLocked(path) ?: return null
            for (entry in ast.entries) {
                for (ph in entry.placeholders) {
                    if (ConfigLineIndex.contains(ph.keyRange, pos)) {
                        return PropertiesSemanticParser.canonicalizeConfigKey(ph.key) to ph.keyRange
                    }
                }
                if (!entry.isContainer && ConfigLineIndex.contains(entry.fullLineRange, pos)) {
                    return entry.canonicalKey to entry.leafKeyRange
                }
            }
            return null
        }

        if (EnterpriseJvmScanner.isJvmSourcePath(path)) {
            val jvm = getJvmAstLocked(path) ?: return null
            for (cf in jvm.configFields) {
                if (ConfigLineIndex.contains(cf.range, pos)) {
                    return cf.canonicalKey to cf.range
                }
            }
            for (vr in jvm.valueRefs) {
                if (ConfigLineIndex.contains(vr.keyRange, pos)) {
                    return vr.canonicalKey to vr.keyRange
                }
            }
        }
        return null
    }

    private fun findConfigKeyOccurrencesLocked(canonicalKey: String): List<ConfigKeyOccurrence> {
        val out = ArrayList<ConfigKeyOccurrence>()
        for (path in documents.keys) {
            when {
                EnterpriseJvmScanner.isJvmSourcePath(path) -> {
                    val jvm = getJvmAstLocked(path) ?: continue
                    for (cf in jvm.configFields) {
                        if (cf.canonicalKey == canonicalKey) {
                            out.add(
                                ConfigKeyOccurrence(
                                    kind = ConfigOccurrenceKind.JAVA_CONFIG_FIELD,
                                    canonicalKey = canonicalKey,
                                    rawKey = cf.fieldName,
                                    file = path,
                                    range = cf.range,
                                    isDeclaration = true,
                                    detail = "${cf.ownerClass}.${cf.fieldName}: ${cf.declaredType}",
                                ),
                            )
                        }
                    }
                    for (vr in jvm.valueRefs) {
                        if (vr.canonicalKey == canonicalKey) {
                            out.add(
                                ConfigKeyOccurrence(
                                    kind = ConfigOccurrenceKind.JAVA_VALUE_REF,
                                    canonicalKey = canonicalKey,
                                    rawKey = vr.rawKey,
                                    file = path,
                                    range = vr.keyRange,
                                    isDeclaration = false,
                                    detail = "@Value in ${vr.ownerClass}",
                                ),
                            )
                        }
                    }
                }
                isPropertiesPath(path) -> {
                    val ast = getPropsAstLocked(path) ?: continue
                    for (entry in ast.entries) {
                        if (entry.canonicalKey == canonicalKey) {
                            out.add(
                                ConfigKeyOccurrence(
                                    kind = ConfigOccurrenceKind.PROPERTIES_KEY,
                                    canonicalKey = canonicalKey,
                                    rawKey = entry.key,
                                    file = path,
                                    range = entry.keyRange,
                                    isDeclaration = true,
                                    detail = "${entry.key}=${entry.value}",
                                ),
                            )
                        }
                        for (ph in entry.placeholders) {
                            if (PropertiesSemanticParser.canonicalizeConfigKey(ph.key) == canonicalKey) {
                                out.add(
                                    ConfigKeyOccurrence(
                                        kind = ConfigOccurrenceKind.PLACEHOLDER_REF,
                                        canonicalKey = canonicalKey,
                                        rawKey = ph.key,
                                        file = path,
                                        range = ph.keyRange,
                                        isDeclaration = false,
                                        detail = "\${${ph.key}}",
                                    ),
                                )
                            }
                        }
                    }
                }
                isYamlPath(path) -> {
                    val ast = getYamlAstLocked(path) ?: continue
                    for (entry in ast.entries) {
                        if (!entry.isContainer && entry.canonicalKey == canonicalKey) {
                            out.add(
                                ConfigKeyOccurrence(
                                    kind = ConfigOccurrenceKind.YAML_LEAF_KEY,
                                    canonicalKey = canonicalKey,
                                    rawKey = entry.dottedKey,
                                    file = path,
                                    range = entry.leafKeyRange,
                                    isDeclaration = true,
                                    detail = "${entry.dottedKey}: ${entry.scalarValue.orEmpty()}",
                                    yamlEntry = entry,
                                ),
                            )
                        }
                        for (ph in entry.placeholders) {
                            if (PropertiesSemanticParser.canonicalizeConfigKey(ph.key) == canonicalKey) {
                                out.add(
                                    ConfigKeyOccurrence(
                                        kind = ConfigOccurrenceKind.PLACEHOLDER_REF,
                                        canonicalKey = canonicalKey,
                                        rawKey = ph.key,
                                        file = path,
                                        range = ph.keyRange,
                                        isDeclaration = false,
                                        detail = "\${${ph.key}}",
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    private fun validateScalarAgainstJavaType(declaredType: String, rawValue: String): String? {
        val v = rawValue.trim()
        return when (declaredType) {
            "int", "Integer", "long", "Long" ->
                if (v.toLongOrNull() == null) "expected integer literal" else null
            "double", "Double", "float", "Float", "BigDecimal" ->
                if (v.toDoubleOrNull() == null) "expected numeric literal" else null
            "boolean", "Boolean" ->
                if (v.lowercase() !in setOf("true", "false")) "expected 'true' or 'false'" else null
            "Duration" ->
                if (!Regex("""^(?:PT?[0-9A-Za-z.+-]+|-?\d+\s*(?:ns|us|ms|s|m|h|d)?)$""", RegexOption.IGNORE_CASE).matches(v)) {
                    "expected ISO-8601 or Spring duration (e.g. 500ms, 5s, PT5S)"
                } else null
            else -> null
        }
    }

    private fun findCycleFrom(
        start: String,
        graph: Map<String, Set<String>>,
    ): List<String>? {
        val path = ArrayList<String>()
        val onStack = HashSet<String>()

        fun dfs(curr: String): List<String>? {
            path.add(curr)
            onStack.add(curr)
            for (next in graph[curr].orEmpty()) {
                if (next == start && path.size >= 2) {
                    return path + start
                }
                if (next !in onStack) {
                    val hit = dfs(next)
                    if (hit != null) return hit
                }
            }
            path.removeAt(path.lastIndex)
            onStack.remove(curr)
            return null
        }

        return dfs(start)
    }

    private fun buildYamlSymbolTree(entries: List<YamlConfigEntry>): List<StdioLspClient.LspDocumentSymbol> {
        data class MutableNode(
            val entry: YamlConfigEntry,
            val children: MutableList<MutableNode> = ArrayList(),
        ) {
            fun toLsp(): StdioLspClient.LspDocumentSymbol {
                val endRange = children.lastOrNull()?.toLsp()?.range?.end ?: entry.fullLineRange.end
                return StdioLspClient.LspDocumentSymbol(
                    name = entry.leafKey,
                    kind = if (entry.isContainer) "module" else "property",
                    detail = entry.scalarValue?.take(48) ?: if (entry.profile != "default") "[${entry.profile}]" else null,
                    range = SourceRange(entry.fullLineRange.start, endRange),
                    selectionRange = entry.leafKeyRange,
                    children = children.map { it.toLsp() },
                )
            }
        }

        val roots = ArrayList<MutableNode>()
        val stack = ArrayList<MutableNode>()
        var currentDoc = -1
        for (e in entries) {
            if (e.documentIndex != currentDoc) {
                currentDoc = e.documentIndex
                stack.clear()
            }
            while (stack.isNotEmpty() && stack.last().entry.indent >= e.indent) {
                stack.removeAt(stack.lastIndex)
            }
            val node = MutableNode(e)
            if (stack.isEmpty()) roots.add(node) else stack.last().children.add(node)
            if (e.isContainer) stack.add(node)
        }
        return roots.map { it.toLsp() }
    }

    private fun getPropsAstLocked(path: Path): PropertiesDocumentAst? {
        val text = documents[path] ?: return null
        val hash = text.hashCode()
        val cached = propsCache[path]
        if (cached != null && cached.first == hash) return cached.second
        val parsed = PropertiesSemanticParser.parse(path, text)
        propsCache[path] = hash to parsed
        return parsed
    }

    private fun getYamlAstLocked(path: Path): YamlDocumentAst? {
        val text = documents[path] ?: return null
        val hash = text.hashCode()
        val cached = yamlCache[path]
        if (cached != null && cached.first == hash) return cached.second
        val parsed = YamlConfigurationParser.parse(path, text)
        yamlCache[path] = hash to parsed
        return parsed
    }

    private fun getJvmAstLocked(path: Path): JvmCompilationUnitEnterpriseAst? {
        val text = documents[path] ?: return null
        val hash = text.hashCode()
        val cached = jvmCache[path]
        if (cached != null && cached.first == hash) return cached.second
        val parsed = EnterpriseJvmScanner.scan(path, text)
        jvmCache[path] = hash to parsed
        return parsed
    }

    companion object {
        val PROPERTIES_EXTENSIONS = setOf("properties")
        val YAML_EXTENSIONS = setOf("yml", "yaml")

        fun isPropertiesPath(path: Path): Boolean {
            val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            return ext in PROPERTIES_EXTENSIONS
        }

        fun isYamlPath(path: Path): Boolean {
            val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            return ext in YAML_EXTENSIONS
        }

        fun isEnterpriseGraphPath(path: Path): Boolean =
            isPropertiesPath(path) || isYamlPath(path) || EnterpriseJvmScanner.isJvmSourcePath(path)

        fun matchesLanguageFilter(path: Path, languageId: String): Boolean = when (languageId.lowercase()) {
            "properties" -> isPropertiesPath(path)
            "yaml", "yml" -> isYamlPath(path)
            else -> isEnterpriseGraphPath(path)
        }

        private val STANDARD_SPRING_BOOT_PROPERTIES: Map<String, String> = mapOf(
            "server.port" to "int · HTTP server port (default 8080)",
            "server.servlet.context-path" to "String · Servlet context path",
            "spring.application.name" to "String · Application identifier",
            "spring.profiles.active" to "String · Comma-separated active profiles",
            "spring.config.activate.on-profile" to "String · Profile activation expression",
            "spring.datasource.url" to "String · JDBC connection URL",
            "spring.datasource.username" to "String · JDBC database username",
            "spring.datasource.password" to "String · JDBC database password",
            "spring.datasource.driver-class-name" to "String · Fully-qualified JDBC driver",
            "spring.jpa.hibernate.ddl-auto" to "String · validate | update | create | create-drop | none",
            "spring.jpa.show-sql" to "boolean · Log SQL statements",
            "spring.flyway.enabled" to "boolean · Enable Flyway database migrations",
            "spring.liquibase.enabled" to "boolean · Enable Liquibase database migrations",
            "logging.level.root" to "String · TRACE | DEBUG | INFO | WARN | ERROR",
            "management.endpoints.web.exposure.include" to "String · Actuator web endpoints",
        )
    }
}

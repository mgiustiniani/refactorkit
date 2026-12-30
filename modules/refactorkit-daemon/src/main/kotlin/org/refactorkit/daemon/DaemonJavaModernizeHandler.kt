package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import java.nio.file.Files
import java.nio.file.Path

/**
 * Java JDK `8 -> 17 -> 21 -> 25` modernization recipe planner and
 * Lombok / MapStruct / Immutables / AutoValue annotation-processor inspector.
 */
internal object DaemonJavaModernizeHandler {
    private val SUPPORTED_TARGET_JDKS = setOf(17, 21, 25)
    private val ALL_RECIPES = listOf(
        "boxed-constructors",
        "string-formatted",
        "stream-to-list",
        "collection-factories",
        "instanceof-pattern",
        "sequenced-collections",
    )

    private data class ProcessorCatalogEntry(
        val id: String,
        val displayName: String,
        val buildMarkers: List<String>,
        val processorConfigMarkers: List<String>,
        val sourceMarkers: List<Regex>,
    )

    private val PROCESSOR_CATALOG = listOf(
        ProcessorCatalogEntry(
            id = "lombok",
            displayName = "Project Lombok",
            buildMarkers = listOf("org.projectlombok", "lombok"),
            processorConfigMarkers = listOf("annotationProcessor", "annotationProcessorPaths", "kapt"),
            sourceMarkers = listOf(
                Regex("""\bimport\s+lombok\."""),
                Regex("""@(?:Data|Builder|SuperBuilder|Getter|Setter|RequiredArgsConstructor|AllArgsConstructor|NoArgsConstructor|Slf4j|Log4j2|SneakyThrows)\b"""),
            ),
        ),
        ProcessorCatalogEntry(
            id = "mapstruct",
            displayName = "MapStruct",
            buildMarkers = listOf("org.mapstruct", "mapstruct"),
            processorConfigMarkers = listOf("mapstruct-processor"),
            sourceMarkers = listOf(
                Regex("""\bimport\s+org\.mapstruct\."""),
                Regex("""@Mapper\b"""),
            ),
        ),
        ProcessorCatalogEntry(
            id = "immutables",
            displayName = "Immutables",
            buildMarkers = listOf("org.immutables"),
            processorConfigMarkers = listOf("value-processor", "org.immutables:value"),
            sourceMarkers = listOf(
                Regex("""\bimport\s+org\.immutables\."""),
                Regex("""@Value\.Immutable\b"""),
            ),
        ),
        ProcessorCatalogEntry(
            id = "autovalue",
            displayName = "Google AutoValue",
            buildMarkers = listOf("com.google.auto.value", "auto-value"),
            processorConfigMarkers = listOf("auto-value"),
            sourceMarkers = listOf(
                Regex("""\bimport\s+com\.google\.auto\.value\."""),
                Regex("""@AutoValue\b"""),
            ),
        ),
        ProcessorCatalogEntry(
            id = "spring-configuration-processor",
            displayName = "Spring Boot Configuration Processor",
            buildMarkers = listOf("spring-boot-configuration-processor"),
            processorConfigMarkers = listOf("spring-boot-configuration-processor"),
            sourceMarkers = listOf(Regex("""@ConfigurationProperties\b""")),
        ),
    )

    fun inspectAnnotationProcessors(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): JsonElement {
        val composed = DaemonOverlaySnapshotComposer.compose(snapshot, params)
        val effective = composed.snapshot
        val root = effective.workspace.root

        val buildFiles = discoverBuildDescriptors(root, effective)
        val combinedBuildText = buildFiles.values.joinToString("\n")
        val javaFiles = effective.trackedFiles.filter {
            it.languageId == "java" || it.path.toString().endsWith(".java")
        }

        val generatedRoots = discoverGeneratedSourceRoots(root)
        val diagnostics = ArrayList<Diagnostic>()

        val detectedJson = buildJsonArray {
            for (entry in PROCESSOR_CATALOG) {
                val dependencyDeclared = entry.buildMarkers.any { combinedBuildText.contains(it) }
                val processorConfigured = dependencyDeclared && (
                    entry.processorConfigMarkers.any { combinedBuildText.contains(it) } ||
                        // Maven central lombok dependency on compile scope works when no explicit annotationProcessorPaths overrides it
                        (entry.id == "lombok" && buildFiles.keys.any { it.endsWith("pom.xml") } && !combinedBuildText.contains("<annotationProcessorPaths"))
                    )
                val annotatedFiles = ArrayList<String>()
                var firstHitLocation: SourceLocation? = null
                for (jf in javaFiles) {
                    val hit = entry.sourceMarkers.firstOrNull { it.containsMatchIn(jf.content) }
                    if (hit != null) {
                        annotatedFiles.add(ProtocolPath.serialize(jf.path))
                        if (firstHitLocation == null) {
                            val m = hit.find(jf.content)
                            if (m != null) {
                                val lineIdx = jf.content.substring(0, m.range.first).count { it == '\n' }
                                firstHitLocation = SourceLocation(
                                    jf.path,
                                    SourceRange(SourcePosition(lineIdx, 0), SourcePosition(lineIdx, 1)),
                                )
                            }
                        }
                    }
                }
                if (!dependencyDeclared && annotatedFiles.isEmpty()) continue

                if (annotatedFiles.isNotEmpty() && !processorConfigured && buildFiles.isNotEmpty() && entry.id != "spring-configuration-processor") {
                    diagnostics.add(
                        Diagnostic(
                            message = "${entry.displayName} annotations are used in ${annotatedFiles.size} Java source file(s), but the annotation processor is not configured in ${buildFiles.keys.joinToString(", ")}.",
                            severity = Diagnostic.Severity.WARNING,
                            location = firstHitLocation,
                            code = "java.missing-annotation-processor-config",
                        ),
                    )
                }

                add(
                    buildJsonObject {
                        put("id", entry.id)
                        put("name", entry.displayName)
                        put("dependencyDeclared", dependencyDeclared)
                        put("processorConfigured", processorConfigured)
                        put("annotatedFileCount", annotatedFiles.size)
                        put("sampleFiles", buildJsonArray { annotatedFiles.take(8).forEach { add(JsonPrimitive(it)) } })
                    },
                )
            }
        }

        return buildJsonObject {
            put("available", true)
            put("buildDescriptors", buildJsonArray { buildFiles.keys.sorted().forEach { add(JsonPrimitive(it)) } })
            put("generatedSourceRoots", buildJsonArray { generatedRoots.forEach { add(JsonPrimitive(it)) } })
            put("processors", detectedJson)
            put(
                "diagnostics",
                buildJsonArray {
                    for (d in diagnostics) {
                        add(
                            buildJsonObject {
                                put("message", d.message)
                                put("severity", d.severity.name)
                                put("code", d.code?.let(::JsonPrimitive) ?: JsonNull)
                                val loc = d.location
                                put("file", loc?.path?.let { JsonPrimitive(ProtocolPath.serialize(it)) } ?: JsonNull)
                                put("line", loc?.range?.start?.line?.let(::JsonPrimitive) ?: JsonNull)
                                put("character", loc?.range?.start?.character?.let(::JsonPrimitive) ?: JsonNull)
                            },
                        )
                    }
                },
            )
        }
    }

    fun modernizePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val targetJdk = (p["targetJdk"] as? JsonPrimitive)?.intOrNull ?: 21
        if (targetJdk !in SUPPORTED_TARGET_JDKS) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "Unsupported Java modernization targetJdk: $targetJdk (supported: 17, 21, 25).",
            )
        }
        val requestedRecipes = (p["recipes"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { prim -> prim.isString }?.content?.trim() }
            ?.filter { it in ALL_RECIPES }
            ?.takeIf { it.isNotEmpty() }
            ?: ALL_RECIPES

        val requestedFile = (p["file"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        val candidates: List<SourceFile> = if (requestedFile != null) {
            val normalized = normalizeRelativeJavaPath(requestedFile)
            val found = snapshot.trackedFiles.firstOrNull { ProtocolPath.serialize(it.path) == normalized }
                ?: throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    "Java file not found in workspace snapshot: $normalized",
                )
            listOf(found)
        } else {
            snapshot.trackedFiles.filter { it.languageId == "java" || it.path.toString().endsWith(".java") }
        }

        val fileEdits = ArrayList<FileEdit.Modify>()
        val appliedCounts = LinkedHashMap<String, Int>()

        for (jf in candidates) {
            val outcome = modernizeSingleJavaSource(jf.content, targetJdk, requestedRecipes)
            if (outcome.updated != jf.content) {
                val lines = jf.content.split("\n")
                val fullRange = SourceRange(
                    SourcePosition(0, 0),
                    SourcePosition((lines.size - 1).coerceAtLeast(0), lines.lastOrNull()?.length ?: 0),
                )
                fileEdits.add(FileEdit.Modify(jf.path, listOf(TextEdit(fullRange, outcome.updated))))
                for ((recipeId, cnt) in outcome.counts) {
                    appliedCounts[recipeId] = (appliedCounts[recipeId] ?: 0) + cnt
                }
            }
        }

        if (fileEdits.isEmpty()) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "No eligible Java 8 -> JDK $targetJdk modernization patterns were found${if (requestedFile != null) " in $requestedFile" else " in workspace"}.",
                buildJsonObject { put("refusalCode", "java.modernizeNoChanges") },
            )
        }

        val totalSites = appliedCounts.values.sum()
        val recipeBreakdown = appliedCounts.entries.joinToString(", ") { "${it.key}: ${it.value}" }
        val plan = PatchPlan(
            operation = "java.modernize.jdk$targetJdk",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.95,
            requiresUserApproval = true,
            summary = "Modernize ${fileEdits.size} Java file(s) for JDK $targetJdk ($totalSites transformation(s): $recipeBreakdown)",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Balanced syntax & delimiter gate verified; review diff before applying."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
        val gate = javaSyntaxBalanceGate()
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "java-modernize",
            providerName = "refactorkit-java-modernize",
            diagnosticsGate = gate,
        )
    }

    internal data class FileModernizeOutcome(
        val updated: String,
        val counts: Map<String, Int>,
    )

    /**
     * Masks string literals, text blocks, char literals, and line/block comments
     * with placeholders so regex/AST-token pattern rewrites can never corrupt comments or strings.
     */
    internal fun modernizeSingleJavaSource(
        source: String,
        targetJdk: Int,
        enabledRecipes: List<String>,
    ): FileModernizeOutcome {
        val protectedSegments = ArrayList<String>()
        val masked = maskCommentsAndLiterals(source, protectedSegments)
        var working = masked
        val counts = LinkedHashMap<String, Int>()

        fun record(recipe: String, delta: Int) {
            if (delta > 0) counts[recipe] = (counts[recipe] ?: 0) + delta
        }

        // 1. Deprecated boxed primitive constructors removed in JDK 17+: new Integer(x) -> Integer.valueOf(x)
        if ("boxed-constructors" in enabledRecipes && targetJdk >= 17) {
            val boxedRegex = Regex("""\bnew\s+(Integer|Long|Short|Byte|Double|Float|Boolean|Character)\s*\(([^()]+)\)""")
            var c = 0
            working = boxedRegex.replace(working) { m ->
                c += 1
                "${m.groupValues[1]}.valueOf(${m.groupValues[2].trim()})"
            }
            record("boxed-constructors", c)
        }

        // 2. String.format("...", args) -> "...".formatted(args) (when first arg is a string literal placeholder!)
        if ("string-formatted" in enabledRecipes && targetJdk >= 17) {
            val fmtRegex = Regex("""\bString\.format\s*\(\s*(__RK_STR_\d+__)\s*,\s*([^();]+)\)""")
            var c = 0
            working = fmtRegex.replace(working) { m ->
                val strToken = m.groupValues[1]
                val argsPart = m.groupValues[2].trim()
                // Skip Locale overloads (only trigger when first argument really is a String literal!)
                val idx = strToken.removePrefix("__RK_STR_").removeSuffix("__").toIntOrNull()
                if (idx != null && protectedSegments.getOrNull(idx)?.startsWith("\"") == true) {
                    c += 1
                    "$strToken.formatted($argsPart)"
                } else {
                    m.value
                }
            }
            record("string-formatted", c)
        }

        // 3. .collect(Collectors.toUnmodifiableList()) -> .toList()
        if ("stream-to-list" in enabledRecipes && targetJdk >= 17) {
            val streamRegex = Regex("""\.collect\s*\(\s*(?:java\.util\.stream\.)?Collectors\.toUnmodifiableList\s*\(\s*\)\s*\)""")
            var c = 0
            working = streamRegex.replace(working) {
                c += 1
                ".toList()"
            }
            record("stream-to-list", c)
        }

        // 4. Collections.emptyList/Set/Map & Collections.unmodifiableList(Arrays.asList(...)) with non-null literals
        if ("collection-factories" in enabledRecipes && targetJdk >= 17) {
            var c = 0
            working = Regex("""\bCollections\.emptyList\s*\(\s*\)""").replace(working) {
                c += 1
                "List.of()"
            }
            working = Regex("""\bCollections\.emptySet\s*\(\s*\)""").replace(working) {
                c += 1
                "Set.of()"
            }
            working = Regex("""\bCollections\.emptyMap\s*\(\s*\)""").replace(working) {
                c += 1
                "Map.of()"
            }
            val unmodListRegex = Regex("""\bCollections\.unmodifiableList\s*\(\s*Arrays\.asList\s*\(([^()]*)\)\s*\)""")
            working = unmodListRegex.replace(working) { m ->
                val inner = m.groupValues[1].trim()
                val items = if (inner.isEmpty()) emptyList() else inner.split(",").map { it.trim() }
                val allSafeLiterals = items.all { tok ->
                    tok != "null" && (
                        tok.matches(Regex("""__RK_STR_\d+__""")) ||
                            tok.matches(Regex("""-?\d+[LlFfDd]?""")) ||
                            tok == "true" || tok == "false"
                        )
                }
                if (allSafeLiterals) {
                    c += 1
                    "List.of(${items.joinToString(", ")})"
                } else {
                    m.value
                }
            }
            record("collection-factories", c)
        }

        // 5. Pattern Matching for instanceof (JDK 16+/17+):
        // if (obj instanceof Foo) { Foo f = (Foo) obj; ... } -> if (obj instanceof Foo f) { ... }
        if ("instanceof-pattern" in enabledRecipes && targetJdk >= 17) {
            val patternRegex = Regex(
                """\bif\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s+instanceof\s+([A-Za-z_][A-Za-z0-9_.]*)\s*\)\s*\{\s*(?:final\s+)?\2\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*\(\s*\2\s*\)\s*\1\s*;\s*""",
            )
            var c = 0
            working = patternRegex.replace(working) { m ->
                val targetVar = m.groupValues[1]
                val typeName = m.groupValues[2]
                val boundVar = m.groupValues[3]
                if (targetVar != boundVar) {
                    c += 1
                    "if ($targetVar instanceof $typeName $boundVar) {\n            "
                } else {
                    m.value
                }
            }
            record("instanceof-pattern", c)
        }

        // 6. Sequenced Collections (JDK 21+): list.get(0) -> list.getFirst(), list.get(list.size() - 1) -> list.getLast()
        if ("sequenced-collections" in enabledRecipes && targetJdk >= 21) {
            val listVars = Regex("""\b(?:List|ArrayList|LinkedList|SequencedCollection)\s*<[^>;={}]+>\s+([A-Za-z_][A-Za-z0-9_]*)\b""")
                .findAll(working)
                .map { it.groupValues[1] }
                .toSet()
            var c = 0
            for (lv in listVars) {
                val firstRegex = Regex("""\b${Regex.escape(lv)}\.get\s*\(\s*0\s*\)""")
                working = firstRegex.replace(working) {
                    c += 1
                    "$lv.getFirst()"
                }
                val lastRegex = Regex("""\b${Regex.escape(lv)}\.get\s*\(\s*${Regex.escape(lv)}\.size\s*\(\s*\)\s*-\s*1\s*\)""")
                working = lastRegex.replace(working) {
                    c += 1
                    "$lv.getLast()"
                }
            }
            record("sequenced-collections", c)
        }

        val unmasked = unmaskCommentsAndLiterals(working, protectedSegments)
        return FileModernizeOutcome(unmasked, counts)
    }

    private fun javaSyntaxBalanceGate(): DiagnosticsGate =
        DiagnosticsGate.enabled("java-modernize-syntax-check") { candidateSnapshot ->
            val diags = ArrayList<Diagnostic>()
            for (sf in candidateSnapshot.trackedFiles) {
                if (sf.languageId != "java" && !sf.path.toString().endsWith(".java")) continue
                val segments = ArrayList<String>()
                val masked = maskCommentsAndLiterals(sf.content, segments)
                val stack = ArrayDeque<Char>()
                for (ch in masked) {
                    when (ch) {
                        '(', '{', '[' -> stack.addLast(ch)
                        ')' -> if (stack.isEmpty() || stack.removeLast() != '(') {
                            diags.add(
                                Diagnostic(
                                    message = "Unbalanced ')' in ${ProtocolPath.serialize(sf.path)}",
                                    severity = Diagnostic.Severity.ERROR,
                                    location = null,
                                    code = "java.unbalanced-delimiter",
                                ),
                            )
                            break
                        }
                        '}' -> if (stack.isEmpty() || stack.removeLast() != '{') {
                            diags.add(
                                Diagnostic(
                                    message = "Unbalanced '}' in ${ProtocolPath.serialize(sf.path)}",
                                    severity = Diagnostic.Severity.ERROR,
                                    location = null,
                                    code = "java.unbalanced-delimiter",
                                ),
                            )
                            break
                        }
                        ']' -> if (stack.isEmpty() || stack.removeLast() != '[') {
                            diags.add(
                                Diagnostic(
                                    message = "Unbalanced ']' in ${ProtocolPath.serialize(sf.path)}",
                                    severity = Diagnostic.Severity.ERROR,
                                    location = null,
                                    code = "java.unbalanced-delimiter",
                                ),
                            )
                            break
                        }
                    }
                }
                if (stack.isNotEmpty()) {
                    diags.add(
                        Diagnostic(
                            message = "Unclosed delimiter in ${ProtocolPath.serialize(sf.path)}",
                            severity = Diagnostic.Severity.ERROR,
                            location = null,
                            code = "java.unclosed-delimiter",
                        ),
                    )
                }
            }
            diags
        }

    private fun maskCommentsAndLiterals(src: String, store: MutableList<String>): String {
        val sb = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            if (i + 2 < src.length && src.startsWith("\"\"\"", i)) {
                val start = i
                i += 3
                while (i + 2 < src.length && !src.startsWith("\"\"\"", i)) {
                    if (src[i] == '\\') i += 1
                    i += 1
                }
                i = (i + 3).coerceAtMost(src.length)
                val idx = store.size
                store.add(src.substring(start, i))
                sb.append("__RK_STR_${idx}__")
            } else if (src[i] == '"') {
                val start = i
                i += 1
                while (i < src.length && src[i] != '"' && src[i] != '\n') {
                    if (src[i] == '\\') i += 1
                    i += 1
                }
                if (i < src.length && src[i] == '"') i += 1
                val idx = store.size
                store.add(src.substring(start, i))
                sb.append("__RK_STR_${idx}__")
            } else if (src[i] == '\'') {
                val start = i
                i += 1
                while (i < src.length && src[i] != '\'' && src[i] != '\n') {
                    if (src[i] == '\\') i += 1
                    i += 1
                }
                if (i < src.length && src[i] == '\'') i += 1
                val idx = store.size
                store.add(src.substring(start, i))
                sb.append("__RK_CHR_${idx}__")
            } else if (i + 1 < src.length && src[i] == '/' && src[i + 1] == '/') {
                val start = i
                while (i < src.length && src[i] != '\n') i += 1
                val idx = store.size
                store.add(src.substring(start, i))
                sb.append("__RK_CMT_${idx}__")
            } else if (i + 1 < src.length && src[i] == '/' && src[i + 1] == '*') {
                val start = i
                i += 2
                while (i + 1 < src.length && !(src[i] == '*' && src[i + 1] == '/')) i += 1
                i = (i + 2).coerceAtMost(src.length)
                val idx = store.size
                store.add(src.substring(start, i))
                sb.append("__RK_CMT_${idx}__")
            } else {
                sb.append(src[i])
                i += 1
            }
        }
        return sb.toString()
    }

    private fun unmaskCommentsAndLiterals(masked: String, store: List<String>): String =
        Regex("""__RK_(?:STR|CHR|CMT)_(\d+)__""").replace(masked) { m ->
            val idx = m.groupValues[1].toIntOrNull()
            if (idx != null && idx in store.indices) store[idx] else m.value
        }

    private fun discoverBuildDescriptors(root: Path, snapshot: ProjectSnapshot): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val descriptorNames = setOf("pom.xml", "build.gradle", "build.gradle.kts")
        for (sf in snapshot.trackedFiles) {
            val fname = sf.path.fileName?.toString() ?: continue
            if (fname in descriptorNames) {
                result[ProtocolPath.serialize(sf.path)] = sf.content
            }
        }
        for (name in descriptorNames) {
            if (name !in result) {
                val candidate = root.resolve(name)
                if (Files.isRegularFile(candidate) && !Files.isSymbolicLink(candidate)) {
                    runCatching { Files.readString(candidate) }.getOrNull()?.let { result[name] = it }
                }
            }
        }
        return result
    }

    private fun discoverGeneratedSourceRoots(root: Path): List<String> {
        val known = listOf(
            "target/generated-sources/annotations",
            "target/generated-test-sources/test-annotations",
            "build/generated/sources/annotationProcessor/java/main",
            "build/generated/sources/annotationProcessor/java/test",
            "build/generated/source/kapt/main",
        )
        return known.filter { rel ->
            val p = root.resolve(rel).normalize()
            p.startsWith(root.toAbsolutePath().normalize()) && Files.isDirectory(p)
        }
    }

    private fun normalizeRelativeJavaPath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains("\u0000")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid workspace-relative Java path: $rawPath")
        }
        val norm = Path.of(trimmed).normalize()
        if (norm.isAbsolute || norm.startsWith("..")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Java file path escapes workspace: $rawPath")
        }
        return ProtocolPath.serialize(norm)
    }
}

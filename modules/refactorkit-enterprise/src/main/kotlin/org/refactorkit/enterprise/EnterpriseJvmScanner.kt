package org.refactorkit.enterprise

import org.refactorkit.core.SourceRange
import java.nio.file.Path

data class EnterpriseBeanDeclaration(
    val id: String,
    val beanName: String,
    val declaredTypeSimple: String,
    val packageName: String,
    val supertypesSimple: List<String>,
    val stereotype: String,
    val qualifiers: List<String>,
    val profiles: List<String>,
    val isPrimary: Boolean,
    val ownerClass: String,
    val factoryMethod: String?,
    val file: Path,
    val range: SourceRange,
    val selectionRange: SourceRange,
)

data class EnterpriseInjectionPoint(
    val ownerClass: String,
    val memberName: String,
    val targetTypeSimple: String,
    val qualifier: String?,
    val optional: Boolean,
    val isConstructorInjection: Boolean,
    val file: Path,
    val range: SourceRange,
)

data class EnterpriseEndpointParam(
    val name: String,
    val kind: String, // "path" | "query" | "header" | "body"
    val declaredType: String,
    val required: Boolean,
)

data class EnterpriseEndpoint(
    val httpMethod: String,
    val fullPath: String,
    val consumes: List<String>,
    val produces: List<String>,
    val parameters: List<EnterpriseEndpointParam>,
    val hasRequestBody: Boolean,
    val controllerClass: String,
    val handlerMethod: String,
    val framework: String,
    val file: Path,
    val range: SourceRange,
    val selectionRange: SourceRange,
)

data class EnterpriseConfigFieldBinding(
    val prefix: String,
    val fieldName: String,
    val canonicalKey: String,
    val camelKey: String,
    val declaredType: String,
    val ownerClass: String,
    val file: Path,
    val range: SourceRange,
)

data class EnterpriseValueAnnotationRef(
    val rawKey: String,
    val canonicalKey: String,
    val defaultValue: String?,
    val ownerClass: String,
    val file: Path,
    val keyRange: SourceRange,
)

data class JvmCompilationUnitEnterpriseAst(
    val path: Path,
    val packageName: String,
    val detectedFrameworks: Set<String>,
    val declaredWorkspaceTypes: Set<String>,
    val beans: List<EnterpriseBeanDeclaration>,
    val injectionPoints: List<EnterpriseInjectionPoint>,
    val endpoints: List<EnterpriseEndpoint>,
    val configFields: List<EnterpriseConfigFieldBinding>,
    val valueRefs: List<EnterpriseValueAnnotationRef>,
)

object EnterpriseJvmScanner {
    private val CLASS_STEREOTYPES = setOf(
        "Component", "Service", "Repository", "Controller", "RestController", "Configuration",
        "ApplicationScoped", "RequestScoped", "SessionScoped", "Singleton", "Stateless",
    )

    private val SPRING_MAPPING_METHODS = mapOf(
        "GetMapping" to "GET",
        "PostMapping" to "POST",
        "PutMapping" to "PUT",
        "DeleteMapping" to "DELETE",
        "PatchMapping" to "PATCH",
        "RequestMapping" to null,
    )

    private val JAXRS_VERBS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")
    private val MICRONAUT_VERBS = mapOf(
        "Get" to "GET",
        "Post" to "POST",
        "Put" to "PUT",
        "Delete" to "DELETE",
        "Patch" to "PATCH",
    )

    fun isJvmSourcePath(path: Path): Boolean {
        val name = path.fileName?.toString()?.lowercase() ?: return false
        return name.endsWith(".java") || name.endsWith(".kt")
    }

    fun scan(path: Path, content: String): JvmCompilationUnitEnterpriseAst {
        val isKotlin = path.fileName?.toString()?.lowercase()?.endsWith(".kt") == true
        val idx = ConfigLineIndex(content)
        val masked = maskCommentsAndStrings(content, maskStrings = false)
        val structureMasked = maskCommentsAndStrings(content, maskStrings = true)

        val pkgMatch = Regex("""(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)""").find(masked)
        val packageName = pkgMatch?.groupValues?.get(1).orEmpty()

        val frameworks = LinkedHashSet<String>()
        if (Regex("""\borg\.springframework\b|@(?:RestController|SpringBootApplication|ConfigurationProperties|GetMapping|PostMapping|RequestMapping|Autowired|Bean)\b""").containsMatchIn(masked)) {
            frameworks.add("spring-boot")
        }
        if (Regex("""\bjakarta\.(?:ws\.rs|enterprise|inject|persistence)\b|@(?:Path|ApplicationScoped|RequestScoped|Stateless)\b""").containsMatchIn(masked)) {
            frameworks.add("jakarta-ee")
        }
        if (Regex("""\bio\.micronaut\b""").containsMatchIn(masked)) {
            frameworks.add("micronaut")
        }
        if (Regex("""\bio\.quarkus\b|\borg\.eclipse\.microprofile\.config\b""").containsMatchIn(masked)) {
            frameworks.add("quarkus")
        }

        val beans = ArrayList<EnterpriseBeanDeclaration>()
        val injectionPoints = ArrayList<EnterpriseInjectionPoint>()
        val endpoints = ArrayList<EnterpriseEndpoint>()
        val configFields = ArrayList<EnterpriseConfigFieldBinding>()
        val valueRefs = ArrayList<EnterpriseValueAnnotationRef>()
        val declaredTypes = LinkedHashSet<String>()

        val typeDeclRegex = if (isKotlin) {
            Regex("""\b(?:data\s+|open\s+|abstract\s+)?(class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        } else {
            Regex("""\b(class|interface|record)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        }

        for (tm in typeDeclRegex.findAll(structureMasked)) {
            val kindKeyword = tm.groupValues[1]
            val className = tm.groupValues[2]
            declaredTypes.add(className)

            val nameStart = tm.groups[2]!!.range.first
            val nameEnd = tm.groups[2]!!.range.last + 1
            val nameRange = idx.range(nameStart, nameEnd)

            val headerAnnotationsStart = findAnnotationBlockStart(masked, tm.range.first)
            val classAnnSlice = content.substring(headerAnnotationsStart, tm.range.first)
            val parsedClassAnns = parseAnnotations(classAnnSlice)

            // Primary constructor / record header if `(` precedes `{`
            var cursorAfterName = nameEnd
            var recordOrPrimaryCtorParamsSlice: Pair<Int, Int>? = null
            if (isKotlin || kindKeyword == "record") {
                var p = cursorAfterName
                if (p < structureMasked.length && structureMasked[p] == '<') {
                    p = skipBalanced(structureMasked, p, '<', '>')
                }
                while (p < structureMasked.length && structureMasked[p].isWhitespace()) p++
                if (isKotlin && structureMasked.startsWith("constructor", p)) {
                    p += "constructor".length
                    while (p < structureMasked.length && structureMasked[p].isWhitespace()) p++
                }
                if (p < structureMasked.length && structureMasked[p] == '(') {
                    val closeParen = skipBalanced(structureMasked, p, '(', ')')
                    recordOrPrimaryCtorParamsSlice = (p + 1) to (closeParen - 1).coerceAtLeast(p + 1)
                    cursorAfterName = closeParen
                }
            }

            val openBrace = structureMasked.indexOf('{', cursorAfterName)
            val closeBrace = if (openBrace >= 0) {
                (skipBalanced(structureMasked, openBrace, '{', '}') - 1).coerceAtLeast(openBrace)
            } else {
                cursorAfterName
            }
            val supertypesSlice = if (openBrace > cursorAfterName) {
                masked.substring(cursorAfterName, openBrace)
            } else {
                ""
            }
            val supertypes = extractSupertypes(supertypesSlice, isKotlin)
            val fullClassRange = idx.range(headerAnnotationsStart, (closeBrace + 1).coerceAtMost(content.length))

            // 1. Class-level Stereotype Bean
            val stereotypeAnn = parsedClassAnns.firstOrNull { it.simpleName in CLASS_STEREOTYPES }
            if (stereotypeAnn != null && kindKeyword != "interface") {
                val explicitName = stereotypeAnn.defaultOrNamedString("value")
                    ?: parsedClassAnns.firstOrNull { it.simpleName == "Named" }?.defaultOrNamedString("value")
                val beanName = explicitName?.takeIf { it.isNotBlank() }
                    ?: className.replaceFirstChar { it.lowercaseChar() }
                val qualifiers = buildList {
                    parsedClassAnns.filter { it.simpleName == "Qualifier" || it.simpleName == "Named" }
                        .mapNotNull { it.defaultOrNamedString("value") }
                        .forEach(::add)
                }
                val profiles = parsedClassAnns.filter { it.simpleName == "Profile" }
                    .flatMap { it.stringList("value") }
                val isPrimary = parsedClassAnns.any { it.simpleName == "Primary" }

                beans.add(
                    EnterpriseBeanDeclaration(
                        id = "${packageName.ifEmpty { "default" }}.$className#$beanName",
                        beanName = beanName,
                        declaredTypeSimple = className,
                        packageName = packageName,
                        supertypesSimple = supertypes,
                        stereotype = "@${stereotypeAnn.simpleName}",
                        qualifiers = qualifiers,
                        profiles = profiles,
                        isPrimary = isPrimary,
                        ownerClass = className,
                        factoryMethod = null,
                        file = path,
                        range = fullClassRange,
                        selectionRange = nameRange,
                    ),
                )
            }

            // 2. @ConfigurationProperties / @ConfigMapping bindings
            val configPropsAnn = parsedClassAnns.firstOrNull {
                it.simpleName == "ConfigurationProperties" || it.simpleName == "ConfigMapping"
            }
            val configPrefix = configPropsAnn?.let {
                (it.defaultOrNamedString("prefix") ?: it.defaultOrNamedString("value")).orEmpty().trim().trimEnd('.')
            }

            if (configPrefix != null) {
                if (recordOrPrimaryCtorParamsSlice != null) {
                    val (ps, pe) = recordOrPrimaryCtorParamsSlice
                    extractParameters(content, ps, pe, isKotlin, idx).forEach { param ->
                        if (param.name.isNotEmpty() && param.typeSimple.isNotEmpty()) {
                            val camelKey = if (configPrefix.isEmpty()) param.name else "$configPrefix.${param.name}"
                            configFields.add(
                                EnterpriseConfigFieldBinding(
                                    prefix = configPrefix,
                                    fieldName = param.name,
                                    canonicalKey = PropertiesSemanticParser.canonicalizeConfigKey(camelKey),
                                    camelKey = camelKey,
                                    declaredType = param.typeSimple,
                                    ownerClass = className,
                                    file = path,
                                    range = param.nameRange,
                                ),
                            )
                        }
                    }
                }
                if (openBrace >= 0 && closeBrace > openBrace) {
                    extractTopLevelClassFields(content, structureMasked, openBrace + 1, closeBrace, isKotlin, idx)
                        .forEach { field ->
                            val camelKey = if (configPrefix.isEmpty()) field.name else "$configPrefix.${field.name}"
                            configFields.add(
                                EnterpriseConfigFieldBinding(
                                    prefix = configPrefix,
                                    fieldName = field.name,
                                    canonicalKey = PropertiesSemanticParser.canonicalizeConfigKey(camelKey),
                                    camelKey = camelKey,
                                    declaredType = field.typeSimple,
                                    ownerClass = className,
                                    file = path,
                                    range = field.nameRange,
                                ),
                            )
                        }
                }
            }

            // 3. Kotlin primary constructor DI on stereotype classes
            if (isKotlin && stereotypeAnn != null && recordOrPrimaryCtorParamsSlice != null && configPrefix == null) {
                val (ps, pe) = recordOrPrimaryCtorParamsSlice
                for (param in extractParameters(content, ps, pe, isKotlin = true, idx = idx)) {
                    if (param.annotations.any { it.simpleName == "Value" || it.simpleName == "ConfigProperty" }) continue
                    if (isScalarOrJdkBuiltinType(param.typeSimple)) continue
                    val qual = param.annotations.firstOrNull { it.simpleName == "Qualifier" || it.simpleName == "Named" }
                        ?.defaultOrNamedString("value")
                    injectionPoints.add(
                        EnterpriseInjectionPoint(
                            ownerClass = className,
                            memberName = param.name,
                            targetTypeSimple = param.typeSimple,
                            qualifier = qual,
                            optional = param.optional,
                            isConstructorInjection = true,
                            file = path,
                            range = param.nameRange,
                        ),
                    )
                }
            }

            // 4. Class-level base HTTP route
            val classBasePath = extractClassBasePath(parsedClassAnns)
            val isRestController = parsedClassAnns.any {
                it.simpleName in setOf("RestController", "Controller", "Path")
            }

            // 5. Scan class body members (fields, constructors, @Bean methods, HTTP handler methods)
            if (openBrace >= 0 && closeBrace > openBrace) {
                scanClassBodyMembers(
                    path = path,
                    content = content,
                    masked = masked,
                    structureMasked = structureMasked,
                    bodyStart = openBrace + 1,
                    bodyEnd = closeBrace,
                    className = className,
                    packageName = packageName,
                    isKotlin = isKotlin,
                    classHasStereotype = stereotypeAnn != null,
                    isControllerClass = isRestController,
                    classBasePath = classBasePath,
                    idx = idx,
                    beansOut = beans,
                    injectionsOut = injectionPoints,
                    endpointsOut = endpoints,
                )
            }

            // 6. @Value("${...}") and @ConfigProperty(name = "...") inside this class span
            val spanEnd = (closeBrace + 1).coerceAtMost(content.length)
            collectValueAnnotationsInSpan(path, content, headerAnnotationsStart, spanEnd, className, idx, valueRefs)
        }

        return JvmCompilationUnitEnterpriseAst(
            path = path,
            packageName = packageName,
            detectedFrameworks = frameworks,
            declaredWorkspaceTypes = declaredTypes,
            beans = beans,
            injectionPoints = injectionPoints,
            endpoints = endpoints,
            configFields = configFields,
            valueRefs = valueRefs,
        )
    }

    // ── Member & Annotation Parsing Helpers ──────────────────────────────────

    private data class ParsedAnnotation(
        val simpleName: String,
        val defaultValue: String?,
        val namedArgs: Map<String, String>,
        val rawArgs: String,
    ) {
        fun defaultOrNamedString(key: String): String? =
            namedArgs[key]?.let(::unquote) ?: if (key == "value") defaultValue?.let(::unquote) else null

        fun stringList(key: String): List<String> {
            val raw = namedArgs[key] ?: if (key == "value") defaultValue else null
            if (raw.isNullOrBlank()) return emptyList()
            return Regex(""""([^"]+)"""").findAll(raw).map { it.groupValues[1] }.toList()
                .ifEmpty { listOf(unquote(raw)).filter { it.isNotBlank() } }
        }
    }

    private data class ParsedParam(
        val name: String,
        val typeSimple: String,
        val optional: Boolean,
        val nameRange: SourceRange,
        val annotations: List<ParsedAnnotation>,
    )

    private data class ParsedField(
        val name: String,
        val typeSimple: String,
        val nameRange: SourceRange,
        val annotations: List<ParsedAnnotation>,
    )

    private fun scanClassBodyMembers(
        path: Path,
        content: String,
        masked: String,
        structureMasked: String,
        bodyStart: Int,
        bodyEnd: Int,
        className: String,
        packageName: String,
        isKotlin: Boolean,
        classHasStereotype: Boolean,
        isControllerClass: Boolean,
        classBasePath: String?,
        idx: ConfigLineIndex,
        beansOut: MutableList<EnterpriseBeanDeclaration>,
        injectionsOut: MutableList<EnterpriseInjectionPoint>,
        endpointsOut: MutableList<EnterpriseEndpoint>,
    ) {
        // 5a. Field injections (`@Autowired` / `@Inject` / `@Resource`)
        for (field in extractTopLevelClassFields(content, structureMasked, bodyStart, bodyEnd, isKotlin, idx)) {
            val injAnn = field.annotations.firstOrNull { it.simpleName in setOf("Autowired", "Inject", "Resource") }
            if (injAnn != null && !isScalarOrJdkBuiltinType(field.typeSimple)) {
                val requiredFalse = injAnn.namedArgs["required"]?.trim() == "false"
                val qual = field.annotations.firstOrNull { it.simpleName in setOf("Qualifier", "Named") }
                    ?.defaultOrNamedString("value")
                    ?: injAnn.takeIf { it.simpleName == "Resource" }?.defaultOrNamedString("name")
                injectionsOut.add(
                    EnterpriseInjectionPoint(
                        ownerClass = className,
                        memberName = field.name,
                        targetTypeSimple = field.typeSimple,
                        qualifier = qual,
                        optional = requiredFalse || field.typeSimple.endsWith("?"),
                        isConstructorInjection = false,
                        file = path,
                        range = field.nameRange,
                    ),
                )
            }
        }

        // 5b. Top-level methods & constructors inside class body
        var p = bodyStart
        while (p < bodyEnd) {
            while (p < bodyEnd && (structureMasked[p].isWhitespace() || structureMasked[p] == ';')) p++
            if (p >= bodyEnd) break

            val memberStart = p
            var scan = p
            var parenOpen = -1
            while (scan < bodyEnd) {
                val ch = structureMasked[scan]
                if (ch == '(') {
                    // Check if this `(` is an annotation argument `@Foo(...)` vs method signature `foo(...)`
                    val beforeParen = structureMasked.substring(p, scan).trimEnd()
                    val lastAt = beforeParen.lastIndexOf('@')
                    val isAnnotationArgs = if (lastAt >= 0) {
                        val afterAt = beforeParen.substring(lastAt + 1)
                        afterAt.all { it.isLetterOrDigit() || it == '.' || it == '_' }
                    } else {
                        false
                    }
                    if (isAnnotationArgs) {
                        scan = skipBalanced(structureMasked, scan, '(', ')')
                        continue
                    }
                    parenOpen = scan
                    break
                }
                if (ch == ';') {
                    p = scan + 1
                    parenOpen = -2
                    break
                }
                if (ch == '{') {
                    p = skipBalanced(structureMasked, scan, '{', '}')
                    parenOpen = -2
                    break
                }
                scan++
            }
            if (parenOpen == -2) continue
            if (parenOpen < 0) break

            val parenClose = skipBalanced(structureMasked, parenOpen, '(', ')')
            var afterParens = parenClose
            while (afterParens < bodyEnd && structureMasked[afterParens] != '{' && structureMasked[afterParens] != ';') {
                afterParens++
            }
            val memberEnd = if (afterParens < bodyEnd && structureMasked[afterParens] == '{') {
                skipBalanced(structureMasked, afterParens, '{', '}')
            } else {
                (afterParens + 1).coerceAtMost(bodyEnd)
            }

            val headerSlice = content.substring(memberStart, parenOpen)
            val anns = parseAnnotations(headerSlice)
            val sigWithoutAnns = stripAnnotationsFromHeader(masked.substring(memberStart, parenOpen)).trim()
            val tokens = sigWithoutAnns.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            val methodName = tokens.lastOrNull()?.substringAfterLast('.')?.trim().orEmpty()

            if (methodName.isNotEmpty() && methodName[0].isLetter() && methodName !in setOf("if", "for", "while", "switch", "catch")) {
                val nameOffsetInHeader = content.lastIndexOf(methodName, parenOpen - 1).coerceAtLeast(memberStart)
                val methodNameRange = idx.range(nameOffsetInHeader, (nameOffsetInHeader + methodName.length).coerceAtMost(parenOpen))
                val fullMemberRange = idx.range(memberStart, memberEnd)
                val params = extractParameters(content, parenOpen + 1, (parenClose - 1).coerceAtLeast(parenOpen + 1), isKotlin, idx)

                // Constructor injection (Java)
                val isJavaConstructor = !isKotlin && methodName == className
                val hasExplicitInject = anns.any { it.simpleName in setOf("Autowired", "Inject") }
                if ((isJavaConstructor && (classHasStereotype || hasExplicitInject)) || (!isJavaConstructor && hasExplicitInject)) {
                    for (param in params) {
                        if (param.annotations.any { it.simpleName == "Value" || it.simpleName == "ConfigProperty" }) continue
                        if (isScalarOrJdkBuiltinType(param.typeSimple)) continue
                        val qual = param.annotations.firstOrNull { it.simpleName in setOf("Qualifier", "Named") }
                            ?.defaultOrNamedString("value")
                        injectionsOut.add(
                            EnterpriseInjectionPoint(
                                ownerClass = className,
                                memberName = if (isJavaConstructor) "<init>(${param.name})" else "$methodName(${param.name})",
                                targetTypeSimple = param.typeSimple,
                                qualifier = qual,
                                optional = param.optional,
                                isConstructorInjection = isJavaConstructor,
                                file = path,
                                range = param.nameRange,
                            ),
                        )
                    }
                }

                // @Bean / @Produces factory method
                val beanAnn = anns.firstOrNull { it.simpleName == "Bean" || it.simpleName == "Produces" }
                if (beanAnn != null && !isJavaConstructor) {
                    val returnType = inferMethodReturnType(sigWithoutAnns, methodName, content.substring(parenClose, afterParens), isKotlin)
                    if (returnType.isNotEmpty() && returnType != "void" && returnType != "Unit") {
                        val beanName = beanAnn.defaultOrNamedString("name")
                            ?: beanAnn.defaultOrNamedString("value")
                            ?: methodName
                        val qualifiers = anns.filter { it.simpleName in setOf("Qualifier", "Named") }
                            .mapNotNull { it.defaultOrNamedString("value") }
                        val profiles = anns.filter { it.simpleName == "Profile" }.flatMap { it.stringList("value") }
                        val isPrimary = anns.any { it.simpleName == "Primary" }
                        beansOut.add(
                            EnterpriseBeanDeclaration(
                                id = "${packageName.ifEmpty { "default" }}.$className#$methodName",
                                beanName = beanName,
                                declaredTypeSimple = returnType,
                                packageName = packageName,
                                supertypesSimple = emptyList(),
                                stereotype = "@${beanAnn.simpleName}",
                                qualifiers = qualifiers,
                                profiles = profiles,
                                isPrimary = isPrimary,
                                ownerClass = className,
                                factoryMethod = methodName,
                                file = path,
                                range = fullMemberRange,
                                selectionRange = methodNameRange,
                            ),
                        )
                    }
                }

                // HTTP Endpoint handler method
                if (!isJavaConstructor) {
                    extractMethodEndpoints(
                        path = path,
                        className = className,
                        methodName = methodName,
                        isControllerClass = isControllerClass,
                        classBasePath = classBasePath,
                        anns = anns,
                        params = params,
                        fullRange = fullMemberRange,
                        selectionRange = methodNameRange,
                        out = endpointsOut,
                    )
                }
            }

            p = memberEnd
        }
    }

    private fun extractMethodEndpoints(
        path: Path,
        className: String,
        methodName: String,
        isControllerClass: Boolean,
        classBasePath: String?,
        anns: List<ParsedAnnotation>,
        params: List<ParsedParam>,
        fullRange: SourceRange,
        selectionRange: SourceRange,
        out: MutableList<EnterpriseEndpoint>,
    ) {
        // Spring Web mappings
        for (ann in anns) {
            if (ann.simpleName in SPRING_MAPPING_METHODS) {
                val httpMethod = SPRING_MAPPING_METHODS[ann.simpleName]
                    ?: extractRequestMethodArg(ann.namedArgs["method"])
                    ?: "GET"
                val subPath = ann.defaultOrNamedString("path")
                    ?: ann.defaultOrNamedString("value")
                    ?: ""
                val fullPath = joinHttpPaths(classBasePath.orEmpty(), subPath)
                val endpointParams = buildEndpointParams(params, fullPath)
                out.add(
                    EnterpriseEndpoint(
                        httpMethod = httpMethod,
                        fullPath = fullPath,
                        consumes = ann.stringList("consumes"),
                        produces = ann.stringList("produces"),
                        parameters = endpointParams,
                        hasRequestBody = endpointParams.any { it.kind == "body" },
                        controllerClass = className,
                        handlerMethod = methodName,
                        framework = "spring-web",
                        file = path,
                        range = fullRange,
                        selectionRange = selectionRange,
                    ),
                )
                return
            }
        }

        // Jakarta JAX-RS (@GET/@POST... + optional @Path)
        val jaxRsVerb = anns.firstOrNull { it.simpleName in JAXRS_VERBS }
        if (jaxRsVerb != null && (isControllerClass || anns.any { it.simpleName == "Path" })) {
            val subPath = anns.firstOrNull { it.simpleName == "Path" }?.defaultOrNamedString("value").orEmpty()
            val fullPath = joinHttpPaths(classBasePath.orEmpty(), subPath)
            val produces = anns.firstOrNull { it.simpleName == "Produces" }?.stringList("value").orEmpty()
            val consumes = anns.firstOrNull { it.simpleName == "Consumes" }?.stringList("value").orEmpty()
            val endpointParams = buildEndpointParams(params, fullPath)
            out.add(
                EnterpriseEndpoint(
                    httpMethod = jaxRsVerb.simpleName,
                    fullPath = fullPath,
                    consumes = consumes,
                    produces = produces,
                    parameters = endpointParams,
                    hasRequestBody = endpointParams.any { it.kind == "body" },
                    controllerClass = className,
                    handlerMethod = methodName,
                    framework = "jakarta-jaxrs",
                    file = path,
                    range = fullRange,
                    selectionRange = selectionRange,
                ),
            )
            return
        }

        // Micronaut (@Get/@Post...)
        val microVerb = anns.firstOrNull { it.simpleName in MICRONAUT_VERBS }
        if (microVerb != null && isControllerClass) {
            val subPath = microVerb.defaultOrNamedString("uri") ?: microVerb.defaultOrNamedString("value").orEmpty()
            val fullPath = joinHttpPaths(classBasePath.orEmpty(), subPath)
            val endpointParams = buildEndpointParams(params, fullPath)
            out.add(
                EnterpriseEndpoint(
                    httpMethod = MICRONAUT_VERBS.getValue(microVerb.simpleName),
                    fullPath = fullPath,
                    consumes = microVerb.stringList("consumes"),
                    produces = microVerb.stringList("produces"),
                    parameters = endpointParams,
                    hasRequestBody = endpointParams.any { it.kind == "body" },
                    controllerClass = className,
                    handlerMethod = methodName,
                    framework = "micronaut-http",
                    file = path,
                    range = fullRange,
                    selectionRange = selectionRange,
                ),
            )
        }
    }

    private fun buildEndpointParams(params: List<ParsedParam>, fullPath: String): List<EnterpriseEndpointParam> {
        val result = ArrayList<EnterpriseEndpointParam>()
        val seenPathVars = HashSet<String>()
        for (p in params) {
            val pathAnn = p.annotations.firstOrNull { it.simpleName in setOf("PathVariable", "PathParam") }
            if (pathAnn != null) {
                val pName = pathAnn.defaultOrNamedString("name") ?: pathAnn.defaultOrNamedString("value") ?: p.name
                seenPathVars.add(pName)
                result.add(EnterpriseEndpointParam(pName, "path", p.typeSimple, true))
                continue
            }
            val queryAnn = p.annotations.firstOrNull { it.simpleName in setOf("RequestParam", "QueryParam", "QueryValue") }
            if (queryAnn != null) {
                val qName = queryAnn.defaultOrNamedString("name") ?: queryAnn.defaultOrNamedString("value") ?: p.name
                val req = queryAnn.namedArgs["required"]?.trim() != "false" && queryAnn.namedArgs["defaultValue"] == null && !p.optional
                result.add(EnterpriseEndpointParam(qName, "query", p.typeSimple, req))
                continue
            }
            val headerAnn = p.annotations.firstOrNull { it.simpleName in setOf("RequestHeader", "HeaderParam", "Header") }
            if (headerAnn != null) {
                val hName = headerAnn.defaultOrNamedString("name") ?: headerAnn.defaultOrNamedString("value") ?: p.name
                val req = headerAnn.namedArgs["required"]?.trim() != "false" && !p.optional
                result.add(EnterpriseEndpointParam(hName, "header", p.typeSimple, req))
                continue
            }
            val bodyAnn = p.annotations.firstOrNull { it.simpleName in setOf("RequestBody", "Body") }
            if (bodyAnn != null) {
                result.add(EnterpriseEndpointParam(p.name, "body", p.typeSimple, true))
            }
        }
        for (m in Regex("""\{([A-Za-z0-9_.-]+)\}""").findAll(fullPath)) {
            val v = m.groupValues[1]
            if (v !in seenPathVars) {
                result.add(0, EnterpriseEndpointParam(v, "path", "String", true))
            }
        }
        return result
    }

    private val VALUE_ANNOTATION_REGEX = Regex(
        """@(?:[\w.]+\.)?Value\s*\(\s*(?:value\s*=\s*)?"([^"]*\\?\$\{([A-Za-z0-9_.-]+)(?::([^"}]*))?\}[^"]*)"\s*\)""",
    )

    private val CONFIG_PROPERTY_ANNOTATION_REGEX = Regex(
        """@(?:[\w.]+\.)?ConfigProperty\s*\(([^)]*)\)""",
    )

    private fun collectValueAnnotationsInSpan(
        path: Path,
        content: String,
        startOffset: Int,
        endOffset: Int,
        ownerClass: String,
        idx: ConfigLineIndex,
        out: MutableList<EnterpriseValueAnnotationRef>,
    ) {
        val slice = content.substring(startOffset, endOffset)
        for (m in VALUE_ANNOTATION_REGEX.findAll(slice)) {
            val keyGroup = m.groups[2] ?: continue
            val defVal = m.groups[3]?.value
            val absStart = startOffset + keyGroup.range.first
            val absEnd = startOffset + keyGroup.range.last + 1
            out.add(
                EnterpriseValueAnnotationRef(
                    rawKey = keyGroup.value,
                    canonicalKey = PropertiesSemanticParser.canonicalizeConfigKey(keyGroup.value),
                    defaultValue = defVal,
                    ownerClass = ownerClass,
                    file = path,
                    keyRange = idx.range(absStart, absEnd),
                ),
            )
        }
        for (m in CONFIG_PROPERTY_ANNOTATION_REGEX.findAll(slice)) {
            val argsGroup = m.groups[1] ?: continue
            val nameMatch = Regex("""name\s*=\s*"([A-Za-z0-9_.-]+)"""").find(argsGroup.value) ?: continue
            val keyGrp = nameMatch.groups[1] ?: continue
            val defVal = Regex("""defaultValue\s*=\s*"([^"]*)"""").find(argsGroup.value)?.groupValues?.get(1)
            val absStart = startOffset + argsGroup.range.first + keyGrp.range.first
            val absEnd = startOffset + argsGroup.range.first + keyGrp.range.last + 1
            out.add(
                EnterpriseValueAnnotationRef(
                    rawKey = keyGrp.value,
                    canonicalKey = PropertiesSemanticParser.canonicalizeConfigKey(keyGrp.value),
                    defaultValue = defVal,
                    ownerClass = ownerClass,
                    file = path,
                    keyRange = idx.range(absStart, absEnd),
                ),
            )
        }
    }

    private fun extractTopLevelClassFields(
        content: String,
        structureMasked: String,
        bodyStart: Int,
        bodyEnd: Int,
        isKotlin: Boolean,
        idx: ConfigLineIndex,
    ): List<ParsedField> {
        val fields = ArrayList<ParsedField>()
        var p = bodyStart
        while (p < bodyEnd) {
            while (p < bodyEnd && (structureMasked[p].isWhitespace() || structureMasked[p] == ';')) p++
            if (p >= bodyEnd) break
            val stmtStart = p
            var q = p
            var sawMethodParen = false
            while (q < bodyEnd) {
                val ch = structureMasked[q]
                if (ch == '(') {
                    val before = structureMasked.substring(stmtStart, q).trimEnd()
                    val lastAt = before.lastIndexOf('@')
                    val isAnn = lastAt >= 0 && before.substring(lastAt + 1).all { it.isLetterOrDigit() || it == '.' || it == '_' }
                    if (isAnn) {
                        q = skipBalanced(structureMasked, q, '(', ')')
                        continue
                    }
                    sawMethodParen = true
                    q = skipBalanced(structureMasked, q, '(', ')')
                    continue
                }
                if (ch == '{') {
                    q = skipBalanced(structureMasked, q, '{', '}')
                    break
                }
                if (ch == ';' || (isKotlin && ch == '\n' && !beforeEndsWithAnnotation(structureMasked, stmtStart, q))) {
                    q++
                    break
                }
                q++
            }

            if (!sawMethodParen) {
                val rawStmt = content.substring(stmtStart, q)
                val anns = parseAnnotations(rawStmt)
                val clean = stripAnnotationsFromHeader(rawStmt)
                    .substringBefore('=')
                    .trim()
                    .trimEnd(';')
                    .trim()
                if (isKotlin) {
                    val km = Regex("""\b(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*:\s*([A-Za-z0-9_<>,.? ]+)""").find(clean)
                    if (km != null) {
                        val fName = km.groupValues[1]
                        val fType = simplifyType(km.groupValues[2])
                        val nameOff = content.indexOf(fName, stmtStart).coerceAtLeast(stmtStart)
                        fields.add(ParsedField(fName, fType, idx.range(nameOff, nameOff + fName.length), anns))
                    }
                } else {
                    val parts = clean.split(Regex("""\s+""")).filter {
                        it.isNotEmpty() && it !in setOf("private", "protected", "public", "final", "volatile", "transient")
                    }
                    if (parts.size >= 2 && "static" !in parts && "class" !in parts && "interface" !in parts) {
                        val fName = parts.last()
                        val fType = simplifyType(parts.dropLast(1).joinToString(" "))
                        if (fName[0].isLetter() && fType.isNotEmpty()) {
                            val nameOff = content.lastIndexOf(fName, q).coerceAtLeast(stmtStart)
                            fields.add(ParsedField(fName, fType, idx.range(nameOff, nameOff + fName.length), anns))
                        }
                    }
                }
            }
            p = q.coerceAtLeast(stmtStart + 1)
        }
        return fields
    }

    private fun beforeEndsWithAnnotation(masked: String, start: Int, newlineOffset: Int): Boolean {
        val line = masked.substring(start, newlineOffset).trim()
        return line.isEmpty() || line.startsWith("@") && !line.contains("val ") && !line.contains("var ") && !line.contains("fun ")
    }

    private fun extractParameters(
        content: String,
        start: Int,
        end: Int,
        isKotlin: Boolean,
        idx: ConfigLineIndex,
    ): List<ParsedParam> {
        if (end <= start) return emptyList()
        val chunks = ArrayList<Pair<Int, Int>>()
        var p = start
        var depth = 0
        var chunkStart = start
        while (p < end) {
            when (content[p]) {
                '(', '<', '[', '{' -> depth++
                ')', '>', ']', '}' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    chunks.add(chunkStart to p)
                    chunkStart = p + 1
                }
            }
            p++
        }
        if (chunkStart < end) chunks.add(chunkStart to end)

        val out = ArrayList<ParsedParam>()
        for ((cs, ce) in chunks) {
            val raw = content.substring(cs, ce)
            if (raw.isBlank()) continue
            val anns = parseAnnotations(raw)
            val clean = stripAnnotationsFromHeader(raw).substringBefore('=').trim()
            if (clean.isEmpty()) continue
            if (isKotlin) {
                val colon = clean.indexOf(':')
                if (colon <= 0) continue
                val left = clean.substring(0, colon).trim().split(Regex("""\s+""")).lastOrNull().orEmpty()
                val rawType = clean.substring(colon + 1).trim()
                val optional = rawType.endsWith("?") || rawType.startsWith("Optional<") || raw.contains("=")
                val simpleType = simplifyType(rawType)
                val nameOff = content.indexOf(left, cs).coerceAtLeast(cs)
                out.add(ParsedParam(left, simpleType, optional, idx.range(nameOff, nameOff + left.length), anns))
            } else {
                val tokens = clean.split(Regex("""\s+""")).filter { it.isNotEmpty() && it != "final" }
                if (tokens.size < 2) continue
                val pName = tokens.last()
                val rawType = tokens.dropLast(1).joinToString(" ")
                val optional = rawType.startsWith("Optional<") || rawType.startsWith("java.util.Optional<")
                val simpleType = simplifyType(rawType)
                val nameOff = content.lastIndexOf(pName, ce).coerceAtLeast(cs)
                out.add(ParsedParam(pName, simpleType, optional, idx.range(nameOff, nameOff + pName.length), anns))
            }
        }
        return out
    }

    private fun extractClassBasePath(anns: List<ParsedAnnotation>): String? {
        for (ann in anns) {
            when (ann.simpleName) {
                "RequestMapping" -> return ann.defaultOrNamedString("path") ?: ann.defaultOrNamedString("value")
                "Path" -> return ann.defaultOrNamedString("value")
                "Controller" -> {
                    val v = ann.defaultOrNamedString("value")
                    if (!v.isNullOrBlank() && v.startsWith("/")) return v
                }
            }
        }
        return null
    }

    private fun extractRequestMethodArg(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        for (m in listOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")) {
            if (raw.contains(m)) return m
        }
        return null
    }

    private fun joinHttpPaths(prefix: String, sub: String): String {
        val p = prefix.trim()
        val s = sub.trim()
        val joined = when {
            p.isEmpty() && s.isEmpty() -> "/"
            p.isEmpty() -> if (s.startsWith("/")) s else "/$s"
            s.isEmpty() -> if (p.startsWith("/")) p else "/$p"
            else -> {
                val left = (if (p.startsWith("/")) p else "/$p").trimEnd('/')
                val right = if (s.startsWith("/")) s else "/$s"
                "$left$right"
            }
        }
        return if (joined.length > 1) joined.trimEnd('/') else joined
    }

    private fun inferMethodReturnType(
        sigWithoutAnns: String,
        methodName: String,
        afterParensSlice: String,
        isKotlin: Boolean,
    ): String {
        if (isKotlin) {
            val colon = afterParensSlice.indexOf(':')
            if (colon < 0) return ""
            return simplifyType(afterParensSlice.substring(colon + 1).substringBefore('=').trim())
        }
        val beforeName = sigWithoutAnns.substringBeforeLast(methodName).trim()
        val parts = beforeName.split(Regex("""\s+""")).filter {
            it !in setOf("public", "protected", "private", "static", "final", "synchronized", "default")
        }
        return simplifyType(parts.lastOrNull().orEmpty())
    }

    private fun extractSupertypes(slice: String, isKotlin: Boolean): List<String> {
        val cleaned = if (isKotlin) {
            val colon = slice.indexOf(':')
            if (colon < 0) return emptyList()
            slice.substring(colon + 1)
        } else {
            slice.replace(Regex("""\b(?:extends|implements)\b"""), ",")
        }
        return cleaned.split(',')
            .map { seg ->
                val withoutArgs = seg.substringBefore('(').substringBefore('<').trim()
                withoutArgs.substringAfterLast('.').trim()
            }
            .filter { it.isNotEmpty() && it[0].isUpperCase() }
    }

    private fun simplifyType(raw: String): String {
        var t = raw.trim().removeSuffix("?").trim()
        if (t.startsWith("Optional<") && t.endsWith(">")) {
            t = t.removePrefix("Optional<").removeSuffix(">").trim()
        } else if (t.startsWith("java.util.Optional<") && t.endsWith(">")) {
            t = t.removePrefix("java.util.Optional<").removeSuffix(">").trim()
        }
        val base = t.substringBefore('<').substringBefore('[').trim()
        return base.substringAfterLast('.')
    }

    private fun isScalarOrJdkBuiltinType(simpleType: String): Boolean =
        simpleType in setOf(
            "String", "Int", "int", "Integer", "Long", "long", "Boolean", "boolean",
            "Double", "double", "Float", "float", "BigDecimal", "Duration", "Instant",
            "LocalDate", "LocalDateTime", "UUID", "Path", "File", "URI", "URL",
        )

    private fun findAnnotationBlockStart(masked: String, declOffset: Int): Int {
        val lines = masked.substring(0, declOffset)
        var pos = declOffset
        while (pos > 0) {
            val prevNl = lines.lastIndexOf('\n', pos - 1)
            val lineStart = if (prevNl < 0) 0 else prevNl + 1
            val lineText = lines.substring(lineStart, pos).trim()
            if (lineText.isEmpty() || lineText.startsWith("@") ||
                lineText in setOf("public", "protected", "private", "open", "abstract", "final", "data")
            ) {
                pos = if (prevNl < 0) 0 else prevNl
                if (prevNl < 0) break
            } else {
                return pos + 1
            }
        }
        return 0
    }

    private fun parseAnnotations(text: String): List<ParsedAnnotation> {
        val out = ArrayList<ParsedAnnotation>()
        var i = 0
        val n = text.length
        while (i < n) {
            val at = text.indexOf('@', i)
            if (at < 0 || at + 1 >= n) break
            var p = at + 1
            if (!text[p].isLetter()) {
                i = p
                continue
            }
            while (p < n && (text[p].isLetterOrDigit() || text[p] == '.' || text[p] == '_')) p++
            val fullName = text.substring(at + 1, p)
            val simpleName = fullName.substringAfterLast('.')
            while (p < n && text[p].isWhitespace()) p++
            var rawArgs = ""
            if (p < n && text[p] == '(') {
                val close = skipBalanced(text, p, '(', ')')
                rawArgs = text.substring(p + 1, (close - 1).coerceAtLeast(p + 1)).trim()
                p = close
            }
            val named = LinkedHashMap<String, String>()
            var defVal: String? = null
            if (rawArgs.isNotEmpty()) {
                for (part in splitTopLevelCommas(rawArgs)) {
                    val eq = findTopLevelEquals(part)
                    if (eq > 0) {
                        val k = part.substring(0, eq).trim()
                        val v = part.substring(eq + 1).trim()
                        named[k] = v
                    } else if (defVal == null) {
                        defVal = part.trim()
                    }
                }
            }
            out.add(ParsedAnnotation(simpleName, defVal, named, rawArgs))
            i = p
        }
        return out
    }

    private fun stripAnnotationsFromHeader(raw: String): String {
        val sb = StringBuilder()
        var i = 0
        val n = raw.length
        while (i < n) {
            if (raw[i] == '@' && i + 1 < n && raw[i + 1].isLetter()) {
                var p = i + 1
                while (p < n && (raw[p].isLetterOrDigit() || raw[p] == '.' || raw[p] == '_')) p++
                while (p < n && raw[p].isWhitespace()) p++
                if (p < n && raw[p] == '(') {
                    p = skipBalanced(raw, p, '(', ')')
                }
                i = p
                continue
            }
            sb.append(raw[i])
            i++
        }
        return sb.toString()
    }

    private fun splitTopLevelCommas(args: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var inStr = false
        var start = 0
        var i = 0
        while (i < args.length) {
            val c = args[i]
            if (c == '\\' && inStr) {
                i += 2
                continue
            }
            if (c == '"') inStr = !inStr
            else if (!inStr) {
                when (c) {
                    '(', '{', '[' -> depth++
                    ')', '}', ']' -> if (depth > 0) depth--
                    ',' -> if (depth == 0) {
                        out.add(args.substring(start, i))
                        start = i + 1
                    }
                }
            }
            i++
        }
        if (start < args.length) out.add(args.substring(start))
        return out
    }

    private fun findTopLevelEquals(part: String): Int {
        var depth = 0
        var inStr = false
        var i = 0
        while (i < part.length) {
            val c = part[i]
            if (c == '\\' && inStr) {
                i += 2
                continue
            }
            if (c == '"') inStr = !inStr
            else if (!inStr) {
                when (c) {
                    '(', '{', '[' -> depth++
                    ')', '}', ']' -> if (depth > 0) depth--
                    '=' -> if (depth == 0 && (i + 1 >= part.length || part[i + 1] != '=')) return i
                }
            }
            i++
        }
        return -1
    }

    private fun skipBalanced(text: String, openIdx: Int, openChar: Char, closeChar: Char): Int {
        var depth = 0
        var i = openIdx
        while (i < text.length) {
            if (text[i] == openChar) depth++
            else if (text[i] == closeChar) {
                depth--
                if (depth == 0) return i + 1
            }
            i++
        }
        return text.length
    }

    private fun maskCommentsAndStrings(text: String, maskStrings: Boolean): String {
        val chars = text.toCharArray()
        var i = 0
        val n = chars.size
        while (i < n) {
            val c = chars[i]
            if (c == '"' || c == '\'') {
                val q = c
                i++
                while (i < n) {
                    if (chars[i] == '\\') {
                        if (maskStrings) {
                            chars[i] = ' '
                            if (i + 1 < n) chars[i + 1] = ' '
                        }
                        i += 2
                        continue
                    }
                    if (chars[i] == q) {
                        i++
                        break
                    }
                    if (maskStrings && chars[i] != '\n' && chars[i] != '\r') chars[i] = ' '
                    i++
                }
                continue
            }
            if (c == '/' && i + 1 < n && chars[i + 1] == '/') {
                while (i < n && chars[i] != '\n' && chars[i] != '\r') {
                    chars[i] = ' '
                    i++
                }
                continue
            }
            if (c == '/' && i + 1 < n && chars[i + 1] == '*') {
                chars[i] = ' '
                chars[i + 1] = ' '
                i += 2
                while (i < n) {
                    if (chars[i] == '*' && i + 1 < n && chars[i + 1] == '/') {
                        chars[i] = ' '
                        chars[i + 1] = ' '
                        i += 2
                        break
                    }
                    if (chars[i] != '\n' && chars[i] != '\r') chars[i] = ' '
                    i++
                }
                continue
            }
            i++
        }
        return String(chars)
    }

    private fun unquote(raw: String): String {
        val t = raw.trim().removePrefix("{").removeSuffix("}").trim()
        return if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            t.substring(1, t.length - 1)
        } else {
            t
        }
    }
}

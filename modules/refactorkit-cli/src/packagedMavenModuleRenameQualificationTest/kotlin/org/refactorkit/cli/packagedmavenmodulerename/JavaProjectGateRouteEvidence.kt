package org.refactorkit.cli.packagedmavenmodulerename

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.spi.ToolProvider
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal data class JavaProjectGateRouteEvidence(
    val jarPath: String,
    val jarSha256: String,
    val archiveEntrySha256: String,
    val classSha256: String,
    val javapSha256: String,
    val selectorCallOffset: Int,
    val selectorReturnOffset: Int,
    val operationKeyOffset: Int,
    val gateFactory: String,
    val plannerFactory: String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("jarPath", jarPath)
        put("jarSha256", jarSha256)
        put("archiveEntrySha256", archiveEntrySha256)
        put("classPath", PROJECT_DIAGNOSTICS_CLASS_PATH)
        put("classSha256", classSha256)
        put("javapSha256", javapSha256)
        put("selectorCallOffset", selectorCallOffset)
        put("selectorReturnOffset", selectorReturnOffset)
        put("operationKeyOffset", operationKeyOffset)
        put("gateFactory", gateFactory)
        put("plannerFactory", plannerFactory)
    }
}

internal const val JAVA_PROJECT_GATE_LOOKUP = "org/refactorkit/java/JavaProjectApplyDiagnostics.forPlan:"
private const val PROJECT_DIAGNOSTICS_CLASS = "org/refactorkit/java/JavaProjectApplyDiagnostics"
private const val PROJECT_DIAGNOSTICS_CLASS_PATH = "$PROJECT_DIAGNOSTICS_CLASS.class"
private const val PLAN = "Lorg/refactorkit/core/PatchPlan;"
private const val GATE = "Lorg/refactorkit/core/DiagnosticsGate;"
private const val FUNCTION_ONE = "Lkotlin/jvm/functions/Function1;"
private const val FUNCTION_TWO = "Lkotlin/jvm/functions/Function2;"
private val instructionPattern = Regex("^\\s*(\\d+):\\s+([a-z][a-z0-9_]*)(?:\\s+(.*))?$")

/** Bind the packaged JVM selector, its Java registration, and the lazy planner factory. */
internal fun inspectJavaProjectGateRoute(
    candidateRoot: Path,
    archive: Path,
    selectorMethod: String,
    operation: String,
    gate: String,
): JavaProjectGateRouteEvidence {
    val selector = instructions(selectorMethod)
    val call = selector.single { it.opcode == "invokevirtual" && it.comment.startsWith("Method $JAVA_PROJECT_GATE_LOOKUP") }
    val callIndex = selector.indexOf(call)
    val languageGuard = selector.take(callIndex).last { it.opcode == "ifeq" }
    val guardIndex = selector.indexOf(languageGuard)
    assertEquals("String java", selector[guardIndex - 2].comment)
    assertTrue(selector[guardIndex - 1].comment.startsWith("Method kotlin/jvm/internal/Intrinsics.areEqual:"))
    assertTrue(selector[guardIndex + 1].comment.startsWith("Field $PROJECT_DIAGNOSTICS_CLASS.INSTANCE:"))
    assertEquals(listOf("getstatic", "aload_1", "aload", "aload_3", "invokedynamic"),
        selector.subList(guardIndex + 1, callIndex).map { it.opcode })
    assertEquals("6", selector[guardIndex + 3].argument)
    assertEquals("dup", selector[callIndex + 1].opcode)
    val nonNull = selector[callIndex + 2]
    assertEquals("ifnonnull", nonNull.opcode)
    val returnOffset = nonNull.argument.toInt()
    assertEquals("areturn", selector.single { it.offset == returnOffset }.opcode)
    val fallback = selector[callIndex + 3]
    assertEquals("pop", fallback.opcode)
    assertTrue(call.offset < fallback.offset && fallback.offset < languageGuard.argument.toInt())
    assertTrue(selector.drop(callIndex + 3).takeWhile { it.offset < languageGuard.argument.toInt() }
        .any { it.comment == "String java-jdt" })

    val javaJar = Files.list(candidateRoot.resolve("lib")).use { paths ->
        paths.filter { path ->
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                path.fileName.toString().startsWith("refactorkit-java-") && path.fileName.toString().endsWith(".jar")
        }.toList().single()
    }
    val relativeJar = candidateRoot.relativize(javaJar).invariantSeparatorsPathString
    val jarHash = sha256(javaJar)
    val archiveHash = inspectArchiveEntry(archive, "refactorkit/$relativeJar").sha256
    assertEquals(archiveHash, jarHash)
    val classHash = JarFile(javaJar.toFile(), false).use { jar ->
        val entry = jar.entries().asSequence().single { it.name == PROJECT_DIAGNOSTICS_CLASS_PATH }
        jar.getInputStream(entry).use { sha256(it.readAllBytes()) }
    }
    val output = StringWriter()
    val errors = StringWriter()
    val javap = ToolProvider.findFirst("javap").orElseThrow()
    assertEquals(0, javap.run(PrintWriter(output), PrintWriter(errors), "-classpath", javaJar.toString(),
        "-p", "-v", PROJECT_DIAGNOSTICS_CLASS.replace('/', '.')), errors.toString())
    assertTrue(errors.toString().isBlank(), errors.toString())
    val bytecode = output.toString().replace("\r\n", "\n")
    val executable = bytecode.substringAfter("\n{\n")
    val methods = executable.substringBefore("\n}\n")
        .split(Regex("(?m)^  (?=\\S)")).filter(String::isNotBlank)

    fun method(name: String, descriptor: String): List<Instruction> {
        val listing = methods.single { it.lineSequence().first().contains(" $name(") }
        assertTrue(listing.lines().any { it.trim() == "descriptor: $descriptor" })
        return instructions(listing)
    }

    requireDirectLookupResult(method("forPlan", "($PLAN$FUNCTION_ONE)$GATE"))

    val initialization = instructions(methods.single { it.lineSequence().first() == "static {};" })
    val (key, registeredFactory) = registeredGateFactory(initialization, operation)
    val gateFactory = bootstrapTarget(bytecode, registeredFactory, "()$FUNCTION_TWO", "($PLAN$FUNCTION_ONE)$GATE")
    val factory = method(gateFactory, "($PLAN$FUNCTION_ONE)$GATE")
    val gateString = factory.single { it.opcode in setOf("ldc", "ldc_w") && it.comment == "String $gate" }
    val gateIndex = factory.indexOf(gateString)
    requireArgumentChecks(factory.take(gateIndex - 1), listOf("aload_0", "aload_1"))
    assertTrue(factory[gateIndex - 1].comment.startsWith("Field org/refactorkit/core/DiagnosticsGate.Companion:"))
    assertEquals("aload_0", factory[gateIndex + 1].opcode)
    val plannerFactory = bootstrapTarget(bytecode, factory[gateIndex + 2], "($PLAN)Lkotlin/jvm/functions/Function0;", "($PLAN)$GATE")
    assertTrue(factory[gateIndex + 3].comment.startsWith("Method org/refactorkit/core/DiagnosticsGate\$Companion.lazyAuthoritative:"))
    assertEquals("areturn", factory[gateIndex + 4].opcode)
    assertEquals(gateIndex + 4, factory.lastIndex)

    val planner = method(plannerFactory, "($PLAN)$GATE")
    assertEquals(listOf("new", "dup", "invokespecial", "aload_0", "invokevirtual", "areturn"), planner.map { it.opcode })
    assertEquals("class org/refactorkit/java/JavaRenameMavenModulePlanner", planner[0].comment)
    assertEquals("Method org/refactorkit/java/JavaRenameMavenModulePlanner.diagnosticsGate:($PLAN)$GATE", planner[4].comment)
    return JavaProjectGateRouteEvidence(
        relativeJar, jarHash, archiveHash, classHash, sha256(executable.toByteArray(StandardCharsets.UTF_8)),
        call.offset, returnOffset, key.offset, gateFactory, plannerFactory,
    )
}

/** The registered factory's result must be returned directly, including its provider. */
private fun requireDirectLookupResult(lookup: List<Instruction>) {
    val index = lookup.indexOfFirst { it.opcode == "getstatic" && it.comment == "Field gates:Ljava/util/Map;" }
    assertTrue(index >= 0, "Java diagnostics lookup must read the gate registry")
    requireArgumentChecks(lookup.take(index))
    val body = lookup.drop(index)
    assertEquals(
        listOf("getstatic", "aload_1", "invokevirtual", "invokeinterface", "checkcast", "dup", "ifnull",
            "aload_1", "aload_2", "invokeinterface", "checkcast", "goto", "pop", "aconst_null", "areturn"),
        body.map { it.opcode },
        "Java diagnostics lookup must return the registered gate or null directly",
    )
    assertTrue(body[2].comment.startsWith("Method org/refactorkit/core/PatchPlan.getOperation:"))
    assertTrue(body[3].comment.startsWith("InterfaceMethod java/util/Map.get:"))
    assertEquals("class kotlin/jvm/functions/Function2", body[4].comment)
    assertEquals(body[12].offset.toString(), body[6].argument)
    assertTrue(body[9].comment.startsWith("InterfaceMethod kotlin/jvm/functions/Function2.invoke:"))
    assertEquals("class org/refactorkit/core/DiagnosticsGate", body[10].comment)
    assertEquals(body[14].offset.toString(), body[11].argument)
}

private fun requireArgumentChecks(instructions: List<Instruction>, loads: List<String> = listOf("aload_1", "aload_2")) {
    assertEquals(3 * loads.size, instructions.size)
    val checks = instructions.chunked(3)
    assertEquals(loads, checks.map { it.first().opcode })
    for (check in checks) {
        assertTrue(check[1].opcode in setOf("ldc", "ldc_w"))
        assertTrue(check[2].comment.startsWith("Method kotlin/jvm/internal/Intrinsics.checkNotNullParameter:"))
    }
}

private fun registeredGateFactory(initializer: List<Instruction>, operation: String): Pair<Instruction, Instruction> {
    val allocation = initializer.indexOfFirst { it.opcode == "anewarray" && it.comment == "class kotlin/Pair" }
    assertTrue(allocation > 0, "Java diagnostics registry must initialize its pairs")
    val array = initializer[allocation + 1]
    assertEquals("astore_0", array.opcode)
    val map = initializer.takeLast(4)
    assertEquals(listOf("aload_0", "invokestatic", "putstatic", "return"), map.map { it.opcode })
    assertTrue(map[1].comment.startsWith("Method kotlin/collections/MapsKt.mapOf:"))
    assertEquals("Field gates:Ljava/util/Map;", map[2].comment)
    val slots = initializer.subList(allocation + 2, initializer.size - map.size).chunked(6)
    assertEquals(initializer[allocation - 1].integerConstant(), slots.size)
    val entries = slots.mapIndexed { slot, instructions ->
        assertEquals(6, instructions.size)
        val (load, index, key, factory, pair) = instructions
        assertEquals("aload_0", load.opcode)
        assertEquals(slot, index.integerConstant())
        assertTrue(key.opcode in setOf("ldc", "ldc_w") && key.comment.startsWith("String "))
        assertEquals("invokedynamic", factory.opcode)
        assertTrue(pair.comment.startsWith("Method kotlin/TuplesKt.to:"))
        assertEquals("aastore", instructions.last().opcode)
        key to factory
    }
    assertEquals(entries.size, entries.map { it.first.comment }.toSet().size, "Java gate registration keys must be unique")
    return entries.single { it.first.comment == "String $operation" }
}

private fun Instruction.integerConstant(): Int = when (opcode) {
    "bipush", "sipush" -> argument.toInt()
    else -> opcode.removePrefix("iconst_").toInt()
}

private data class Instruction(val offset: Int, val opcode: String, val argument: String, val comment: String)

private fun instructions(method: String): List<Instruction> = method.lines().mapNotNull { line ->
    val match = instructionPattern.matchEntire(line) ?: return@mapNotNull null
    val detail = match.groupValues[3]
    Instruction(match.groupValues[1].toInt(), match.groupValues[2],
        detail.substringBefore("//").trim(), detail.substringAfter("//", "").trim())
}

private fun bootstrapTarget(bytecode: String, instruction: Instruction, invocation: String, targetDescriptor: String): String {
    assertEquals("invokedynamic", instruction.opcode)
    val call = Regex("^InvokeDynamic #(\\d+):invoke:" + Regex.escape(invocation) + "$")
        .matchEntire(instruction.comment) ?: error("Unexpected factory invocation: " + instruction.comment)
    val number = call.groupValues[1]
    val bootstrap = bytecode.substringAfter("\nBootstrapMethods:\n").lines()
    val index = bootstrap.indexOfFirst { it.startsWith("  $number: ") }
    assertTrue(index >= 0 && bootstrap[index].contains("REF_invokeStatic java/lang/invoke/LambdaMetafactory.metafactory:"))
    val target = Regex("^\\s*#\\d+ REF_invokeStatic " + Regex.escape(PROJECT_DIAGNOSTICS_CLASS) + "\\.([^:]+):" +
        Regex.escape(targetDescriptor) + "$")
    return bootstrap.drop(index + 1).takeWhile { it.startsWith("    ") }
        .mapNotNull { target.matchEntire(it)?.groupValues?.get(1) }.single()
}

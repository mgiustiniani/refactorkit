package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KotlinSavedTestSourceSteps {
    private lateinit var temporary: Path
    private lateinit var root: Path
    private lateinit var testPath: String
    private lateinit var className: String
    private lateinit var before: Map<Path, List<Byte>>
    private lateinit var response: JsonObject
    private lateinit var classOnly: JsonObject
    private lateinit var refusals: List<String>
    private var maven = false
    private var mixed = false
    private var javaCallsKotlin = false
    private var reciprocal = false
    private lateinit var kotlinApi: Path
    private lateinit var helper: Path
    private lateinit var helperOutput: Path
    private lateinit var mixedRefusals: List<String>

    private fun setting(name: String) = requireNotNull(System.getenv("REFACTORKIT_MIXED_JVM_$name"))

    @Given("a saved Kotlin JUnit source fixture for {string}")
    fun prepare(build: String) {
        assumeTrue(listOf("FIXTURES", "MAVEN_REPOSITORY", "GRADLE", "COMPILER", "JUNIT_JAR")
            .all { !System.getenv("REFACTORKIT_MIXED_JVM_$it").isNullOrBlank() },
            "Set the mixed JVM fixture, repository, compiler and JUnit paths to run native qualification")
        maven = build.startsWith("Maven")
        reciprocal = build.endsWith("reciprocal TEST")
        javaCallsKotlin = build.endsWith("Java calls Kotlin") || reciprocal
        mixed = build.endsWith("mixed TEST") || javaCallsKotlin
        if (javaCallsKotlin && maven) assumeTrue(!System.getenv("REFACTORKIT_MIXED_JVM_MAVEN").isNullOrBlank(),
            "Set the Maven executable to qualify the real TEST compiler output")
        temporary = Files.createTempDirectory("rk-kotlin-test-source-")
        root = Files.createDirectory(temporary.resolve("project"))
        val fixture = Path.of(setting("FIXTURES")).resolve(if (maven) "maven-reactor-baseline" else "gradle-single").resolve("project")
        Files.walk(fixture).use { paths ->
            paths.filter { input -> Files.isRegularFile(input) &&
                fixture.relativize(input).none { it.toString() in setOf("target", "build", ".gradle", ".kotlin", ".refactorkit") }
            }.forEach { input ->
                val target = root.resolve(fixture.relativize(input))
                Files.createDirectories(target.parent)
                Files.copy(input, target)
            }
        }
        val junit = Path.of(setting("JUNIT_JAR"))
        val pkg = if (maven) "pkg" else "fixture"
        val testRoot = if (maven) "app/src/test/kotlin" else "spec-code/kotlin"
        className = "$pkg.CalculatorTest"
        testPath = "$testRoot/$pkg/CalculatorTest.kt"
        val test = root.resolve(testPath)
        Files.createDirectories(test.parent)
        val expression = if (mixed && (!javaCallsKotlin || reciprocal)) "JavaTestSupport.answer()" else "6 * 7"
        Files.writeString(test, """
            package $pkg
            import org.junit.Test
            class CalculatorTest {
                /* 😀 */ @Test fun verifiesAnswer() { check($expression == 42) }
                fun verifiesAnswer(value: Int): Int = value
            }
        """.trimIndent() + "\n")
        Files.writeString(test.resolveSibling("OtherCalculatorTest.kt"), "package other\nclass CalculatorTest\n")
        if (maven) {
            val pom = root.resolve("app/pom.xml")
            val javaTestRoot = if (mixed) "<sourceDir>${'$'}{project.basedir}/src/test/java</sourceDir>" else ""
            val testExecution = "<execution><id>kotlin-test</id><phase>process-test-sources</phase>" +
                "<goals><goal>test-compile</goal></goals><configuration><sourceDirs>" +
                "<sourceDir>${'$'}{project.basedir}/src/test/kotlin</sourceDir>" +
                javaTestRoot + "</sourceDirs></configuration></execution>"
            Files.writeString(pom, Files.readString(pom)
                .replace("</executions>", testExecution + "</executions>")
                .replace("</dependencies>", "<dependency><groupId>junit</groupId><artifactId>junit</artifactId>" +
                    "<version>4.13.2</version><scope>test</scope></dependency></dependencies>"))
        } else {
            val kotlinTestRoots = if (mixed) "'spec-code/kotlin', 'src/test/java'" else "'spec-code/kotlin'"
            Files.writeString(root.resolve("build.gradle"), """
                kotlin.sourceSets.named('test') { kotlin.setSrcDirs([$kotlinTestRoots]) }
                dependencies { testImplementation files('$junit') }
            """.trimIndent().let { "\n$it\n" }, StandardOpenOption.APPEND)
        }
        if (mixed) {
            val javaRoot = if (maven) "app/src/test/java" else "src/test/java"
            val output = root.resolve(if (maven) "app/target/test-classes" else "build/classes/java/test")
            helper = root.resolve("$javaRoot/$pkg/JavaTestSupport.java")
            helperOutput = output.resolve("$pkg/JavaTestSupport.class")
            Files.createDirectories(helper.parent)
            val javaExpression = if (javaCallsKotlin) "KotlinApiKt.answer()" else "42"
            Files.writeString(helper, "package $pkg; public final class JavaTestSupport { public static int answer() { return $javaExpression; } }\n")
            val configuration = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
            val sdk = configuration.getValue("jdkHome").jsonPrimitive.content
            if (javaCallsKotlin) {
                kotlinApi = test.resolveSibling("KotlinApi.kt")
                Files.writeString(kotlinApi, "package $pkg\nfun answer(): Int = 42\n")
            }
            when {
                javaCallsKotlin && !maven -> runBuild(sdk, listOf(setting("GRADLE"), "--offline", "--no-daemon",
                    "--max-workers=2", "-g", temporary.resolve("gradle-home").toString(), "testClasses"))
                javaCallsKotlin -> {
                    val settings = temporary.resolve("settings.xml")
                    Files.writeString(settings, "<settings xmlns=\"http://maven.apache.org/SETTINGS/1.0.0\"/>")
                    runBuild(sdk, listOf(setting("MAVEN"), "-o", "-s", settings.toString(), "-gs", settings.toString(),
                        "-Dmaven.repo.local=${setting("MAVEN_REPOSITORY")}", "test-compile"))
                }
                else -> runBuild(sdk, listOf(Path.of(sdk, "bin", "javac").toString(), "-g", "--release", "21",
                    "-proc:none", "-d", output.toString(), helper.toString()))
            }
        }
        before = images()
    }

    private fun runBuild(sdk: String, command: List<String>) {
        val process = ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).apply {
            environment()["JAVA_HOME"] = sdk
            environment()["MAVEN_OPTS"] = "-XX:-UsePerfData -Djava.io.tmpdir=$temporary"
        }.start()
        val log = process.inputStream.use { it.readBytes().decodeToString() }
        assertEquals(0, process.waitFor(), log)
    }

    @When("the daemon resolves reported JVM test identities with bound TEST authority")
    fun resolve() {
        withRequest { lookup, params ->
            response = lookup(params)
            assertEquals("ready", response.getValue("status").jsonPrimitive.content, response.toString())
            assertEquals(params["expectedSnapshotHash"], response["snapshotHash"])
            assertEquals(params.getValue("javaContext").jsonObject["expectedContextHash"], response["contextHash"])
            assertEquals(params["semanticLease"], response["semanticLease"])
            classOnly = lookup(params - "methodName" - "methodDescriptor")
            refusals = listOf(
                refusal(lookup(params - "methodDescriptor")),
                refusal(lookup(params + buildJsonObject { put("className", "CalculatorTest") })),
                refusal(lookup(params + buildJsonObject { put("className", className.substringBeforeLast('.') + ".JavaTest") })),
                refusal(lookup(params + buildJsonObject { put("sourceSetId", "unowned") })),
                refusal(lookup(params + buildJsonObject { put("semanticLease", "stale") })),
                refusal(lookup(params + buildJsonObject {
                    put("javaContext", JsonObject(params.getValue("javaContext").jsonObject +
                        buildJsonObject { put("expectedContextHash", "0".repeat(64)) }))
                })),
            )
        }
        if (mixed) {
            val bytecode = Files.readAllBytes(helperOutput)
            val saved = Files.readString(helper)
            val withoutBinary = try {
                Files.delete(helperOutput)
                var result = ""
                withRequest { lookup, params -> result = refusal(lookup(params)) }
                result
            } finally {
                Files.write(helperOutput, bytecode)
            }
            val stale = try {
                val changed = if (javaCallsKotlin) saved.replace("answer();", "answer() + 1;")
                    else saved.replace("return 42", "return 41")
                assertTrue(changed != saved)
                Files.writeString(helper, changed)
                var result = ""
                withRequest { lookup, params -> result = refusal(lookup(params)) }
                result
            } finally {
                Files.writeString(helper, saved)
            }
            mixedRefusals = listOf(withoutBinary, stale)
            if (reciprocal) {
                val existingMainOutput = root.resolve(if (maven) "app/target/classes" else "build/classes/java/main")
                val foreign = existingMainOutput.resolve(className.substringBeforeLast('.').replace('.', '/') + "/JavaTestSupport.class")
                Files.copy(helperOutput, foreign)
                try {
                    withRequest { lookup, params -> mixedRefusals += refusal(lookup(params)) }
                } finally {
                    Files.delete(foreign)
                }
            }
            if (javaCallsKotlin) {
                val original = Files.readString(kotlinApi)
                try {
                    Files.writeString(kotlinApi, original.replace("= 42", "= 41"))
                    withRequest { lookup, params -> mixedRefusals += refusal(lookup(params)) }
                } finally {
                    Files.writeString(kotlinApi, original)
                }
            }
        }
    }

    private fun refusal(result: JsonObject): String {
        assertEquals("refused", result.getValue("status").jsonPrimitive.content, result.toString())
        assertFalse("classLocation" in result)
        return result.getValue("failure").jsonObject.getValue("code").jsonPrimitive.content
    }

    private fun withRequest(runLookup: ((Map<String, JsonElement>) -> JsonObject, JsonObject) -> Unit) {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject) = daemon.dispatch(method, params).jsonObject
            val methods = call("server.capabilities", buildJsonObject {}).getValue("methods").jsonArray.map { it.jsonObject }
            val features = methods.single { it.getValue("name").jsonPrimitive.content == "kotlin.testSource" }
                .getValue("features").jsonObject
            assertEquals("true", features.getValue("savedJvmTestIdentity").jsonPrimitive.content)
            if (mixed) assertEquals("true", features.getValue("mixedJavaTestOutputs").jsonPrimitive.content)
            if (javaCallsKotlin) assertEquals("true", features.getValue("javaCallsKotlinTestOutputs").jsonPrimitive.content)
            if (reciprocal) assertEquals("true", features.getValue("reciprocalJavaKotlinTestOutputs").jsonPrimitive.content)
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val synchronized = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle"); put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectories(temporary.resolve("gradle-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals("synchronized", synchronized.getValue("status").jsonPrimitive.content, synchronized.toString())
            }
            val started = call("kotlin.semantic.start", compiler)
            assertEquals("started", started.getValue("status").jsonPrimitive.content, started.toString())
            val snapshotHash = started.getValue("snapshotHash")
            val context = call("project.context.aggregate", buildJsonObject {
                put("expectedSnapshotHash", snapshotHash); put("sdkHome", compiler.getValue("jdkHome"))
                put("includeGradleKotlinSourceOwnership", true)
            })
            assertEquals("available", context.getValue("status").jsonPrimitive.content, context.toString())
            val module = context.getValue("modules").jsonArray.map { it.jsonObject }.singleOrNull {
                if (maven) it["root"]?.jsonPrimitive?.content == "app" else it["projectPath"]?.jsonPrimitive?.content == ":"
            } ?: error("No evaluated module in $context")
            val selected = module.getValue("sourceSets").jsonArray.map { it.jsonObject }.singleOrNull { set ->
                val kotlinRoots = set["kotlinSourceOwnership"]?.jsonObject?.getValue("sourceRoots")
                    ?: set.getValue("sourceRoots")
                kotlinRoots.jsonArray.any { root -> testPath.startsWith(root.jsonPrimitive.content + "/") }
            } ?: error("No Kotlin TEST owner in $module")
            val authority = buildJsonObject {
                put("expectedContextHash", context.getValue("contextHash"))
                put("sdkHome", compiler.getValue("jdkHome")); put("contextSchemaVersion", context.getValue("schemaVersion"))
            }
            val params = buildJsonObject {
                put("requestId", "lookup"); put("className", className); put("methodName", "verifiesAnswer")
                put("methodDescriptor", "()V"); put("expectedSnapshotHash", snapshotHash)
                put("semanticLease", started.getValue("semanticLease")); put("javaContext", authority)
                put("providerId", module.getValue("providerId")); put("moduleId", module.getValue("id"))
                put("sourceSetId", selected.getValue("id"))
            }
            runLookup({ args -> call("kotlin.testSource", JsonObject(args)) }, params)
        }
    }

    @Then("the exact class and method locations are attested and unsafe lookups are refused")
    fun verify() {
        val content = Files.readString(root.resolve(testPath))
        val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
        for ((field, token) in mapOf("classLocation" to "CalculatorTest", "methodLocation" to "verifiesAnswer")) {
            val location = response.getValue(field).jsonObject
            assertEquals(testPath, location.getValue("path").jsonPrimitive.content)
            assertEquals(digest, location.getValue("contentSha256").jsonPrimitive.content)
            val range = location.getValue("range").jsonObject
            val line = content.lines().indexOfFirst { token in it }
            val start = content.lines()[line].indexOf(token)
            fun point(character: Int) = buildJsonObject { put("line", line); put("character", character) }
            assertEquals(point(start), range["start"])
            assertEquals(point(start + token.length), range["end"])
        }
        assertEquals(response["classLocation"], classOnly["classLocation"])
        assertFalse("methodLocation" in classOnly)
        assertEquals(listOf("kotlin.testSourceMethodAmbiguous", "kotlin.testSourceIdentityUnsupported",
            "kotlin.testSourceClassNotFound", "kotlin.testSourceOwnerUnavailable",
            "kotlin.testSourceLeaseStale", "java.context.contextStale"), refusals)
        if (mixed) {
            val expected = buildList {
                add("kotlin.testJavaOutputsUnavailable")
                add("kotlin.testJavaBinaryStale")
                if (reciprocal) add("kotlin.testJavaBinaryAmbiguous")
                if (javaCallsKotlin) add("kotlin.testKotlinBinaryStale")
            }
            assertEquals(expected, mixedRefusals)
        }
        assertEquals(before, images())
    }

    private fun images(): Map<Path, List<Byte>> = Files.walk(root).use { paths ->
        paths.filter { file -> Files.isRegularFile(file) &&
            root.relativize(file).none { it.toString() in setOf(".gradle", ".kotlin") }
        }.toList().associate { root.relativize(it) to Files.readAllBytes(it).toList() }
    }

    @After
    fun close() {
        if (::temporary.isInitialized) assertTrue(temporary.toFile().deleteRecursively())
    }
}

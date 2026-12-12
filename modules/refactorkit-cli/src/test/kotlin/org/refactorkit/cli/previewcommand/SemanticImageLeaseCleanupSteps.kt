package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse

class SemanticImageLeaseCleanupSteps {
    private lateinit var fixture: Path
    private lateinit var scratch: Path
    private lateinit var sentinel: Path
    private lateinit var lease: AutoCloseable
    private var javaImage = false
    private val contents = "fixture must survive\n".toByteArray()

    @Given("a {string} semantic image lease containing a link to a separate owned fixture")
    fun leaseWithLink(kind: String) {
        fixture = Files.createTempDirectory("lease-cleanup-owned-fixture-")
        sentinel = Files.write(fixture.resolve("sentinel"), contents)
        when (kind) {
            "Kotlin" -> createKotlinLease()
            "Java" -> createJavaLease()
            else -> error("unknown lease: $kind")
        }
        val source = Path.of(lease.javaClass.protectionDomain.codeSource.location.toURI())
        println("semanticImageLeaseSource=$source")
        System.getProperty("refactorkit.cleanup.expected.jar")?.let { expected ->
            check(Files.isSameFile(source, Path.of(expected))) { "lease was not loaded from the expected package" }
        }
        Files.createSymbolicLink(scratch.resolve("external-link"), fixture)
    }

    private fun createKotlinLease() {
        val type = Class.forName("org.refactorkit.jvm.KotlinTestSourceReads\$MainImageLease")
        lease = type.getDeclaredConstructor().newInstance() as AutoCloseable
        scratch = type.getMethod("directory").invoke(lease) as Path
    }

    private fun createJavaLease() {
        javaImage = true
        val type = Class.forName("org.refactorkit.jvm.JavaEphemeralCompiler\$ClassImageLease")
        val inputType = Class.forName("org.refactorkit.jvm.JavaEphemeralCompiler\$ClassImageInput")
        lease = type.getDeclaredConstructor().newInstance() as AutoCloseable
        val input = inputType.getDeclaredConstructor(Path::class.java, List::class.java, Int::class.javaPrimitiveType, List::class.java)
            .newInstance(fixture, emptyList<Any>(), 21, emptyList<Any>())
        val image = Files.write(fixture.resolve("image.jar"), byteArrayOf(1))
        type.getMethod("retain", inputType, Path::class.java, String::class.java).invoke(lease, input, image, "fixture")
        scratch = (type.getDeclaredField("directory").apply { isAccessible = true }.get(lease) as Path)
    }

    @When("the semantic image lease is closed")
    fun closeLease() = lease.close()

    @Then("its temporary directory is removed without changing the linked fixture")
    fun verifyIsolation() {
        assertFalse(Files.exists(scratch), "owned scratch must be removed")
        assertContentEquals(contents, Files.readAllBytes(sentinel))
        if (javaImage) assertContentEquals(byteArrayOf(1), Files.readAllBytes(fixture.resolve("image.jar")))
    }

    @After
    fun cleanup() {
        if (::scratch.isInitialized) deleteOwnedTree(scratch)
        if (::fixture.isInitialized) deleteOwnedTree(fixture)
    }

    private fun deleteOwnedTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

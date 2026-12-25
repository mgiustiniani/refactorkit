package org.refactorkit.cli.previewcommand

import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.Comparator
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.*

internal class SpdxRuntimeCoordinatesFixture(private val condition: String) : AutoCloseable {
    private val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
    private val directory = Files.createTempDirectory("rk-spdx-coordinates-")
    private val archive = directory.resolve("runtime.zip")
    private val raw = directory.resolve("upstream.json")
    private val manifest = directory.resolve("components.json")
    private val assembled = directory.resolve("assembled.json")
    private val receipt = directory.resolve("receipt.json")
    private val woodstox = condition.startsWith("Woodstox ")
    private val jnaLibffi = condition.startsWith("JNA libffi ")
    private val libffiLocator = "pkg:generic/libffi@3.4.4"
    private val libffiLicense = "LicenseRef-JNA-5.19.1-Libffi"
    private val embeddedPurls = listOf(
        "pkg:maven/com.sun.xml.bind.jaxb/isorelax@20090621",
        "pkg:maven/net.java.dev.msv/xsdlib@2022.7",
        "pkg:maven/net.java.dev.msv/msv-core@2022.7",
        "pkg:maven/relaxngDatatype/relaxngDatatype@20020414",
    )
    private val publisherArtifact = when (condition) {
        "JNA Platform publisher declaration" -> "jna-platform"
        "JNA publisher declaration", "JNA notice absent", "JNA notice declares another license",
        "JNA declaration edited after assembly" -> "jna"
        else -> if (jnaLibffi) "jna" else null
    }
    private val detectedArtifact = if (woodstox) "woodstox-core" else publisherArtifact ?: "example"
    private val detectedVersion = when {
        woodstox -> "7.1.1"
        publisherArtifact != null -> "5.19.1"
        else -> "1"
    }
    private val exactJnaJar = if (publisherArtifact == "jna" && condition !in
        setOf("JNA notice absent", "JNA notice declares another license")
    ) releaseJar("com.sun.jna.Native", "jna-5.19.1.jar") else null
    private val publisherNotice = when {
        exactJnaJar != null -> ZipFile(exactJnaJar.toFile()).use { jar ->
            jar.getInputStream(jar.getEntry("META-INF/LICENSE")).bufferedReader().use { it.readText() }
        }
        publisherArtifact == null || condition == "JNA notice absent" -> null
        condition == "JNA notice declares another license" -> "SPDX-License-Identifier: Apache-2.0\n"
        else -> "SPDX-License-Identifier: Apache-2.0 OR LGPL-2.1-or-later\n"
    }
    private val documentedJar = when {
        woodstox -> releaseJarBytes("com.ctc.wstx.stax.WstxInputFactory", "woodstox-core-7.1.1.jar",
            "Woodstox changed parent bytes")
        exactJnaJar != null -> releaseJarBytes("com.sun.jna.Native", "jna-5.19.1.jar",
            "JNA libffi changed parent bytes")
        else -> jar("detected", publisherNotice)
    }
    private val missingJar = jar("omitted")
    private val detectedPath = "lib/$detectedArtifact-$detectedVersion.jar"
    private val omittedPath = "lib/omitted-2.jar"
    private val rawPackages = mutableListOf(
        detected("SPDXRef-Example", detectedArtifact, hash(documentedJar, "SHA-1")),
        detected("SPDXRef-Nested", "nested", hash(jar("nested"), "SHA-1")),
    )
    private var images = emptyMap<Path, String>()
    private var stderr = ""
    private var exit = -1

    init {
        if (condition == "ambiguous upstream package") {
            rawPackages.add(JsonObject(rawPackages.first() + ("SPDXID" to JsonPrimitive("SPDXRef-Duplicate"))))
        }
        if (woodstox) {
            val known = if (condition == "Woodstox scanner found embedded packages") embeddedPurls else embeddedPurls.take(2)
            rawPackages.addAll(known.mapIndexed(::detectedShadedPackage))
        }
        Files.writeString(raw, buildJsonObject {
            put("spdxVersion", "SPDX-2.3")
            put("SPDXID", "SPDXRef-DOCUMENT")
            put("dataLicense", "CC0-1.0")
            put("name", "Runtime coordinates fixture")
            put("documentNamespace", "https://example.invalid/runtime-coordinates")
            putJsonObject("creationInfo") {
                put("created", "2026-11-19T00:00:00Z")
                putJsonArray("creators") { add("Tool: authored fixture") }
            }
            put("packages", JsonArray(rawPackages))
        }.toString())
        ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            zip.add("refactorkit/$detectedPath", documentedJar)
            zip.add("refactorkit/$omittedPath", missingJar)
        }
        Files.writeString(manifest, buildJsonObject {
            put("kind", "refactorkit.resolved-runtime-components/v1")
            put("sourceVersion", "0.8.0")
            put("configuration", ":modules:refactorkit-cli:runtimeClasspath")
            putJsonArray("components") {
                add(component(detectedPath, detectedArtifact, documentedJar))
                if (condition != "component missing from manifest") add(component(omittedPath, "omitted", missingJar))
            }
        }.toString())
        images = images()
    }

    fun execute() {
        invoke("assemble", "--spdx", raw.toString(), "--output", assembled.toString())
        if (exit != 0) return
        if (condition == "normalized metadata changed") {
            val text = Files.readString(assembled)
            assertContains(text, "pkg:maven/org.example/example@1")
            Files.writeString(assembled, text.replace("pkg:maven/org.example/example@1", "pkg:maven/fabricated/example@1"))
        }
        if (condition == "JNA declaration edited after assembly") {
            val document = read(assembled)
            val packages = document.getValue("packages").jsonArray.map { item ->
                val row = item.jsonObject
                if (row["SPDXID"]?.jsonPrimitive?.content != "SPDXRef-Example") row
                else JsonObject(row + ("licenseDeclared" to JsonPrimitive("Apache-2.0")))
            }
            Files.writeString(assembled, JsonObject(document + ("packages" to JsonArray(packages))).toString())
        }
        when (condition) {
            "Woodstox embedded package removed" -> removeEmbeddedPackage(embeddedPurls.last())
            "JNA libffi package removed" -> removeEmbeddedPackage(libffiLocator)
            "JNA libffi notice edited" -> editLibffiNotice()
        }
        invoke("verify", "--spdx", assembled.toString(), "--upstream-spdx", raw.toString(), "--receipt", receipt.toString())
    }

    fun verify(expected: String) {
        if (expected !in setOf("verified runtime coordinates", "verified publisher declaration",
                "verified Woodstox embedded packages", "verified JNA libffi notice")) {
            assertEquals(1, exit, stderr)
            assertEquals(expected, Json.parseToJsonElement(stderr).jsonObject.getValue("code").jsonPrimitive.content)
            assertFalse(Files.exists(receipt))
            assertEquals(expected == "SPDX_COMPONENT_METADATA_CHANGED", Files.exists(assembled))
            return
        }
        assertEquals(0, exit, stderr)
        val proof = read(receipt)
        val runtime = proof.getValue("runtimeComponents").jsonObject
        assertEquals(2, runtime.getValue("componentCount").jsonPrimitive.int)
        assertEquals(hash(Files.readAllBytes(manifest)), runtime.getValue("manifestSha256").jsonPrimitive.content)
        assertEquals("PENDING", proof.getValue("licenseReview").jsonPrimitive.content)
        assertFalse(proof.getValue("wholeReleaseQualified").jsonPrimitive.boolean)
        val packages = read(assembled).getValue("packages").jsonArray.map { it.jsonObject }
        val original = rawPackages.first()
        val updated = packages.single { it.getValue("SPDXID").jsonPrimitive.content == "SPDXRef-Example" }
        if (woodstox) {
            assertEquals(original - "externalRefs", updated - "externalRefs")
            assertEquals("pkg:maven/com.fasterxml.woodstox/woodstox-core@7.1.1", purl(updated))
            verifyEmbeddedPackages(packages)
        } else if (publisherArtifact != null) {
            val changed = setOf("externalRefs", "licenseDeclared", "licenseConcluded", "licenseComments")
            assertEquals(original - changed, updated - changed)
            assertEquals("pkg:maven/net.java.dev.jna/$detectedArtifact@5.19.1", purl(updated))
            assertEquals("Apache-2.0 OR LGPL-2.1-or-later", updated.getValue("licenseDeclared").jsonPrimitive.content)
            assertEquals("NOASSERTION", updated.getValue("licenseConcluded").jsonPrimitive.content)
            val comments = updated.getValue("licenseComments").jsonPrimitive.content
            assertContains(comments, "META-INF/LICENSE")
            assertContains(comments, hash(checkNotNull(publisherNotice).toByteArray()))
            assertContains(comments, "Apache-2.0 AND LGPL-2.1-only")
            if (jnaLibffi) verifyLibffiNotice(packages)
        } else {
            assertEquals(original - "externalRefs", updated - "externalRefs")
            assertEquals("pkg:maven/org.example/example@1", purl(updated))
        }
        assertTrue(packages.contains(rawPackages.last()))
        val omitted = packages.single { it.getValue("name").jsonPrimitive.content == "omitted" }
        assertEquals("pkg:maven/org.example/omitted@2", purl(omitted))
        assertEquals("NOASSERTION", omitted.getValue("licenseDeclared").jsonPrimitive.content)
        val checksums = omitted.getValue("checksums").jsonArray.associate { item ->
            val checksum = item.jsonObject
            checksum.getValue("algorithm").jsonPrimitive.content to checksum.getValue("checksumValue").jsonPrimitive.content
        }
        assertEquals(mapOf("SHA256" to hash(missingJar), "SHA1" to hash(missingJar, "SHA-1")), checksums)
    }

    fun preserve() = assertEquals(images, images())

    private fun releaseJar(className: String, name: String): Path {
        val artifact = Class.forName(className, false, javaClass.classLoader)
        val path = Path.of(artifact.protectionDomain.codeSource.location.toURI())
        assertEquals(name, path.fileName.toString())
        return path
    }

    private fun releaseJarBytes(className: String, name: String, modifiedCase: String): ByteArray {
        val content = Files.readAllBytes(releaseJar(className, name))
        return if (condition == modifiedCase) content + 0.toByte() else content
    }

    private fun detectedShadedPackage(index: Int, locator: String) = buildJsonObject {
        val artifact = locator.substringAfterLast('/').substringBefore('@')
        put("SPDXID", "SPDXRef-DetectorShaded-$index")
        put("name", artifact)
        put("versionInfo", locator.substringAfter('@'))
        put("sourceInfo", "acquired package info from installed java archive: /$detectedPath")
        put("downloadLocation", "NOASSERTION")
        put("filesAnalyzed", false)
        put("licenseDeclared", "NOASSERTION")
        put("licenseConcluded", "NOASSERTION")
        putJsonArray("externalRefs") {
            add(buildJsonObject {
                put("referenceCategory", "PACKAGE-MANAGER")
                put("referenceType", "purl")
                put("referenceLocator", locator)
            })
        }
    }

    private fun verifyEmbeddedPackages(packages: List<JsonObject>) {
        val relations = read(assembled).getValue("relationships").jsonArray
        val scannerSpdxIds = rawPackages.drop(2).map { it.getValue("SPDXID").jsonPrimitive.content }
        rawPackages.drop(2).forEach { assertTrue(it in packages, it.toString()) }
        for (locator in embeddedPurls) {
            val rows = packages.filter { it["externalRefs"] != null && purl(it) == locator }
            assertEquals(1, rows.size, "Expected exactly one embedded package for $locator")
            val id = rows.single().getValue("SPDXID").jsonPrimitive.content
            assertTrue(relations.any { edge ->
                val relation = edge.jsonObject
                relation.getValue("spdxElementId").jsonPrimitive.content == "SPDXRef-Example" &&
                    relation.getValue("relatedSpdxElement").jsonPrimitive.content == id &&
                    relation.getValue("relationshipType").jsonPrimitive.content == "CONTAINS"
            }, "Expected Woodstox containment for $locator")
            if (id !in scannerSpdxIds) {
                assertNull(rows.single()["checksums"], "A shaded component has no standalone packaged JAR")
                assertEquals("NOASSERTION", rows.single().getValue("licenseConcluded").jsonPrimitive.content)
            }
        }
    }

    private fun verifyLibffiNotice(packages: List<JsonObject>) {
        val document = read(assembled)
        val embedded = packages.single { it["externalRefs"] != null && purl(it) == libffiLocator }
        assertEquals("3.4.4", embedded.getValue("versionInfo").jsonPrimitive.content)
        assertEquals(libffiLicense, embedded.getValue("licenseDeclared").jsonPrimitive.content)
        assertEquals("NOASSERTION", embedded.getValue("licenseConcluded").jsonPrimitive.content)
        assertNull(embedded["checksums"])
        assertContains(embedded.getValue("sourceInfo").jsonPrimitive.content, "linux-x86-64/libjnidispatch.so")
        assertContains(embedded.getValue("sourceInfo").jsonPrimitive.content,
            "ca07953d595210082339753d9e818a1fdb40509a17a41914d9a2cb0d2df6b6af")
        val relation = buildJsonObject {
            put("spdxElementId", "SPDXRef-Example")
            put("relatedSpdxElement", embedded.getValue("SPDXID"))
            put("relationshipType", "CONTAINS")
        }
        assertTrue(relation in document.getValue("relationships").jsonArray)
        val license = document.getValue("hasExtractedLicensingInfos").jsonArray.map { it.jsonObject }
            .single { it.getValue("licenseId").jsonPrimitive.content == libffiLicense }
        val notice = Files.readString(root.resolve("qualification/spdx-2.3/notices/jna-5.19.1-libffi.txt"))
        assertEquals(notice, license.getValue("extractedText").jsonPrimitive.content)
        assertEquals("2c9c2acb9743e6b007b91350475308aee44691d96aa20eacef8e199988c8c388", hash(notice.toByteArray()))
    }

    private fun editLibffiNotice() {
        val document = read(assembled)
        val notices = document["hasExtractedLicensingInfos"]?.jsonArray ?: return
        val changed = notices.map { item ->
            val notice = item.jsonObject
            if (notice.getValue("licenseId").jsonPrimitive.content != libffiLicense) notice
            else JsonObject(notice + ("extractedText" to JsonPrimitive("Unverified replacement notice.")))
        }
        Files.writeString(assembled, JsonObject(document + ("hasExtractedLicensingInfos" to JsonArray(changed))).toString())
    }

    private fun removeEmbeddedPackage(locator: String) {
        val document = read(assembled)
        val packages = document.getValue("packages").jsonArray.map { it.jsonObject }
        val removed = packages.find { it["externalRefs"] != null && purl(it) == locator } ?: return
        val id = removed.getValue("SPDXID")
        val relationships = document.getValue("relationships").jsonArray.filter { edge ->
            id !in edge.jsonObject.values
        }
        Files.writeString(assembled, JsonObject(document + mapOf(
            "packages" to JsonArray(packages - removed),
            "relationships" to JsonArray(relationships),
        )).toString())
    }

    private fun images() = listOf(archive, raw, manifest).associateWith { hash(Files.readAllBytes(it)) }

    private fun detected(identity: String, name: String, digest: String) = buildJsonObject {
        put("SPDXID", identity)
        put("name", name)
        put("versionInfo", if (name == publisherArtifact) detectedVersion else "1")
        put("sourceInfo", "acquired package info from installed java archive: /$detectedPath")
        put("downloadLocation", "NOASSERTION")
        put("filesAnalyzed", false)
        if (name == publisherArtifact) {
            put("licenseDeclared", "NOASSERTION")
            put("licenseConcluded", "Apache-2.0 AND LGPL-2.1-only")
        } else {
            put("licenseDeclared", "Apache-2.0")
        }
        putJsonArray("checksums") {
            add(buildJsonObject { put("algorithm", "SHA1"); put("checksumValue", digest) })
        }
        putJsonArray("externalRefs") {
            add(buildJsonObject {
                put("referenceCategory", "PACKAGE-MANAGER")
                put("referenceType", "purl")
                put("referenceLocator", "pkg:maven/detected/$name@1")
            })
        }
    }

    private fun component(path: String, name: String, bytes: ByteArray) = buildJsonObject {
        put("path", path)
        put("sha256", if (condition == "component checksum mismatch") "0".repeat(64) else hash(bytes))
        put("sha1", hash(bytes, "SHA-1"))
        putJsonObject("coordinates") {
            put("kind", "module")
            val group = when {
                condition == "malformed coordinates" -> "org/invalid"
                woodstox && path == detectedPath -> "com.fasterxml.woodstox"
                name == publisherArtifact -> "net.java.dev.jna"
                else -> "org.example"
            }
            put("group", group)
            put("artifact", name)
            put("version", if (path == detectedPath) detectedVersion else "2")
        }
    }

    private fun invoke(mode: String, vararg arguments: String) {
        val log = directory.resolve("$mode.log")
        val command = listOf("python3", root.resolve("scripts/qualify-release-spdx.py").toString(), mode,
            "--archive", archive.toString(), "--version", "0.8.0",
            "--node", requireNotNull(System.getenv("REFACTORKIT_SCHEMA_NODE")),
            "--ajv-module", requireNotNull(System.getenv("REFACTORKIT_SCHEMA_AJV_MODULE")),
            "--runtime-components", manifest.toString()) + arguments
        val process = ProcessBuilder(command).redirectError(log.toFile())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.toHandle().descendants().use { children -> children.forEach { it.destroyForcibly() } }
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
            error("SPDX coordinate qualification timed out")
        }
        exit = process.exitValue()
        stderr = Files.readString(log).trim()
    }

    private fun purl(p: JsonObject) = p.getValue("externalRefs").jsonArray.single()
        .jsonObject.getValue("referenceLocator").jsonPrimitive.content

    private fun read(path: Path) = Json.parseToJsonElement(Files.readString(path)).jsonObject
    private fun hash(bytes: ByteArray, algorithm: String = "SHA-256") = MessageDigest.getInstance(algorithm)
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun jar(text: String, notice: String? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.add("fixture.txt", text.toByteArray())
            notice?.let { zip.add("META-INF/LICENSE", it.toByteArray()) }
        }
        return bytes.toByteArray()
    }

    private fun ZipOutputStream.add(name: String, bytes: ByteArray) {
        val entry = ZipEntry(name)
        entry.timeLocal = LocalDateTime.of(1980, 2, 1, 0, 0)
        putNextEntry(entry)
        write(bytes)
        closeEntry()
    }

    override fun close() {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

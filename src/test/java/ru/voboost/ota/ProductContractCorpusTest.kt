package ru.voboost.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class ProductContractCorpusTest {
    @Test
    fun copiedCorpusHasExactRecordedBytes() {
        File("src/test/resources/product/PRODUCT-CORPUS.sha256").readLines().forEach { line ->
            val expected = line.substringBefore("  ")
            val path = line.substringAfter("  ")
            val file = File(path)
            require(file.isFile) { "Missing corpus file $path" }
            require(OtaHttpTransport.sha256(file.readBytes()) == expected) { "Changed corpus file $path" }
        }
    }

    @Test
    fun sharedProductCorpusMatchesRustAcceptRejectClassification() {
        assertCorpus("channel", ChannelDocument::parse)
        assertCorpus("voboost", ProductManifest::parse)
    }

    @Test
    fun splitRuntimeRequiresDistinctOrderedOwnerAndInjector() {
        val manifest = ProductManifest.parse(File("src/test/resources/product/voboost/valid/minimal.json").readBytes())
        val injector = manifest.artifacts.single { it.file == "voboost-inject" }

        fun document(artifacts: List<ProductArtifact>): ByteArray =
            (
                "{\"schemaVersion\":1,\"releaseIdentity\":${jsonString(manifest.releaseIdentity.source)}," +
                    "\"compatibility\":${manifest.compatibility.canonical()},\"artifacts\":[" +
                    artifacts.joinToString(",", transform = ProductArtifact::canonical) + "]}\n"
            ).toByteArray()

        for (artifacts in listOf(
            manifest.artifacts.filter { it != injector },
            manifest.artifacts.map { if (it == injector) it.copy(role = "daemon") else it },
            manifest.artifacts.filter { it != injector } + injector,
        )) {
            assertThrows(Exception::class.java) { ProductManifest.parse(document(artifacts)) }
        }
    }

    @Test
    fun qnxAgentModulesAreRepeatableAndKeepExactArtifactIdentity() {
        val manifest = ProductManifest.parse(File("src/test/resources/product/voboost/valid/minimal.json").readBytes())
        val font = manifest.artifacts.single { it.file == "libagent-font-cyrillic.so" }

        fun document(added: ProductArtifact): ByteArray =
            (
                "{\"schemaVersion\":1,\"releaseIdentity\":${jsonString(manifest.releaseIdentity.source)}," +
                    "\"compatibility\":${manifest.compatibility.canonical()},\"artifacts\":[" +
                    (manifest.artifacts + added).joinToString(",", transform = ProductArtifact::canonical) + "]}\n"
            ).toByteArray()
        ProductManifest.parse(document(font.copy(file = "libagent-synthetic.so")))
        for (bad in listOf(
            font.copy(file = "libagent-synthetic.so", abi = "arm64-v8a"),
            font.copy(file = "libagent-Synthetic.so"),
            font.copy(file = "libagent-synthetic.so", role = "agent-module"),
        )) {
            assertThrows(Exception::class.java) { ProductManifest.parse(document(bad)) }
        }
    }

    @Test
    fun manifestInventoryAcceptsCanonicalAndroidAndQnxResources() {
        val manifest = ProductManifest.parse(resourceDocument())
        assertEquals(
            listOf("resource-apk", "resource-ledger", "qnx-resource-pack", "qnx-resource-ledger"),
            manifest.artifacts.takeLast(4).map { it.role },
        )
    }

    @Test
    fun rejectsInvalidResourceIdentitiesAndCompanions() {
        val doc = resourceDocument().decodeToString()
        val invalid =
            listOf(
                Triple("resource-i18n-en-launcher-a9", "resource-i18n-en-fake-a9", "Unknown artifact"),
                Triple("com.qinggan.app.launcher", "com.qinggan.app.other", "Resource APK identity rejected"),
                Triple("\"compatibilitySchema\":1", "\"compatibilitySchema\":2", "Resource APK identity rejected"),
                Triple("launcher-a9.json", "launcher-a11.json", "Resource ledger absent or identity differs"),
                Triple("a9-light.kzb", "a9-other.kzb", "QNX resource requires exact same-stem pack and ledger"),
            )
        for ((source, replacement, message) in invalid) {
            val rejected =
                assertThrows(ProductContractException::class.java) {
                    ProductManifest.parse(doc.replaceFirst(source, replacement).toByteArray())
                }
            assertEquals(message, rejected.message)
        }
    }

    private fun resourceDocument(): ByteArray {
        val base = File("src/test/resources/product/voboost/valid/minimal.json").readText().removeSuffix("]}\n")
        val hash = "a".repeat(64)
        val stem = "resource-i18n-en-launcher-a9"
        val overlay = "ru.voboost.translation.launcher.en"
        val resource =
            "{\"owner\":\"i18n-en\",\"locale\":\"en\",\"targetPackage\":\"com.qinggan.app.launcher\"," +
                "\"compatibilitySchema\":1,\"overlayPackage\":\"$overlay\"," +
                "\"coverageLedger\":{\"file\":\"$stem.json\",\"size\":1,\"sha256\":\"$hash\"}}"

        fun row(
            role: String,
            file: String,
            extra: String = "",
        ): String {
            return "{\"role\":\"$role\",\"file\":\"$file\",\"size\":1,\"sha256\":\"$hash\",\"activation\":\"agent-generation\"$extra}"
        }

        val rows =
            listOf(
                row(
                    "resource-apk",
                    "$stem.apk",
                    ",\"packageName\":\"$overlay\",\"versionCode\":1,\"certificateSha256\":\"$hash\",\"resource\":$resource",
                ),
                row("resource-ledger", "$stem.json"),
                row("qnx-resource-pack", "qnx-resource-i18n-ru-a9-light.kzb", ",\"abi\":\"qnx-aarch64\""),
                row("qnx-resource-ledger", "qnx-resource-i18n-ru-a9-light.json", ",\"abi\":\"qnx-aarch64\""),
            )
        return (base + "," + rows.joinToString(",") + "]}\n").toByteArray()
    }

    private fun assertCorpus(
        name: String,
        parser: (ByteArray) -> Any,
    ) {
        val root = File("src/test/resources/product/$name")
        root.resolve("valid").walkTopDown().filter { it.isFile && it.extension == "json" }.forEach {
            parser(it.readBytes())
        }
        root.resolve("invalid").walkTopDown().filter { it.isFile && it.extension == "json" }.forEach {
            assertThrows("Expected rejected fixture ${it.name}", Exception::class.java) { parser(it.readBytes()) }
        }
    }
}

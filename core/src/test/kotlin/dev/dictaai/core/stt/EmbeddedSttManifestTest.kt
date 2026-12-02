package dev.dictaai.core.stt

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EmbeddedSttManifestTest {

    @Test
    fun `manifiesto embebido contiene exactamente los 4 modelos con artefactos sha256 https y tamanos exactos`() {
        val models = EmbeddedSttManifest.models
        assertEquals(4, models.size)
        assertEquals(
            listOf("whisper-tiny", "whisper-base", "whisper-small", "moonshine-base-es"),
            models.map { it.id },
        )

        val sha256Regex = Regex("^[0-9a-f]{64}$")
        for (spec in models) {
            assertTrue(SttPathSanitizer.isValidModelId(spec.id), "ID invalido: ${spec.id}")
            assertTrue(spec.displayName.isNotBlank())
            assertTrue(spec.languages.isNotEmpty())
            assertTrue(spec.artifacts.isNotEmpty())
            for (artifact in spec.artifacts) {
                assertTrue(
                    artifact.url.startsWith("https://"),
                    "URL no HTTPS en ${spec.id}/${artifact.relativeName}: ${artifact.url}",
                )
                assertTrue(artifact.expectedBytes > 0L)
                assertTrue(
                    sha256Regex.matches(artifact.sha256Hex),
                    "SHA-256 invalido en ${spec.id}/${artifact.relativeName}",
                )
            }
            assertEquals(spec, EmbeddedSttManifest.findById(spec.id))
        }
        assertNull(EmbeddedSttManifest.findById("desconocido"))
        assertNull(EmbeddedSttManifest.findById("../whisper-tiny"))

        val whisperTiny = EmbeddedSttManifest.findById("whisper-tiny")!!
        assertEquals(SttEngineFamily.WHISPER, whisperTiny.family)
        assertEquals(SttDeliveryFormat.DIRECT_FILES, whisperTiny.deliveryFormat)
        assertEquals("MIT", whisperTiny.licenseName)
        assertNull(whisperTiny.licenseNotice)
        assertEquals(103_609_903L, whisperTiny.downloadBytes)
        assertEquals(103_609_903L, whisperTiny.diskRequiredBytes)
        assertEquals(
            listOf(
                Triple(
                    "tiny-encoder.int8.onnx",
                    12_937_772L,
                    "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434",
                ),
                Triple(
                    "tiny-decoder.int8.onnx",
                    89_855_401L,
                    "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925",
                ),
                Triple(
                    "tiny-tokens.txt",
                    816_730L,
                    "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126",
                ),
            ),
            whisperTiny.artifacts.map { Triple(it.relativeName, it.expectedBytes, it.sha256Hex) },
        )
        assertTrue(whisperTiny.artifacts.all { "65176e2deb88badc814a94058666cadccc29b61c" in it.url })
        assertEquals(
            whisperTiny.artifacts.associate { it.relativeName to it.expectedBytes },
            whisperTiny.requiredFiles,
        )

        val whisperBase = EmbeddedSttManifest.findById("whisper-base")!!
        assertEquals(SttEngineFamily.WHISPER, whisperBase.family)
        assertEquals(SttDeliveryFormat.DIRECT_FILES, whisperBase.deliveryFormat)
        assertEquals("MIT", whisperBase.licenseName)
        assertNull(whisperBase.licenseNotice)
        assertEquals(160_609_290L, whisperBase.downloadBytes)
        assertEquals(160_609_290L, whisperBase.diskRequiredBytes)
        assertEquals(
            listOf(
                Triple(
                    "base-encoder.int8.onnx",
                    29_120_534L,
                    "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11",
                ),
                Triple(
                    "base-decoder.int8.onnx",
                    130_672_026L,
                    "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d",
                ),
                Triple(
                    "base-tokens.txt",
                    816_730L,
                    "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126",
                ),
            ),
            whisperBase.artifacts.map { Triple(it.relativeName, it.expectedBytes, it.sha256Hex) },
        )
        assertTrue(whisperBase.artifacts.all { "bb53ee204431c90d314c1cc08d28d23e5b7927cc" in it.url })
        assertEquals(
            whisperBase.artifacts.associate { it.relativeName to it.expectedBytes },
            whisperBase.requiredFiles,
        )

        val whisperSmall = EmbeddedSttManifest.findById("whisper-small")!!
        assertEquals(SttEngineFamily.WHISPER, whisperSmall.family)
        assertEquals(SttDeliveryFormat.DIRECT_FILES, whisperSmall.deliveryFormat)
        assertEquals("MIT", whisperSmall.licenseName)
        assertNull(whisperSmall.licenseNotice)
        assertEquals(375_485_327L, whisperSmall.downloadBytes)
        assertEquals(375_485_327L, whisperSmall.diskRequiredBytes)
        assertEquals(
            listOf(
                Triple(
                    "small-encoder.int8.onnx",
                    112_442_483L,
                    "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9",
                ),
                Triple(
                    "small-decoder.int8.onnx",
                    262_226_114L,
                    "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee",
                ),
                Triple(
                    "small-tokens.txt",
                    816_730L,
                    "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126",
                ),
            ),
            whisperSmall.artifacts.map { Triple(it.relativeName, it.expectedBytes, it.sha256Hex) },
        )
        assertTrue(whisperSmall.artifacts.all { "8f3c18b358db4d1f2fc1eae49d75cd20989e4309" in it.url })
        assertEquals(
            whisperSmall.artifacts.associate { it.relativeName to it.expectedBytes },
            whisperSmall.requiredFiles,
        )

        val moonshine = EmbeddedSttManifest.findById("moonshine-base-es")!!
        assertEquals(SttEngineFamily.MOONSHINE, moonshine.family)
        assertEquals(SttDeliveryFormat.TAR_BZ2, moonshine.deliveryFormat)
        assertEquals("Moonshine AI Community License", moonshine.licenseName)
        assertNotNull(moonshine.licenseNotice)
        assertFalse(moonshine.licenseNotice.isNullOrBlank())
        assertEquals(1, moonshine.artifacts.size)
        assertEquals(
            "sherpa-onnx-moonshine-base-es-quantized-2026-02-27.tar.bz2",
            moonshine.artifacts.single().relativeName,
        )
        assertEquals(50_846_902L, moonshine.artifacts.single().expectedBytes)
        assertEquals(
            "850c3dcc5dfccc8b1feb10bb221b11d6039b6f5c626241729f46863771016383",
            moonshine.artifacts.single().sha256Hex,
        )
        assertEquals(50_846_902L, moonshine.downloadBytes)
        assertEquals(115_968_856L, moonshine.diskRequiredBytes)
        assertEquals(83_886_080L, moonshine.maxExtractedBytes)
        assertEquals(16, moonshine.maxArchiveEntries)
        assertEquals(
            mapOf(
                "encoder_model.ort" to 20_964_320L,
                "decoder_model_merged.ort" to 43_612_200L,
                "tokens.txt" to 532_090L,
                "LICENSE" to 13_344L,
            ),
            moonshine.requiredFiles,
        )
    }

    @Test
    fun `property based con semilla fija rechaza de forma determinista modelIds invalidos y rutas tar hostiles`() {
        val random = Random(42)
        val requiredFiles = setOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt", "LICENSE")
        val rootPrefix = "sherpa-onnx-moonshine-base-es-quantized-2026-02-27"

        // Limite de longitud y caracteres validos en modelId: [a-z0-9][a-z0-9-]{0,63}
        assertTrue(SttPathSanitizer.isValidModelId("a"))
        assertTrue(SttPathSanitizer.isValidModelId("a" + "b".repeat(63)))
        assertFalse(SttPathSanitizer.isValidModelId("a" + "b".repeat(64)))

        val fixedInvalidIds = listOf(
            "",
            ".",
            "..",
            "-whisper",
            "Whisper-tiny",
            "whisper tiny",
            "whisper_tiny",
            "../secret",
            "foo/bar",
            "foo\\bar",
            "id\u0000null",
            "a//b",
        )
        for (invalidId in fixedInvalidIds) {
            assertFalse(SttPathSanitizer.isValidModelId(invalidId), "Debio rechazar modelId: $invalidId")
        }

        val forbiddenChars = listOf(
            'A', 'Z', '_', ' ', '.', '/', '\\', '\u0000', ':', '*', '?', '@', '~',
        )
        val validChars = ('a'..'z').toList() + ('0'..'9').toList() + listOf('-')
        repeat(120) { idx ->
            val base = buildString {
                append(('a'..'z').random(random))
                repeat(random.nextInt(3, 12)) {
                    append(validChars.random(random))
                }
            }
            val bad = when (idx % 4) {
                0 -> {
                    val pos = random.nextInt(base.length + 1)
                    base.substring(0, pos) + forbiddenChars.random(random) + base.substring(pos)
                }
                1 -> "-" + base
                2 -> base.uppercase()
                else -> base.padEnd(65, 'a')
            }
            assertFalse(SttPathSanitizer.isValidModelId(bad), "Debio rechazar modelId generado: $bad")
        }

        // Rutas tar legitimas vs hostiles
        assertEquals(
            TarEntryClassification.RequiredFile("encoder_model.ort"),
            SttPathSanitizer.normalizeTarEntryToFlatRequiredName(
                "$rootPrefix/encoder_model.ort",
                rootPrefix,
                requiredFiles,
            ),
        )
        assertEquals(
            TarEntryClassification.IgnoredOptionalFile,
            SttPathSanitizer.normalizeTarEntryToFlatRequiredName(
                "$rootPrefix/README.md",
                rootPrefix,
                requiredFiles,
            ),
        )

        val fixedHostileTarPaths = listOf(
            "",
            ".",
            "..",
            "./",
            "../escape.txt",
            "../../etc/passwd",
            "/etc/passwd",
            "/encoder_model.ort",
            "$rootPrefix/../escape.txt",
            "$rootPrefix/../../etc/passwd",
            "$rootPrefix//encoder_model.ort",
            "a//b.txt",
            "foo\\bar\\tokens.txt",
            "$rootPrefix/tokens.txt\u0000.png",
            "\u0000",
            "C:\\Windows\\System32\\cmd.exe",
        )
        for (hostile in fixedHostileTarPaths) {
            assertEquals(
                TarEntryClassification.UnsafePath,
                SttPathSanitizer.normalizeTarEntryToFlatRequiredName(hostile, rootPrefix, requiredFiles),
                "Debio clasificar como UnsafePath: $hostile",
            )
        }

        val hostileTemplates = listOf<(String) -> String>(
            { seg -> "../$seg" },
            { seg -> "$rootPrefix/../$seg" },
            { seg -> "/etc/$seg" },
            { seg -> "$rootPrefix\\$seg" },
            { seg -> "$rootPrefix/${seg}\u0000x" },
            { seg -> "$rootPrefix//$seg" },
            { seg -> "./../$seg" },
            { seg -> "$seg/../../passwd" },
        )
        val targets = requiredFiles.toList() + listOf("passwd", "secret.txt", ".", "..")
        repeat(120) {
            val template = hostileTemplates[random.nextInt(hostileTemplates.size)]
            val candidate = template(targets.random(random))
            assertEquals(
                TarEntryClassification.UnsafePath,
                SttPathSanitizer.normalizeTarEntryToFlatRequiredName(candidate, rootPrefix, requiredFiles),
                "Debio rechazar ruta tar hostil generada: $candidate",
            )
        }
    }
}

package dev.dictaai.core.stt

object EmbeddedSttManifest {
    private const val WHISPER_TINY_COMMIT = "65176e2deb88badc814a94058666cadccc29b61c"
    private const val WHISPER_BASE_COMMIT = "bb53ee204431c90d314c1cc08d28d23e5b7927cc"
    private const val WHISPER_SMALL_COMMIT = "8f3c18b358db4d1f2fc1eae49d75cd20989e4309"

    private const val WHISPER_TOKENS_SIZE = 816_730L
    private const val WHISPER_TOKENS_SHA256 =
        "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"

    private val whisperTinySpec = directModelSpec(
        id = "whisper-tiny",
        displayName = "Whisper Tiny (int8)",
        languages = listOf("es", "en", "multilingüe"),
        licenseName = "MIT",
        licenseNotice = null,
        artifacts = listOf(
            SttArtifactSpec(
                relativeName = "tiny-encoder.int8.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/$WHISPER_TINY_COMMIT/tiny-encoder.int8.onnx",
                expectedBytes = 12_937_772L,
                sha256Hex = "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434",
            ),
            SttArtifactSpec(
                relativeName = "tiny-decoder.int8.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/$WHISPER_TINY_COMMIT/tiny-decoder.int8.onnx",
                expectedBytes = 89_855_401L,
                sha256Hex = "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925",
            ),
            SttArtifactSpec(
                relativeName = "tiny-tokens.txt",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/$WHISPER_TINY_COMMIT/tiny-tokens.txt",
                expectedBytes = WHISPER_TOKENS_SIZE,
                sha256Hex = WHISPER_TOKENS_SHA256,
            ),
        ),
    )

    private val whisperBaseSpec = directModelSpec(
        id = "whisper-base",
        displayName = "Whisper Base (int8)",
        languages = listOf("es", "en", "multilingüe"),
        licenseName = "MIT",
        licenseNotice = null,
        artifacts = listOf(
            SttArtifactSpec(
                relativeName = "base-encoder.int8.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/$WHISPER_BASE_COMMIT/base-encoder.int8.onnx",
                expectedBytes = 29_120_534L,
                sha256Hex = "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11",
            ),
            SttArtifactSpec(
                relativeName = "base-decoder.int8.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/$WHISPER_BASE_COMMIT/base-decoder.int8.onnx",
                expectedBytes = 130_672_026L,
                sha256Hex = "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d",
            ),
            SttArtifactSpec(
                relativeName = "base-tokens.txt",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/$WHISPER_BASE_COMMIT/base-tokens.txt",
                expectedBytes = WHISPER_TOKENS_SIZE,
                sha256Hex = WHISPER_TOKENS_SHA256,
            ),
        ),
    )

    private val whisperSmallSpec = directModelSpec(
        id = "whisper-small",
        displayName = "Whisper Small (int8)",
        languages = listOf("es", "en", "multilingüe"),
        licenseName = "MIT",
        licenseNotice = null,
        artifacts = listOf(
            SttArtifactSpec(
                relativeName = "small-encoder.int8.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/$WHISPER_SMALL_COMMIT/small-encoder.int8.onnx",
                expectedBytes = 112_442_483L,
                sha256Hex = "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9",
            ),
            SttArtifactSpec(
                relativeName = "small-decoder.int8.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/$WHISPER_SMALL_COMMIT/small-decoder.int8.onnx",
                expectedBytes = 262_226_114L,
                sha256Hex = "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee",
            ),
            SttArtifactSpec(
                relativeName = "small-tokens.txt",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/$WHISPER_SMALL_COMMIT/small-tokens.txt",
                expectedBytes = WHISPER_TOKENS_SIZE,
                sha256Hex = WHISPER_TOKENS_SHA256,
            ),
        ),
    )

    private val moonshineRequiredFiles = mapOf(
        "encoder_model.ort" to 20_964_320L,
        "decoder_model_merged.ort" to 43_612_200L,
        "tokens.txt" to 532_090L,
        "LICENSE" to 13_344L,
    )

    private const val MOONSHINE_ARCHIVE_BYTES = 50_846_902L

    private val moonshineBaseEsSpec = SttModelSpec(
        id = "moonshine-base-es",
        displayName = "Moonshine Base Español (quantized)",
        family = SttEngineFamily.MOONSHINE,
        deliveryFormat = SttDeliveryFormat.TAR_BZ2,
        languages = listOf("es"),
        licenseName = "Moonshine AI Community License",
        licenseNotice = "Licencia comunitaria Moonshine AI: gratuita para uso personal y proyectos no restringidos; revisa términos comerciales si aplica.",
        artifacts = listOf(
            SttArtifactSpec(
                relativeName = "sherpa-onnx-moonshine-base-es-quantized-2026-02-27.tar.bz2",
                url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-base-es-quantized-2026-02-27.tar.bz2",
                expectedBytes = MOONSHINE_ARCHIVE_BYTES,
                sha256Hex = "850c3dcc5dfccc8b1feb10bb221b11d6039b6f5c626241729f46863771016383",
            ),
        ),
        requiredFiles = moonshineRequiredFiles,
        downloadBytes = MOONSHINE_ARCHIVE_BYTES,
        diskRequiredBytes = MOONSHINE_ARCHIVE_BYTES + moonshineRequiredFiles.values.sum(),
        maxExtractedBytes = 83_886_080L,
        maxArchiveEntries = 16,
    )

    val models: List<SttModelSpec> = listOf(
        whisperTinySpec,
        whisperBaseSpec,
        whisperSmallSpec,
        moonshineBaseEsSpec,
    )

    fun findById(modelId: String): SttModelSpec? {
        if (!SttPathSanitizer.isValidModelId(modelId)) return null
        return models.firstOrNull { it.id == modelId }
    }

    private fun directModelSpec(
        id: String,
        displayName: String,
        languages: List<String>,
        licenseName: String,
        licenseNotice: String?,
        artifacts: List<SttArtifactSpec>,
    ): SttModelSpec {
        val totalBytes = artifacts.sumOf { it.expectedBytes }
        return SttModelSpec(
            id = id,
            displayName = displayName,
            family = SttEngineFamily.WHISPER,
            deliveryFormat = SttDeliveryFormat.DIRECT_FILES,
            languages = languages,
            licenseName = licenseName,
            licenseNotice = licenseNotice,
            artifacts = artifacts,
            requiredFiles = artifacts.associate { it.relativeName to it.expectedBytes },
            downloadBytes = totalBytes,
            diskRequiredBytes = totalBytes,
        )
    }
}

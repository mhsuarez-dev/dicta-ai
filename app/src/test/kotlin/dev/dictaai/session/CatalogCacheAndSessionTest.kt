package dev.dictaai.session

import dev.dictaai.core.stt.ArchiveExtractOutcome
import dev.dictaai.core.stt.ArtifactDownloadOutcome
import dev.dictaai.core.stt.CancellableHandle
import dev.dictaai.core.stt.DiskModelState
import dev.dictaai.core.stt.SttArchiveExtractor
import dev.dictaai.core.stt.SttArtifactDownloader
import dev.dictaai.core.stt.SttArtifactSpec
import dev.dictaai.core.stt.SttCatalogController
import dev.dictaai.core.stt.SttCatalogSnapshot
import dev.dictaai.core.stt.SttModelSpec
import dev.dictaai.core.stt.SttModelStorage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogCacheAndSessionTest {

    @Test
    fun `T4 lecturas de permisos desde UI leen cache en memoria sin invocar snapshot sincrono y refreshSnapshot corre en background`() {
        val spyStorage = SpyCatalogStorage(
            installedModels = mutableSetOf("whisper-tiny"),
            activeModelId = "whisper-tiny",
        )
        val catalogController = SttCatalogController(
            storage = spyStorage,
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val backgroundExecutor = Executors.newSingleThreadExecutor()
        try {
            val cache = CatalogSnapshotCache(backgroundExecutor = backgroundExecutor)

            // 1. Estado inicial vacío sin I/O síncrono
            assertNull(cache.activeModelIdFromCache())
            assertFalse(cache.hasActiveModel)
            assertEquals(0, spyStorage.snapshotReadCount.get())

            // 2. Simular snapshot lento en disco: refreshSnapshotAsync no bloquea el hilo llamador
            val enteredDiskRead = CountDownLatch(1)
            val releaseDiskRead = CountDownLatch(1)
            spyStorage.onReadActiveModel = {
                enteredDiskRead.countDown()
                assertTrue(releaseDiskRead.await(5, TimeUnit.SECONDS))
            }

            val refreshPublished = CountDownLatch(1)
            var refreshedSnapshot: SttCatalogSnapshot? = null
            cache.refreshSnapshotAsync(catalogController) { updated ->
                refreshedSnapshot = updated
                refreshPublished.countDown()
            }

            assertTrue(
                "refreshSnapshotAsync debe ejecutarse en el ejecutor de fondo",
                enteredDiskRead.await(2, TimeUnit.SECONDS),
            )

            // Mientras el ejecutor de fondo está bloqueado leyendo disco, consultas UI leen caché al instante sin tocar snapshot()
            assertNull(cache.activeModelIdFromCache())
            assertFalse(cache.hasActiveModel)
            assertEquals(1, spyStorage.snapshotReadCount.get())

            // Liberar lectura en disco -> caché en memoria se actualiza
            releaseDiskRead.countDown()
            assertTrue(refreshPublished.await(2, TimeUnit.SECONDS))
            assertEquals("whisper-tiny", refreshedSnapshot?.activeModelId)
            assertEquals("whisper-tiny", cache.activeModelIdFromCache())
            assertTrue(cache.hasActiveModel)
            assertEquals("whisper-tiny", cache.catalogUiState.value.snapshot.activeModelId)

            // Consultas repetidas desde UI nunca disparan nuevas lecturas a catalogController.snapshot()
            repeat(5) {
                assertEquals("whisper-tiny", cache.activeModelIdFromCache())
                assertTrue(cache.hasActiveModel)
            }
            assertEquals(1, spyStorage.snapshotReadCount.get())
        } finally {
            backgroundExecutor.shutdownNow()
        }
    }

    @Test
    fun `T4 publicacion serializada de snapshot no pisa actualizaciones mas recientes y DictaSessionController arranca sin bloqueo`() {
        assertNull(DictaSessionController.catalogUiState.value.snapshot.activeModelId)

        val spyStorage = SpyCatalogStorage(
            installedModels = mutableSetOf("whisper-tiny", "moonshine-base-es"),
            activeModelId = "whisper-tiny",
        )
        val catalogController = SttCatalogController(
            storage = spyStorage,
            downloader = NoOpDownloader(),
            extractor = NoOpExtractor(),
        )
        val executorA = Executors.newSingleThreadExecutor()
        val executorB = Executors.newSingleThreadExecutor()
        try {
            val cache = CatalogSnapshotCache(backgroundExecutor = executorA)
            val enteredFirst = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val secondFinished = CountDownLatch(1)
            val firstFinished = CountDownLatch(1)

            // Primera actualización adquiere lock de publicación; la segunda espera y lee el estado posterior
            executorA.execute {
                cache.updateFromCatalogSerialized(
                    catalog = catalogController,
                    transform = { state, snap ->
                        enteredFirst.countDown()
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        state.copy(snapshot = snap)
                    },
                )
                firstFinished.countDown()
            }

            assertTrue(enteredFirst.await(2, TimeUnit.SECONDS))

            executorB.execute {
                spyStorage.activeModelId = "moonshine-base-es"
                cache.updateFromCatalogSerialized(catalog = catalogController)
                secondFinished.countDown()
            }

            // La segunda publicación no puede adelantarse ni dejar un snapshot viejo al final
            assertFalse(secondFinished.await(150, TimeUnit.MILLISECONDS))

            releaseFirst.countDown()
            assertTrue(firstFinished.await(2, TimeUnit.SECONDS))
            assertTrue(secondFinished.await(2, TimeUnit.SECONDS))
            assertEquals("moonshine-base-es", cache.activeModelIdFromCache())
        } finally {
            executorA.shutdownNow()
            executorB.shutdownNow()
        }
    }

    private class SpyCatalogStorage(
        val installedModels: MutableSet<String>,
        @Volatile var activeModelId: String?,
    ) : SttModelStorage {
        val snapshotReadCount = AtomicInteger(0)
        @Volatile var onReadActiveModel: (() -> Unit)? = null

        override fun availableBytes(): Long = 10_000_000_000L

        override fun inspectModel(spec: SttModelSpec): DiskModelState =
            if (spec.id in installedModels) DiskModelState.INSTALLED else DiskModelState.NOT_INSTALLED

        override fun prepareStagingDir(modelId: String): String = "/fake/staging/$modelId"
        override fun commitStaged(spec: SttModelSpec): Boolean = true
        override fun deleteStaging(modelId: String): Boolean = true
        override fun purgeStaging(): Int = 0
        override fun deleteModel(modelId: String): Boolean = installedModels.remove(modelId)

        override fun readActiveModelId(): String? {
            snapshotReadCount.incrementAndGet()
            onReadActiveModel?.invoke()
            return activeModelId
        }

        override fun writeActiveModelId(modelId: String?) {
            activeModelId = modelId
        }
    }

    private class NoOpDownloader : SttArtifactDownloader {
        override fun downloadVerified(
            artifact: SttArtifactSpec,
            destinationPath: String,
            maxRedirects: Int,
            isCancelled: () -> Boolean,
            onRegisterCancel: (CancellableHandle) -> Unit,
            onBytesRead: (Long) -> Unit,
        ): ArtifactDownloadOutcome = ArtifactDownloadOutcome.Verified
    }

    private class NoOpExtractor : SttArchiveExtractor {
        override fun extractSafe(
            archivePath: String,
            targetDir: String,
            requiredFiles: Map<String, Long>,
            maxExtractedBytes: Long,
            maxEntries: Int,
            isCancelled: () -> Boolean,
        ): ArchiveExtractOutcome = ArchiveExtractOutcome.Extracted
    }
}

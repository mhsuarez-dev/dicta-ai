package dev.dictaai.core.stt

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SttCatalogControllerTest {

    @Test
    fun `snapshot es lectura pura sin red ni escritura y refreshIntegrity purga staging y sanea activeModelId`() {
        val storage = FakeSttModelStorage(freeBytes = 10_000_000_000L).apply {
            installedModels.add("whisper-tiny")
            corruptedModels.add("whisper-base")
            orphanStagingCount = 2
            activeModelId = "  no-existe  "
        }
        val downloader = FakeSttArtifactDownloader()
        val extractor = FakeSttArchiveExtractor()
        val controller = SttCatalogController(storage, downloader, extractor)

        val snap = controller.snapshot()
        assertEquals(0, downloader.calls.size)
        assertEquals(0, extractor.calls.size)
        assertEquals(0, storage.purgeStagingCalls)
        assertEquals(0, storage.writeActiveModelCalls)
        assertEquals(4, snap.models.size)
        assertEquals(
            ModelInstallStatus.Installed,
            snap.models.first { it.spec.id == "whisper-tiny" }.status,
        )
        assertEquals(
            ModelInstallStatus.Corrupted,
            snap.models.first { it.spec.id == "whisper-base" }.status,
        )
        assertEquals(
            ModelInstallStatus.NotInstalled,
            snap.models.first { it.spec.id == "moonshine-base-es" }.status,
        )

        // refreshIntegrity purga staging y limpia activeModelId invalido/desconocido/no instalado
        val refreshedInvalid = controller.refreshIntegrity()
        assertEquals(1, storage.purgeStagingCalls)
        assertNull(refreshedInvalid.activeModelId)
        assertNull(storage.activeModelId)

        // activeModelId apuntando a modelo no instalado o corrupto tambien se sanea
        storage.activeModelId = "whisper-small"
        val refreshedNotInstalled = controller.refreshIntegrity()
        assertNull(refreshedNotInstalled.activeModelId)

        storage.activeModelId = "whisper-base"
        val refreshedCorrupted = controller.refreshIntegrity()
        assertNull(refreshedCorrupted.activeModelId)

        // activeModelId apuntando a modelo instalado valido se conserva
        storage.activeModelId = "whisper-tiny"
        val refreshedValid = controller.refreshIntegrity()
        assertEquals("whisper-tiny", refreshedValid.activeModelId)

        // AlreadyInstalled, MeteredConfirmationRequired, ModelNotFound e INSUFFICIENT_STORAGE hacen 0 llamadas a red
        assertEquals(
            DownloadStartResult.AlreadyInstalled,
            controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertEquals(
            DownloadStartResult.MeteredConfirmationRequired,
            controller.startDownload("whisper-small", onMeteredNetwork = true, meteredConfirmed = false),
        )
        assertEquals(
            DownloadStartResult.ModelNotFound,
            controller.startDownload("inexistente", onMeteredNetwork = false, meteredConfirmed = false),
        )
        storage.freeBytes = 0L
        assertEquals(
            DownloadStartResult.Failed(CatalogError.INSUFFICIENT_STORAGE),
            controller.startDownload("whisper-small", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertEquals(0, downloader.calls.size)
        assertEquals(0, extractor.calls.size)
    }

    @Test
    fun `espacio insuficiente falla con margen exacto de 100 MiB y ENOSPC en vuelo limpia staging`() {
        val margin = 104_857_600L // 100 MiB
        val whisperTiny = EmbeddedSttManifest.findById("whisper-tiny")!!
        val moonshine = EmbeddedSttManifest.findById("moonshine-base-es")!!

        val storage = FakeSttModelStorage(freeBytes = whisperTiny.diskRequiredBytes + margin - 1L)
        val downloader = FakeSttArtifactDownloader()
        val extractor = FakeSttArchiveExtractor()
        val controller = SttCatalogController(storage, downloader, extractor)

        // 1 byte menos del margen en Whisper -> falla sin tocar red
        assertEquals(
            DownloadStartResult.Failed(CatalogError.INSUFFICIENT_STORAGE),
            controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertEquals(0, downloader.calls.size)

        // Exacto == diskRequired + 100 MiB en Whisper -> permite descargar
        storage.freeBytes = whisperTiny.diskRequiredBytes + margin
        assertEquals(
            DownloadStartResult.Completed("whisper-tiny"),
            controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertEquals(3, downloader.calls.size)
        assertTrue(storage.installedModels.contains("whisper-tiny"))

        // 1 byte menos del margen en Moonshine TAR_BZ2 -> falla sin tocar red
        storage.freeBytes = moonshine.diskRequiredBytes + margin - 1L
        assertEquals(
            DownloadStartResult.Failed(CatalogError.INSUFFICIENT_STORAGE),
            controller.startDownload("moonshine-base-es", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertEquals(3, downloader.calls.size)

        // Exacto == diskRequired + 100 MiB en Moonshine -> permite descargar y extraer
        storage.freeBytes = moonshine.diskRequiredBytes + margin
        assertEquals(
            DownloadStartResult.Completed("moonshine-base-es"),
            controller.startDownload("moonshine-base-es", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertEquals(4, downloader.calls.size)
        assertEquals(1, extractor.calls.size)
        assertTrue(storage.installedModels.contains("moonshine-base-es"))

        // ENOSPC / "No space left on device" en vuelo -> INSUFFICIENT_STORAGE limpiando staging
        storage.freeBytes = EmbeddedSttManifest.findById("whisper-base")!!.diskRequiredBytes + margin
        downloader.onDownload = { _, _, _, _, _, _ ->
            throw IOException("write failed: No space left on device (ENOSPC)")
        }
        val enospcResult = controller.startDownload("whisper-base", onMeteredNetwork = false, meteredConfirmed = false)
        assertEquals(DownloadStartResult.Failed(CatalogError.INSUFFICIENT_STORAGE), enospcResult)
        assertTrue(storage.deletedStagingIds.contains("whisper-base"))
        assertFalse(storage.installedModels.contains("whisper-base"))
    }

    @Test
    fun `red medida exige confirmacion y precedencia exacta de validaciones en startDownload`() {
        val storage = FakeSttModelStorage(freeBytes = 0L).apply {
            installedModels.add("whisper-tiny")
        }
        val downloader = FakeSttArtifactDownloader()
        val extractor = FakeSttArchiveExtractor()
        val controller = SttCatalogController(storage, downloader, extractor)

        // 1. ModelNotFound gana a todo (incluso si metered y sin espacio)
        assertEquals(
            DownloadStartResult.ModelNotFound,
            controller.startDownload("no-existe", onMeteredNetwork = true, meteredConfirmed = false),
        )

        // 2. AlreadyInstalled gana a MeteredConfirmationRequired e INSUFFICIENT_STORAGE
        assertEquals(
            DownloadStartResult.AlreadyInstalled,
            controller.startDownload("whisper-tiny", onMeteredNetwork = true, meteredConfirmed = false),
        )

        // 3. MeteredConfirmationRequired gana a INSUFFICIENT_STORAGE
        assertEquals(
            DownloadStartResult.MeteredConfirmationRequired,
            controller.startDownload("whisper-base", onMeteredNetwork = true, meteredConfirmed = false),
        )

        // 4. Con confirmacion pero sin espacio -> INSUFFICIENT_STORAGE
        assertEquals(
            DownloadStartResult.Failed(CatalogError.INSUFFICIENT_STORAGE),
            controller.startDownload("whisper-base", onMeteredNetwork = true, meteredConfirmed = true),
        )
        assertEquals(0, downloader.calls.size)

        // 5. Con confirmacion y espacio -> instala sin auto-activar
        storage.freeBytes = 10_000_000_000L
        assertEquals(
            DownloadStartResult.Completed("whisper-base"),
            controller.startDownload("whisper-base", onMeteredNetwork = true, meteredConfirmed = true),
        )
        assertTrue(storage.installedModels.contains("whisper-base"))
        assertNull(controller.snapshot().activeModelId)
    }

    @Test
    fun `exclusion mutua concurrente bloquea segunda descarga sin bloquear operaciones sobre otro modelo instalado`() {
        val storage = FakeSttModelStorage(freeBytes = 10_000_000_000L).apply {
            installedModels.add("whisper-base")
            installedModels.add("whisper-small")
        }
        val enteredDownload = CountDownLatch(1)
        val releaseDownload = CountDownLatch(1)
        val downloader = FakeSttArtifactDownloader { _, _, _, _, _, _ ->
            enteredDownload.countDown()
            assertTrue(releaseDownload.await(5, TimeUnit.SECONDS))
            ArtifactDownloadOutcome.Verified
        }
        val extractor = FakeSttArchiveExtractor()
        val controller = SttCatalogController(storage, downloader, extractor)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<DownloadStartResult> {
                controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false)
            }
            assertTrue(enteredDownload.await(5, TimeUnit.SECONDS))

            // AlreadyDownloading tiene precedencia sobre AlreadyInstalled, Metered e INSUFFICIENT_STORAGE
            assertEquals(
                DownloadStartResult.AlreadyDownloading("whisper-tiny"),
                controller.startDownload("whisper-base", onMeteredNetwork = true, meteredConfirmed = false),
            )
            assertEquals(
                DownloadStartResult.AlreadyDownloading("whisper-tiny"),
                controller.startDownload("moonshine-base-es", onMeteredNetwork = false, meteredConfirmed = false),
            )

            // refreshIntegrity durante descarga NO purga staging
            val duringSnap = controller.refreshIntegrity()
            assertEquals(0, storage.purgeStagingCalls)
            assertTrue(
                duringSnap.models.first { it.spec.id == "whisper-tiny" }.status is ModelInstallStatus.Downloading,
            )

            // selectActiveModel y deleteModel bloquean solo al modelo descargandose
            assertEquals(SelectModelResult.BusyDownloading, controller.selectActiveModel("whisper-tiny"))
            assertEquals(DeleteModelResult.BlockedWhileDownloading, controller.deleteModel("whisper-tiny"))

            // Pero permiten operar sobre otros modelos ya instalados
            assertEquals(SelectModelResult.Selected("whisper-base"), controller.selectActiveModel("whisper-base"))
            assertEquals(DeleteModelResult.Deleted("whisper-small"), controller.deleteModel("whisper-small"))

            releaseDownload.countDown()
            assertEquals(DownloadStartResult.Completed("whisper-tiny"), future.get(5, TimeUnit.SECONDS))
        } finally {
            releaseDownload.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `verifica SHA256 antes de extraer limpia staging ante fallo y conserva modelo CORRUPTED previo`() {
        val storage = FakeSttModelStorage(freeBytes = 10_000_000_000L)
        val downloader = FakeSttArtifactDownloader { artifact, _, _, _, _, _ ->
            if (artifact.relativeName.endsWith(".tar.bz2")) {
                ArtifactDownloadOutcome.Failed(CatalogError.CHECKSUM_MISMATCH)
            } else {
                ArtifactDownloadOutcome.Verified
            }
        }
        val extractor = FakeSttArchiveExtractor()
        val controller = SttCatalogController(storage, downloader, extractor)

        // Moonshine: SHA-256 invalido -> 0 llamadas al extractor y limpia staging
        val moonshineFail = controller.startDownload("moonshine-base-es", onMeteredNetwork = false, meteredConfirmed = false)
        assertEquals(DownloadStartResult.Failed(CatalogError.CHECKSUM_MISMATCH), moonshineFail)
        assertEquals(0, extractor.calls.size)
        assertTrue(storage.deletedStagingIds.contains("moonshine-base-es"))

        // Whisper: fallo en artefacto 2/3 -> limpia staging y queda NOT_INSTALLED
        var count = 0
        downloader.onDownload = { _, _, _, _, _, _ ->
            count++
            if (count == 2) ArtifactDownloadOutcome.Failed(CatalogError.HTTP_ERROR) else ArtifactDownloadOutcome.Verified
        }
        val whisperFail = controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false)
        assertEquals(DownloadStartResult.Failed(CatalogError.HTTP_ERROR), whisperFail)
        assertTrue(storage.deletedStagingIds.contains("whisper-tiny"))
        assertEquals(
            ModelInstallStatus.NotInstalled,
            controller.snapshot().models.first { it.spec.id == "whisper-tiny" }.status,
        )

        // Fallo en commitStaged limpia staging y deja NOT_INSTALLED
        downloader.onDownload = { _, _, _, _, _, _ -> ArtifactDownloadOutcome.Verified }
        storage.commitResult = false
        val commitFail = controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false)
        assertEquals(DownloadStartResult.Failed(CatalogError.STORAGE_IO_ERROR), commitFail)
        assertTrue(storage.deletedStagingIds.contains("whisper-tiny"))
        assertEquals(
            ModelInstallStatus.NotInstalled,
            controller.snapshot().models.first { it.spec.id == "whisper-tiny" }.status,
        )

        // Re-descarga fallida sobre modelo CORRUPTED conserva los restos previos intactos
        storage.commitResult = true
        storage.corruptedModels.add("whisper-base")
        downloader.onDownload = { _, _, _, _, _, _ -> ArtifactDownloadOutcome.Failed(CatalogError.NETWORK_ERROR) }
        val retryCorruptedFail = controller.startDownload("whisper-base", onMeteredNetwork = false, meteredConfirmed = false)
        assertEquals(DownloadStartResult.Failed(CatalogError.NETWORK_ERROR), retryCorruptedFail)
        assertTrue(storage.corruptedModels.contains("whisper-base"))
        assertEquals(0, storage.deleteModelCalls)
        assertEquals(
            ModelInstallStatus.Corrupted,
            controller.snapshot().models.first { it.spec.id == "whisper-base" }.status,
        )
    }

    @Test
    fun `cancelDownload retorna false en reposo y aborta durante descarga o verificacion permitiendo reintento inmediato`() {
        val storage = FakeSttModelStorage(freeBytes = 10_000_000_000L)
        val enteredDownload = CountDownLatch(1)
        val cancelTriggered = CountDownLatch(1)
        val downloader = FakeSttArtifactDownloader { _, _, _, isCancelled, onRegisterCancel, _ ->
            onRegisterCancel(object : CancellableHandle {
                override fun cancel() {
                    cancelTriggered.countDown()
                }
            })
            enteredDownload.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!isCancelled() && System.nanoTime() < deadline) {
                cancelTriggered.await(15, TimeUnit.MILLISECONDS)
            }
            if (isCancelled()) ArtifactDownloadOutcome.Cancelled else ArtifactDownloadOutcome.Verified
        }
        val extractor = FakeSttArchiveExtractor()
        val controller = SttCatalogController(storage, downloader, extractor)

        // En reposo -> false
        assertFalse(controller.cancelDownload())

        val executor = Executors.newSingleThreadExecutor()
        try {
            // 1. Cancelar durante descarga
            val downloadFuture = executor.submit<DownloadStartResult> {
                controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false)
            }
            assertTrue(enteredDownload.await(5, TimeUnit.SECONDS))
            assertTrue(controller.cancelDownload())
            assertEquals(DownloadStartResult.Cancelled, downloadFuture.get(5, TimeUnit.SECONDS))
            assertTrue(storage.deletedStagingIds.contains("whisper-tiny"))
            assertFalse(controller.cancelDownload())

            // 2. Cancelar durante VERIFYING (extraccion de Moonshine)
            val enteredVerifying = CountDownLatch(1)
            val verifyingSawStatus = AtomicBoolean(false)
            downloader.onDownload = { _, _, _, _, _, _ -> ArtifactDownloadOutcome.Verified }
            extractor.onExtract = { _, _, _, _, _, isCancelled ->
                verifyingSawStatus.set(
                    controller.snapshot().models.first { it.spec.id == "moonshine-base-es" }.status ==
                        ModelInstallStatus.Verifying,
                )
                enteredVerifying.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!isCancelled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (isCancelled()) ArchiveExtractOutcome.Cancelled else ArchiveExtractOutcome.Extracted
            }

            val verifyingFuture = executor.submit<DownloadStartResult> {
                controller.startDownload("moonshine-base-es", onMeteredNetwork = false, meteredConfirmed = false)
            }
            assertTrue(enteredVerifying.await(5, TimeUnit.SECONDS))
            assertTrue(verifyingSawStatus.get())
            assertTrue(controller.cancelDownload())
            assertEquals(DownloadStartResult.Cancelled, verifyingFuture.get(5, TimeUnit.SECONDS))
            assertTrue(storage.deletedStagingIds.contains("moonshine-base-es"))

            // Lock liberado: permite nueva descarga inmediata sin errores
            extractor.onExtract = { _, _, _, _, _, _ -> ArchiveExtractOutcome.Extracted }
            assertEquals(
                DownloadStartResult.Completed("moonshine-base-es"),
                controller.startDownload("moonshine-base-es", onMeteredNetwork = false, meteredConfirmed = false),
            )
            assertTrue(storage.installedModels.contains("moonshine-base-es"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `instalar nunca autoactiva seleccion valida integridad borrado limpia activo y path traversal es rechazado`() {
        val storage = FakeSttModelStorage(freeBytes = 10_000_000_000L)
        val downloader = FakeSttArtifactDownloader()
        val extractor = FakeSttArchiveExtractor()
        val controller = SttCatalogController(storage, downloader, extractor)

        // Instalar primero y segundo modelo nunca cambia activeModelId
        assertEquals(
            DownloadStartResult.Completed("whisper-tiny"),
            controller.startDownload("whisper-tiny", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertNull(controller.snapshot().activeModelId)

        assertEquals(
            DownloadStartResult.Completed("whisper-base"),
            controller.startDownload("whisper-base", onMeteredNetwork = false, meteredConfirmed = false),
        )
        assertNull(controller.snapshot().activeModelId)

        // Seleccion sobre no instalado y path traversal
        assertEquals(SelectModelResult.NotInstalled, controller.selectActiveModel("whisper-small"))
        assertEquals(SelectModelResult.ModelNotFound, controller.selectActiveModel("../whisper-tiny"))
        assertEquals(DeleteModelResult.ModelNotFound, controller.deleteModel("../whisper-tiny"))

        // Seleccion valida
        assertEquals(SelectModelResult.Selected("whisper-tiny"), controller.selectActiveModel("whisper-tiny"))
        assertEquals("whisper-tiny", controller.snapshot().activeModelId)

        // Si el activo se corrompe en disco, selectActiveModel retorna ModelCorrupted y limpia seleccion
        storage.installedModels.remove("whisper-tiny")
        storage.corruptedModels.add("whisper-tiny")
        assertEquals(SelectModelResult.ModelCorrupted, controller.selectActiveModel("whisper-tiny"))
        assertNull(controller.snapshot().activeModelId)
        assertNull(storage.activeModelId)

        // Seleccionar whisper-base y luego borrarlo limpia activeModelId y persiste null
        assertEquals(SelectModelResult.Selected("whisper-base"), controller.selectActiveModel("whisper-base"))
        assertEquals(DeleteModelResult.Deleted("whisper-base"), controller.deleteModel("whisper-base"))
        assertNull(controller.snapshot().activeModelId)
        assertNull(storage.activeModelId)
        assertEquals(DeleteModelResult.NotInstalled, controller.deleteModel("whisper-base"))
    }

    private class FakeSttModelStorage(
        var freeBytes: Long,
    ) : SttModelStorage {
        val installedModels = linkedSetOf<String>()
        val corruptedModels = linkedSetOf<String>()
        val deletedStagingIds = mutableListOf<String>()
        var activeModelId: String? = null
        var orphanStagingCount: Int = 0
        var purgeStagingCalls: Int = 0
        var writeActiveModelCalls: Int = 0
        var deleteModelCalls: Int = 0
        var commitResult: Boolean = true

        override fun availableBytes(): Long = freeBytes

        override fun inspectModel(spec: SttModelSpec): DiskModelState {
            return when {
                installedModels.contains(spec.id) -> DiskModelState.INSTALLED
                corruptedModels.contains(spec.id) -> DiskModelState.CORRUPTED
                else -> DiskModelState.NOT_INSTALLED
            }
        }

        override fun prepareStagingDir(modelId: String): String = "/fake/stt_models/.staging/$modelId"

        override fun commitStaged(spec: SttModelSpec): Boolean {
            if (!commitResult) return false
            corruptedModels.remove(spec.id)
            installedModels.add(spec.id)
            return true
        }

        override fun deleteStaging(modelId: String): Boolean {
            deletedStagingIds.add(modelId)
            return true
        }

        override fun purgeStaging(): Int {
            purgeStagingCalls++
            val count = orphanStagingCount
            orphanStagingCount = 0
            return count
        }

        override fun deleteModel(modelId: String): Boolean {
            deleteModelCalls++
            val removedInstalled = installedModels.remove(modelId)
            val removedCorrupted = corruptedModels.remove(modelId)
            return removedInstalled || removedCorrupted
        }

        override fun readActiveModelId(): String? = activeModelId?.trim()?.takeIf { it.isNotEmpty() }

        override fun writeActiveModelId(modelId: String?) {
            writeActiveModelCalls++
            activeModelId = modelId
        }
    }

    private class FakeSttArtifactDownloader(
        var onDownload: (
            artifact: SttArtifactSpec,
            destinationPath: String,
            maxRedirects: Int,
            isCancelled: () -> Boolean,
            onRegisterCancel: (CancellableHandle) -> Unit,
            onBytesRead: (Long) -> Unit,
        ) -> ArtifactDownloadOutcome = { artifact, _, _, _, _, onBytesRead ->
            onBytesRead(artifact.expectedBytes)
            ArtifactDownloadOutcome.Verified
        },
    ) : SttArtifactDownloader {
        val calls = mutableListOf<SttArtifactSpec>()

        override fun downloadVerified(
            artifact: SttArtifactSpec,
            destinationPath: String,
            maxRedirects: Int,
            isCancelled: () -> Boolean,
            onRegisterCancel: (CancellableHandle) -> Unit,
            onBytesRead: (Long) -> Unit,
        ): ArtifactDownloadOutcome {
            calls.add(artifact)
            return onDownload(artifact, destinationPath, maxRedirects, isCancelled, onRegisterCancel, onBytesRead)
        }
    }

    private class FakeSttArchiveExtractor(
        var onExtract: (
            archivePath: String,
            targetDir: String,
            requiredFiles: Map<String, Long>,
            maxExtractedBytes: Long,
            maxEntries: Int,
            isCancelled: () -> Boolean,
        ) -> ArchiveExtractOutcome = { _, _, _, _, _, _ -> ArchiveExtractOutcome.Extracted },
    ) : SttArchiveExtractor {
        val calls = mutableListOf<String>()

        override fun extractSafe(
            archivePath: String,
            targetDir: String,
            requiredFiles: Map<String, Long>,
            maxExtractedBytes: Long,
            maxEntries: Int,
            isCancelled: () -> Boolean,
        ): ArchiveExtractOutcome {
            calls.add(archivePath)
            return onExtract(archivePath, targetDir, requiredFiles, maxExtractedBytes, maxEntries, isCancelled)
        }
    }
}

package dev.dictaai.stt

import dev.dictaai.core.stt.ArtifactDownloadOutcome
import dev.dictaai.core.stt.CancellableHandle
import dev.dictaai.core.stt.CatalogError
import dev.dictaai.core.stt.SttArtifactSpec
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpsSttDownloaderTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun rechazaUrlsNoHttpsDowngradeYRedirectSinLocationYAceptaHastaCincoRedirects() {
        val payload = "modelo-stt-valido-1234".toByteArray()
        val sha = sha256Hex(payload)
        val openedUrls = mutableListOf<String>()

        val transport = FakeHttpTransport { url ->
            openedUrls.add(url)
            when (url) {
                "https://cdn.example/start" -> FakeHttpResponseHandle(
                    statusCode = 301,
                    headers = mapOf("Location" to "http://insecure.example/model.bin"),
                )
                "https://cdn.example/missing-loc" -> FakeHttpResponseHandle(
                    statusCode = 302,
                    headers = emptyMap(),
                )
                "https://cdn.example/hop0" -> FakeHttpResponseHandle(
                    statusCode = 301,
                    headers = mapOf("Location" to "https://cdn.example/hop1"),
                )
                "https://cdn.example/hop1" -> FakeHttpResponseHandle(
                    statusCode = 302,
                    headers = mapOf("Location" to "/hop2"),
                )
                "https://cdn.example/hop2" -> FakeHttpResponseHandle(
                    statusCode = 303,
                    headers = mapOf("Location" to "hop3"),
                )
                "https://cdn.example/hop3" -> FakeHttpResponseHandle(
                    statusCode = 307,
                    headers = mapOf("Location" to "https://cdn.example/hop4"),
                )
                "https://cdn.example/hop4" -> FakeHttpResponseHandle(
                    statusCode = 308,
                    headers = mapOf("Location" to "https://cdn.example/final.bin"),
                )
                "https://cdn.example/final.bin" -> FakeHttpResponseHandle(
                    statusCode = 200,
                    contentLength = payload.size.toLong(),
                    bodyProvider = { ByteArrayInputStream(payload) },
                )
                "https://cdn.example/too-many-0" -> FakeHttpResponseHandle(
                    statusCode = 302,
                    headers = mapOf("Location" to "https://cdn.example/hop0"),
                )
                else -> FakeHttpResponseHandle(statusCode = 404)
            }
        }
        val downloader = HttpsSttDownloader(transport = transport)

        // Esquemas prohibidos: 0 llamadas a transport
        for (badUrl in listOf("http://example.com/a.bin", "file:///etc/passwd", "ftp://example.com/a.bin", "not-a-url")) {
            val dest = File(tempDir.root, "bad-${badUrl.hashCode()}.bin").absolutePath
            val res = downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", badUrl, payload.size.toLong(), sha),
                destinationPath = dest,
                maxRedirects = 5,
                isCancelled = { false },
            )
            assertEquals(ArtifactDownloadOutcome.Failed(CatalogError.INVALID_URL), res)
        }
        assertTrue(openedUrls.isEmpty())

        // Downgrade https -> http
        val downgradeDest = File(tempDir.root, "downgrade.bin").absolutePath
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.INVALID_URL),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/start", payload.size.toLong(), sha),
                destinationPath = downgradeDest,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )
        assertEquals(listOf("https://cdn.example/start"), openedUrls)
        openedUrls.clear()

        // Redirect sin Location
        val missingLocDest = File(tempDir.root, "missing-loc.bin").absolutePath
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.INVALID_URL),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/missing-loc", payload.size.toLong(), sha),
                destinationPath = missingLocDest,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )
        openedUrls.clear()

        // 5 redirects exactos (301, 302 relativo, 303 relativo, 307, 308) -> exito
        val okDest = File(tempDir.root, "ok.bin")
        val progressReported = AtomicLong(0L)
        val okOutcome = downloader.downloadVerified(
            artifact = SttArtifactSpec("a.bin", "https://cdn.example/hop0", payload.size.toLong(), sha),
            destinationPath = okDest.absolutePath,
            maxRedirects = 5,
            isCancelled = { false },
            onBytesRead = { read -> progressReported.set(read) },
        )
        assertEquals(ArtifactDownloadOutcome.Verified, okOutcome)
        assertArrayEquals(payload, okDest.readBytes())
        assertEquals(payload.size.toLong(), progressReported.get())
        assertEquals(6, openedUrls.size)
        openedUrls.clear()

        // 6.o redirect -> TOO_MANY_REDIRECTS
        val tooManyDest = File(tempDir.root, "too-many.bin").absolutePath
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.TOO_MANY_REDIRECTS),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/too-many-0", payload.size.toLong(), sha),
                destinationPath = tooManyDest,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )
        assertEquals(6, openedUrls.size)
    }

    @Test
    fun validaErroresHttpNetworkTamanoChecksumYAbortaStreamEnCancelacion() {
        val payload = "contenido-esperado-para-sha256".toByteArray()
        val sha = sha256Hex(payload)
        val bodyBytesReadOnMismatch = AtomicLong(0L)
        val excessBytesRead = AtomicLong(0L)

        val transport = FakeHttpTransport { url ->
            when (url) {
                "https://cdn.example/404" -> FakeHttpResponseHandle(statusCode = 404)
                "https://cdn.example/500" -> FakeHttpResponseHandle(statusCode = 500)
                "https://cdn.example/206" -> FakeHttpResponseHandle(statusCode = 206)
                "https://cdn.example/304" -> FakeHttpResponseHandle(statusCode = 304)
                "https://cdn.example/timeout" -> throw SocketTimeoutException("read timed out")
                "https://cdn.example/header-mismatch" -> FakeHttpResponseHandle(
                    statusCode = 200,
                    contentLength = payload.size.toLong() + 1L,
                    bodyProvider = { CountingInputStream(ByteArrayInputStream(payload), bodyBytesReadOnMismatch) },
                )
                "https://cdn.example/chunked-short" -> FakeHttpResponseHandle(
                    statusCode = 200,
                    contentLength = -1L,
                    bodyProvider = { ByteArrayInputStream(payload.copyOf(payload.size - 1)) },
                )
                "https://cdn.example/chunked-excess" -> FakeHttpResponseHandle(
                    statusCode = 200,
                    contentLength = -1L,
                    bodyProvider = {
                        val oversized = ByteArray(1_000_000) { 'x'.code.toByte() }
                        CountingInputStream(ByteArrayInputStream(oversized), excessBytesRead)
                    },
                )
                "https://cdn.example/bad-sha" -> FakeHttpResponseHandle(
                    statusCode = 200,
                    contentLength = payload.size.toLong(),
                    bodyProvider = {
                        val tampered = payload.copyOf()
                        tampered[0] = (tampered[0].toInt() xor 0xFF).toByte()
                        ByteArrayInputStream(tampered)
                    },
                )
                else -> FakeHttpResponseHandle(statusCode = 404)
            }
        }
        val downloader = HttpsSttDownloader(transport = transport)

        // HTTP != 200 -> HTTP_ERROR
        for (code in listOf("404", "500", "206", "304")) {
            val res = downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/$code", payload.size.toLong(), sha),
                destinationPath = File(tempDir.root, "http-$code.bin").absolutePath,
                maxRedirects = 5,
                isCancelled = { false },
            )
            assertEquals(ArtifactDownloadOutcome.Failed(CatalogError.HTTP_ERROR), res)
        }

        // SocketTimeoutException -> NETWORK_ERROR
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.NETWORK_ERROR),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/timeout", payload.size.toLong(), sha),
                destinationPath = File(tempDir.root, "timeout.bin").absolutePath,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )

        // Content-Length != expectedBytes corta antes de leer body
        val hdrMismatchFile = File(tempDir.root, "hdr-mismatch.bin")
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.SIZE_MISMATCH),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/header-mismatch", payload.size.toLong(), sha),
                destinationPath = hdrMismatchFile.absolutePath,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )
        assertEquals(0L, bodyBytesReadOnMismatch.get())
        assertFalse(hdrMismatchFile.exists())

        // Chunked con expectedBytes - 1 -> SIZE_MISMATCH
        val chunkedShortFile = File(tempDir.root, "chunked-short.bin")
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.SIZE_MISMATCH),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/chunked-short", payload.size.toLong(), sha),
                destinationPath = chunkedShortFile.absolutePath,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )
        assertFalse(chunkedShortFile.exists())

        // Chunked excediendo expectedBytes -> SIZE_MISMATCH y corta lectura sin bajar 1 MB
        val chunkedExcessFile = File(tempDir.root, "chunked-excess.bin")
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.SIZE_MISMATCH),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/chunked-excess", payload.size.toLong(), sha),
                destinationPath = chunkedExcessFile.absolutePath,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )
        assertTrue(
            "Debio cortar antes de consumir el stream completo (leidos=${excessBytesRead.get()})",
            excessBytesRead.get() < 100_000L,
        )
        assertFalse(chunkedExcessFile.exists())

        // SHA-256 alterado -> CHECKSUM_MISMATCH
        val badShaFile = File(tempDir.root, "bad-sha.bin")
        assertEquals(
            ArtifactDownloadOutcome.Failed(CatalogError.CHECKSUM_MISMATCH),
            downloader.downloadVerified(
                artifact = SttArtifactSpec("a.bin", "https://cdn.example/bad-sha", payload.size.toLong(), sha),
                destinationPath = badShaFile.absolutePath,
                maxRedirects = 5,
                isCancelled = { false },
            ),
        )
        assertFalse(badShaFile.exists())

        // Cancelacion llama abort(), desbloquea stream y retorna Cancelled
        val cancelFile = File(tempDir.root, "cancel.bin")
        val streamBlocked = CountDownLatch(1)
        val abortCalled = AtomicInteger(0)
        val aborted = AtomicBoolean(false)
        val releaseRead = CountDownLatch(1)
        val blockingTransport = FakeHttpTransport {
            object : HttpResponseHandle {
                override val statusCode: Int = 200
                override val contentLength: Long = 1024L
                override fun header(name: String): String? = null
                override fun bodyStream(): InputStream = object : InputStream() {
                    override fun read(): Int {
                        val b = ByteArray(1)
                        val n = read(b, 0, 1)
                        return if (n == -1) -1 else b[0].toInt() and 0xFF
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        streamBlocked.countDown()
                        releaseRead.await(5, TimeUnit.SECONDS)
                        if (aborted.get()) throw IOException("stream aborted")
                        return -1
                    }
                }

                override fun abort() {
                    aborted.set(true)
                    abortCalled.incrementAndGet()
                    releaseRead.countDown()
                }

                override fun close() {
                    releaseRead.countDown()
                }
            }
        }
        val cancelDownloader = HttpsSttDownloader(transport = blockingTransport)
        val cancelledFlag = AtomicBoolean(false)
        val handleRef = AtomicReference<CancellableHandle?>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<ArtifactDownloadOutcome> {
                cancelDownloader.downloadVerified(
                    artifact = SttArtifactSpec("a.bin", "https://cdn.example/stream", 1024L, sha),
                    destinationPath = cancelFile.absolutePath,
                    maxRedirects = 5,
                    isCancelled = { cancelledFlag.get() },
                    onRegisterCancel = { handle -> handleRef.set(handle) },
                )
            }
            assertTrue(streamBlocked.await(5, TimeUnit.SECONDS))
            cancelledFlag.set(true)
            handleRef.get()?.cancel()
            assertEquals(ArtifactDownloadOutcome.Cancelled, future.get(5, TimeUnit.SECONDS))
            assertTrue(abortCalled.get() >= 1)
            assertFalse(cancelFile.exists())
        } finally {
            releaseRead.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun ioExceptionLocalAlAbrirOWriteDestinoRetornaStorageIoErrorYNoNetworkError() {
        val payload = "contenido-valido-para-almacenamiento".toByteArray()
        val sha = sha256Hex(payload)
        val transport = FakeHttpTransport {
            FakeHttpResponseHandle(
                statusCode = 200,
                contentLength = payload.size.toLong(),
                bodyProvider = { ByteArrayInputStream(payload) },
            )
        }
        val downloader = HttpsSttDownloader(transport = transport)

        // destinationPath apunta a un directorio existente -> FileOutputStream lanza IOException local distinta de ENOSPC
        val existingDirDest = tempDir.newFolder("destino-directorio")
        File(existingDirDest, "sentinel.txt").writeText("preservado")

        val outcome = downloader.downloadVerified(
            artifact = SttArtifactSpec("a.bin", "https://cdn.example/ok.bin", payload.size.toLong(), sha),
            destinationPath = existingDirDest.absolutePath,
            maxRedirects = 5,
            isCancelled = { false },
        )

        assertEquals(ArtifactDownloadOutcome.Failed(CatalogError.STORAGE_IO_ERROR), outcome)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private class FakeHttpTransport(
        private val handler: (String) -> HttpResponseHandle,
    ) : HttpTransport {
        override fun open(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseHandle {
            return handler(url)
        }
    }

    private class FakeHttpResponseHandle(
        override val statusCode: Int,
        override val contentLength: Long = -1L,
        private val headers: Map<String, String> = emptyMap(),
        private val bodyProvider: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) },
    ) : HttpResponseHandle {
        private val stream by lazy { bodyProvider() }

        override fun header(name: String): String? {
            return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }

        override fun bodyStream(): InputStream = stream

        override fun abort() {
            runCatching { stream.close() }
        }

        override fun close() {
            runCatching { stream.close() }
        }
    }

    private class CountingInputStream(
        private val delegate: InputStream,
        private val counter: AtomicLong,
    ) : InputStream() {
        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) counter.incrementAndGet()
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) counter.addAndGet(n.toLong())
            return n
        }

        override fun close() {
            delegate.close()
        }
    }
}

package dev.dictaai.stt

import dev.dictaai.core.stt.ArtifactDownloadOutcome
import dev.dictaai.core.stt.CancellableHandle
import dev.dictaai.core.stt.CatalogError
import dev.dictaai.core.stt.SttArtifactDownloader
import dev.dictaai.core.stt.SttArtifactSpec
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

interface HttpResponseHandle : Closeable {
    val statusCode: Int
    val contentLength: Long
    fun header(name: String): String?
    fun bodyStream(): InputStream
    fun abort()
}

interface HttpTransport {
    fun open(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseHandle
}

class HttpUrlConnectionTransport : HttpTransport {
    override fun open(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseHandle {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            connection.connect()
        } catch (t: Throwable) {
            runCatching { connection.disconnect() }
            throw t
        }
        return object : HttpResponseHandle {
            override val statusCode: Int
                get() = connection.responseCode

            override val contentLength: Long
                get() = connection.contentLengthLong

            override fun header(name: String): String? = connection.getHeaderField(name)

            override fun bodyStream(): InputStream = connection.inputStream

            override fun abort() {
                runCatching { connection.disconnect() }
            }

            override fun close() {
                runCatching { connection.disconnect() }
            }
        }
    }
}

class HttpsSttDownloader(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val transport: HttpTransport = HttpUrlConnectionTransport(),
) : SttArtifactDownloader {

    override fun downloadVerified(
        artifact: SttArtifactSpec,
        destinationPath: String,
        maxRedirects: Int,
        isCancelled: () -> Boolean,
        onRegisterCancel: (CancellableHandle) -> Unit,
        onBytesRead: (Long) -> Unit,
    ): ArtifactDownloadOutcome {
        if (!isValidHttpsUrl(artifact.url)) {
            return ArtifactDownloadOutcome.Failed(CatalogError.INVALID_URL)
        }

        val destFile = File(destinationPath)
        var currentUrl = artifact.url
        var redirects = 0

        while (true) {
            if (isCancelled()) {
                return ArtifactDownloadOutcome.Cancelled
            }

            val handle = try {
                transport.open(currentUrl, connectTimeoutMs, readTimeoutMs)
            } catch (e: IOException) {
                return if (isCancelled()) {
                    ArtifactDownloadOutcome.Cancelled
                } else {
                    ArtifactDownloadOutcome.Failed(mapIoError(e, defaultError = CatalogError.NETWORK_ERROR))
                }
            } catch (_: Throwable) {
                return ArtifactDownloadOutcome.Failed(CatalogError.NETWORK_ERROR)
            }

            onRegisterCancel(object : CancellableHandle {
                override fun cancel() {
                    handle.abort()
                }
            })

            if (isCancelled()) {
                runCatching { handle.abort() }
                runCatching { handle.close() }
                return ArtifactDownloadOutcome.Cancelled
            }

            var nextRedirectUrl: String? = null
            var outcome: ArtifactDownloadOutcome? = null

            try {
                val status = handle.statusCode
                if (status in REDIRECT_CODES) {
                    if (redirects >= maxRedirects) {
                        outcome = ArtifactDownloadOutcome.Failed(CatalogError.TOO_MANY_REDIRECTS)
                    } else {
                        val resolved = resolveHttpsRedirect(currentUrl, handle.header("Location"))
                        if (resolved == null) {
                            outcome = ArtifactDownloadOutcome.Failed(CatalogError.INVALID_URL)
                        } else {
                            nextRedirectUrl = resolved
                            redirects++
                        }
                    }
                } else if (status != HttpURLConnection.HTTP_OK) {
                    outcome = ArtifactDownloadOutcome.Failed(CatalogError.HTTP_ERROR)
                } else {
                    val declaredLength = handle.contentLength
                    if (declaredLength >= 0L && declaredLength != artifact.expectedBytes) {
                        outcome = ArtifactDownloadOutcome.Failed(CatalogError.SIZE_MISMATCH)
                    } else {
                        outcome = streamAndVerify(
                            handle = handle,
                            destFile = destFile,
                            expectedBytes = artifact.expectedBytes,
                            expectedSha256Hex = artifact.sha256Hex,
                            isCancelled = isCancelled,
                            onBytesRead = onBytesRead,
                        )
                    }
                }
            } catch (e: IOException) {
                outcome = if (isCancelled()) {
                    ArtifactDownloadOutcome.Cancelled
                } else {
                    ArtifactDownloadOutcome.Failed(mapIoError(e, defaultError = CatalogError.NETWORK_ERROR))
                }
            } catch (_: Throwable) {
                outcome = ArtifactDownloadOutcome.Failed(CatalogError.NETWORK_ERROR)
            } finally {
                runCatching { handle.close() }
            }

            if (outcome != null) {
                if (outcome !is ArtifactDownloadOutcome.Verified) {
                    runCatching { destFile.delete() }
                }
                return outcome
            }

            currentUrl = nextRedirectUrl!!
        }
    }

    private fun streamAndVerify(
        handle: HttpResponseHandle,
        destFile: File,
        expectedBytes: Long,
        expectedSha256Hex: String,
        isCancelled: () -> Boolean,
        onBytesRead: (Long) -> Unit,
    ): ArtifactDownloadOutcome {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var totalRead = 0L
        var input: InputStream? = null
        var output: FileOutputStream? = null
        var verified = false

        try {
            val parentReady = try {
                destFile.parentFile?.let { parent ->
                    parent.exists() || parent.mkdirs() || parent.isDirectory
                } ?: true
            } catch (e: IOException) {
                return ArtifactDownloadOutcome.Failed(mapIoError(e, defaultError = CatalogError.STORAGE_IO_ERROR))
            }
            if (!parentReady) {
                return ArtifactDownloadOutcome.Failed(CatalogError.STORAGE_IO_ERROR)
            }

            input = try {
                handle.bodyStream()
            } catch (e: IOException) {
                return if (isCancelled()) {
                    ArtifactDownloadOutcome.Cancelled
                } else {
                    ArtifactDownloadOutcome.Failed(CatalogError.NETWORK_ERROR)
                }
            }

            output = try {
                FileOutputStream(destFile)
            } catch (e: IOException) {
                return ArtifactDownloadOutcome.Failed(mapIoError(e, defaultError = CatalogError.STORAGE_IO_ERROR))
            }

            while (true) {
                if (isCancelled()) {
                    return ArtifactDownloadOutcome.Cancelled
                }
                val remainingPlusOne = ((expectedBytes - totalRead) + 1L)
                    .coerceIn(1L, buffer.size.toLong())
                    .toInt()
                val bytesRead = try {
                    input.read(buffer, 0, remainingPlusOne)
                } catch (e: IOException) {
                    return if (isCancelled()) {
                        ArtifactDownloadOutcome.Cancelled
                    } else {
                        ArtifactDownloadOutcome.Failed(CatalogError.NETWORK_ERROR)
                    }
                }
                if (bytesRead == -1) break

                totalRead += bytesRead
                if (totalRead > expectedBytes) {
                    return ArtifactDownloadOutcome.Failed(CatalogError.SIZE_MISMATCH)
                }

                try {
                    output.write(buffer, 0, bytesRead)
                } catch (e: IOException) {
                    return ArtifactDownloadOutcome.Failed(mapIoError(e, defaultError = CatalogError.STORAGE_IO_ERROR))
                }
                digest.update(buffer, 0, bytesRead)
                onBytesRead(totalRead)
            }

            try {
                output.flush()
                output.close()
                output = null
            } catch (e: IOException) {
                return ArtifactDownloadOutcome.Failed(mapIoError(e, defaultError = CatalogError.STORAGE_IO_ERROR))
            }

            if (isCancelled()) {
                return ArtifactDownloadOutcome.Cancelled
            }
            if (totalRead != expectedBytes) {
                return ArtifactDownloadOutcome.Failed(CatalogError.SIZE_MISMATCH)
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(expectedSha256Hex, ignoreCase = true)) {
                return ArtifactDownloadOutcome.Failed(CatalogError.CHECKSUM_MISMATCH)
            }
            verified = true
            return ArtifactDownloadOutcome.Verified
        } finally {
            runCatching { output?.close() }
            runCatching { input?.close() }
            if (!verified) {
                runCatching { destFile.delete() }
            }
        }
    }

    private fun isValidHttpsUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
    }

    private fun resolveHttpsRedirect(currentUrl: String, locationHeader: String?): String? {
        val trimmed = locationHeader?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val resolved = runCatching { URI(currentUrl).resolve(trimmed) }.getOrNull() ?: return null
        if (!resolved.scheme.equals("https", ignoreCase = true)) return null
        if (resolved.host.isNullOrBlank()) return null
        return resolved.toString()
    }

    private fun mapIoError(e: IOException, defaultError: CatalogError): CatalogError {
        val msg = e.message.orEmpty()
        return if (
            msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space left", ignoreCase = true) ||
            msg.contains("Not enough space", ignoreCase = true)
        ) {
            CatalogError.INSUFFICIENT_STORAGE
        } else {
            defaultError
        }
    }

    private companion object {
        const val BUFFER_SIZE = 16 * 1024
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}

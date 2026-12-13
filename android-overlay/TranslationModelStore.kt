package com.meta.wearable.dat.externalsampleapps.cameraaccess.translation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Downloads, verifies, installs and deletes Firefox translation models on explicit user action only
 * (same rules as voice/WakeModelStore.kt):
 *
 * - Pinned HTTPS URLs on Mozilla's model bucket ([TranslationModels]), no redirects, exact Content-Length,
 *   pinned SHA-256 of each .gz and of its decompressed content ([GzipModelInstaller]).
 * - App-private, non-backed-up storage (`noBackupFilesDir/translation-models/<pair>`), never shared.
 * - A pair counts as installed only when all files and the install marker are present.
 * - No automatic retry: a failure is reported once and the user decides.
 * - Downloads only: translation itself never uses the network ([BergamotBackend] reads the installed files).
 */
class TranslationModelStore(context: Context) {
    private val root = File(context.applicationContext.noBackupFilesDir, "translation-models")

    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** One download at a time, so two requests can never share a staging directory. */
    private val downloadLock = Mutex()

    private fun pairDir(spec: TranslationModelSpec) = File(root, spec.pair.id)

    /** Installed model directory for [pair], or null. */
    fun modelDir(pair: LanguagePair): File? {
        val spec = TranslationModels.spec(pair) ?: return null
        val dir = File(pairDir(spec), "model")
        val marker = File(pairDir(spec), MARKER)
        if (!marker.isFile || marker.readText().trim() != spec.installId) return null
        return dir.takeIf { d -> spec.files.all { File(d, it.fileName).length() == it.bytes } }
    }

    fun isInstalled(pair: LanguagePair): Boolean = modelDir(pair) != null

    fun installedPairs(): Set<LanguagePair> = TranslationModels.ALL.map { it.pair }.filter { isInstalled(it) }.toSet()

    fun installedBytes(pair: LanguagePair): Long = modelDir(pair)?.listFiles()?.sumOf { it.length() } ?: 0L

    /**
     * Download and install [spec]. [onProgress] receives (bytes, total) on the IO thread. Cancelling the coroutine
     * aborts and cleans up. Throws IOException with a user-facing message.
     */
    suspend fun download(spec: TranslationModelSpec, onProgress: (Long, Long) -> Unit) = downloadLock.withLock {
        withContext(Dispatchers.IO) { downloadLocked(spec, onProgress) }
    }

    private suspend fun downloadLocked(spec: TranslationModelSpec, onProgress: (Long, Long) -> Unit) {
        require(TranslationModels.spec(spec.pair) == spec) { "Unknown translation model" }
        val dir = pairDir(spec)
        dir.mkdirs()
        val staging = File(dir, "staging")
        staging.deleteRecursively()
        val needed = spec.downloadBytes + spec.installedBytes + 20_000_000L
        if (dir.usableSpace < needed) throw IOException("Not enough free storage: about ${needed / 1_000_000} MB needed")
        val total = spec.downloadBytes
        var done = 0L
        try {
            if (!staging.mkdirs()) throw IOException("Could not create the model folder")
            for (file in spec.files) {
                val url = TranslationModels.BASE_URL + file.path
                require(url.startsWith("https://"))
                val gz = File(staging, file.fileName + ".gz")
                fetch(url, gz, file.gzBytes) { received -> onProgress(done + received, total) }
                coroutineContext.ensureActive()
                GzipModelInstaller.install(gz, File(staging, file.fileName), file)
                gz.delete()
                done += file.gzBytes
            }
            val target = File(dir, "model")
            File(dir, MARKER).delete()
            target.deleteRecursively()
            if (!staging.renameTo(target)) throw IOException("Could not install the model")
            File(dir, MARKER).writeText(spec.installId)
            onProgress(total, total)
        } finally {
            staging.deleteRecursively()
        }
    }

    private suspend fun fetch(url: String, out: File, expected: Long, onProgress: (Long) -> Unit) {
        // identity: the pins are of the stored .gz bytes, so OkHttp must not transparently decompress.
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Download failed: empty response")
            val length = body.contentLength()
            if (length != -1L && length != expected) throw IOException("Download failed: unexpected size ($length bytes)")
            var received = 0L
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        received += n
                        if (received > expected) throw IOException("Download failed: larger than expected")
                        output.write(buffer, 0, n)
                        if (received - lastReport >= 500_000L) {
                            lastReport = received
                            onProgress(received)
                        }
                    }
                }
            }
            if (received != expected) throw IOException("Download incomplete ($received of $expected bytes)")
        }
    }

    /** Delete an installed model. The caller must release it from the engine first. */
    fun delete(pair: LanguagePair): Boolean {
        val spec = TranslationModels.spec(pair) ?: return false
        return pairDir(spec).deleteRecursively()
    }

    private companion object {
        const val MARKER = "installed.id"
    }
}

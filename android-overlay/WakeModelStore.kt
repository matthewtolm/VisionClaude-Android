package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

sealed class WakeModelState {
    /** English: included in the APK. */
    object Bundled : WakeModelState()
    object NotInstalled : WakeModelState()
    data class Installed(val bytes: Long) : WakeModelState()
}

/**
 * Downloads, verifies, installs and deletes the Vosk wake models on explicit user action only.
 *
 * - Official HTTPS URL, no redirects, exact Content-Length and pinned SHA-256 ([WakeModels]).
 * - App-private, non-backed-up storage (`noBackupFilesDir/wake-models/<lang>`), never shared.
 * - Safe extraction ([WakeArchive.extract]); the archive is deleted after install.
 * - No automatic retry: a failure is reported once and the user decides.
 */
class WakeModelStore(context: Context) {
    private val root = File(context.applicationContext.noBackupFilesDir, "wake-models")

    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun languageDir(language: WakeLanguage) = File(root, language.id)

    /** Installed model directory, or null. Only a directory with the install marker counts. */
    fun modelDir(language: WakeLanguage): File? {
        val spec = WakeModels.spec(language) ?: return null
        val dir = File(languageDir(language), "model")
        val marker = File(languageDir(language), MARKER)
        if (!marker.isFile || marker.readText().trim() != spec.sha256) return null
        return dir.takeIf { d -> spec.requiredFiles.all { File(d, it).isFile } }
    }

    fun state(language: WakeLanguage): WakeModelState {
        if (WakeModels.spec(language) == null) return WakeModelState.Bundled
        val dir = modelDir(language) ?: return WakeModelState.NotInstalled
        return WakeModelState.Installed(dir.walkTopDown().filter { it.isFile }.sumOf { it.length() })
    }

    fun isAvailable(language: WakeLanguage): Boolean = state(language) != WakeModelState.NotInstalled

    /**
     * Download and install [language]'s model. [onProgress] receives (bytes, total) on the IO thread.
     * Cancelling the coroutine aborts and cleans up. Throws IOException with a user-facing message.
     */
    suspend fun download(language: WakeLanguage, onProgress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val spec = WakeModels.spec(language) ?: throw IOException("This model is included in the app")
        require(spec.url.startsWith("https://"))
        val dir = languageDir(language)
        dir.mkdirs()
        val part = File(dir, "download.part")
        val staging = File(dir, "staging")
        part.delete()
        staging.deleteRecursively()
        val needed = spec.archiveBytes + spec.maxExtractedBytes + 20_000_000L
        if (dir.usableSpace < needed) {
            throw IOException("Not enough free storage: about ${needed / 1_000_000} MB needed")
        }
        try {
            val request = Request.Builder().url(spec.url).build()
            val digest = MessageDigest.getInstance("SHA-256")
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
                val body = response.body ?: throw IOException("Download failed: empty response")
                val length = body.contentLength()
                if (length != -1L && length != spec.archiveBytes) {
                    throw IOException("Download failed: unexpected size ($length bytes)")
                }
                var received = 0L
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastReport = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            received += n
                            if (received > spec.archiveBytes) throw IOException("Download failed: larger than expected")
                            digest.update(buffer, 0, n)
                            output.write(buffer, 0, n)
                            if (received - lastReport >= 1_000_000L) {
                                lastReport = received
                                onProgress(received, spec.archiveBytes)
                            }
                        }
                    }
                }
                if (received != spec.archiveBytes) throw IOException("Download incomplete ($received of ${spec.archiveBytes} bytes)")
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != spec.sha256) throw IOException("Downloaded file failed the integrity check; nothing was installed")
            coroutineContext.ensureActive()
            val extracted = WakeArchive.extract(part, staging, spec)
            val target = File(dir, "model")
            target.deleteRecursively()
            File(dir, MARKER).delete()
            if (!extracted.renameTo(target)) throw IOException("Could not install the model")
            File(dir, MARKER).writeText(spec.sha256)
            onProgress(spec.archiveBytes, spec.archiveBytes)
        } finally {
            part.delete()
            staging.deleteRecursively()
        }
    }

    /** Delete an installed model. The caller must stop the wake listener first. */
    fun delete(language: WakeLanguage): Boolean {
        if (WakeModels.spec(language) == null) return false
        return languageDir(language).deleteRecursively()
    }

    private companion object {
        const val MARKER = "installed.sha256"
    }
}

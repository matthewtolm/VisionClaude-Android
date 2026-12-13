package com.meta.wearable.dat.externalsampleapps.cameraaccess.translation

import java.io.Closeable
import java.io.File

/*
 * JNI binding for libvc_bergamot.so (translation-native/bergamot_jni.cpp, built by
 * scripts/build_translation_native.sh). No android.* imports: on a plain JVM, or in an APK built without the
 * native library, [BergamotNative.availability] reports Unavailable and nothing else is touched.
 *
 * Feature flag: the library is not yet built by CI, so release APKs do not contain it and translation shows as
 * unavailable. See docs/translation-engine.md.
 */

sealed class TranslationAvailability {
    object Available : TranslationAvailability()
    data class Unavailable(val reason: String) : TranslationAvailability()
}

object BergamotNative {
    const val LIBRARY = "vc_bergamot"

    /** Loaded once; a missing or incompatible library degrades to Unavailable instead of crashing. */
    val availability: TranslationAvailability by lazy {
        try {
            System.loadLibrary(LIBRARY)
            TranslationAvailability.Available
        } catch (e: UnsatisfiedLinkError) {
            TranslationAvailability.Unavailable("On-device translation is not included in this build")
        } catch (e: SecurityException) {
            TranslationAvailability.Unavailable("On-device translation could not be loaded")
        }
    }

    val isAvailable: Boolean get() = availability == TranslationAvailability.Available

    external fun nativeCreateService(): Long
    external fun nativeDestroyService(service: Long)
    external fun nativeLoadModel(config: String): Long
    external fun nativeFreeModel(model: Long)
    external fun nativeTranslate(service: Long, first: Long, second: Long, text: String): String
}

/**
 * [TranslationBackend] over the native engine. Every method is synchronized, so a handle can never be freed while
 * a translation uses it; [RoutedTranslationEngine] additionally runs all calls on one dispatcher thread.
 * Models are loaded lazily from [modelDir] (the verified install directory) and kept until [release] or [close].
 * Translation never touches the network.
 */
class BergamotBackend(private val modelDir: (LanguagePair) -> File?) : TranslationBackend, Closeable {
    private var service = 0L
    private val models = HashMap<LanguagePair, Long>()
    private var closed = false

    @Synchronized
    override fun translate(text: String, route: List<LanguagePair>): String {
        check(!closed) { "Translation engine is closed" }
        require(route.size in 1..2) { "Unsupported translation route" }
        require(text.length <= TranslationText.MAX_INPUT_CHARS) { "Text is too long to translate at once" }
        if (!BergamotNative.isAvailable) {
            throw IllegalStateException((BergamotNative.availability as TranslationAvailability.Unavailable).reason)
        }
        if (service == 0L) service = BergamotNative.nativeCreateService()
        val first = model(route[0])
        val second = if (route.size == 2) model(route[1]) else 0L
        return BergamotNative.nativeTranslate(service, first, second, text)
    }

    private fun model(pair: LanguagePair): Long = models.getOrPut(pair) {
        val spec = TranslationModels.spec(pair) ?: throw UnsupportedTranslationException("No model for $pair")
        val dir = modelDir(pair) ?: throw ModelsMissingException(listOf(spec))
        BergamotNative.nativeLoadModel(MarianConfig.yaml(dir, spec))
    }

    /** Free [pair]'s model (call before deleting its files). */
    @Synchronized
    fun release(pair: LanguagePair) {
        models.remove(pair)?.let { BergamotNative.nativeFreeModel(it) }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        models.values.forEach { BergamotNative.nativeFreeModel(it) }
        models.clear()
        if (service != 0L) BergamotNative.nativeDestroyService(service)
        service = 0L
    }
}

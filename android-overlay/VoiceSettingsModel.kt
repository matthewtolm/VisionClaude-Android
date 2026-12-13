package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

// Pure settings model (no android.* imports). Persistence is in VoiceSettings.kt.

object VoiceFeatures {
    /** No wake-word engine has been selected or validated. Keep false until it has. */
    const val HEY_CLAUDE_AVAILABLE = false
    const val HEY_CLAUDE_LABEL = "Hey Claude (not available yet)"
}

/**
 * Independently configurable voice and language settings. A null tag means the default behaviour of
 * that setting (see each property). All stored tags are canonical BCP-47 tags validated by
 * [LanguageTags.normalize]; invalid stored values read back as the default.
 */
data class VoiceSettingsSnapshot(
    /** UI locale. null = follow the Android system locale. */
    val uiLocaleTag: String? = null,
    /** Speech recognition language. null = automatic (recognizer default / language detection where supported). */
    val recognitionLanguageTag: String? = null,
    /** Spoken/written response language. null = follow the language the user spoke. */
    val responseLanguageTag: String? = null,
    /** Documentation and translated-document language. null = follow the response language. */
    val documentationLanguageTag: String? = null,
    /** Stored preference for the future "Hey Claude" wake word. Has no effect: the feature is not available yet. */
    val heyClaudeRequested: Boolean = false,
    /** Keep listening for a follow-up after a spoken answer. Off by default; not implemented yet. */
    val followUpListening: Boolean = false,
    /** Speak Claude responses aloud. */
    val spokenResponses: Boolean = true
) {
    /** Effective wake-word state. Always false until a wake-word engine is chosen, implemented and validated. */
    val heyClaudeEnabled: Boolean get() = heyClaudeRequested && VoiceFeatures.HEY_CLAUDE_AVAILABLE

    /**
     * Resolve the response language.
     * @param spokenTag language detected or fixed for the user's utterance, if known.
     * @param systemTag the current system/UI locale tag, used as the final fallback.
     */
    fun resolveResponseLanguage(spokenTag: String?, systemTag: String): String =
        LanguageTags.normalize(responseLanguageTag)
            ?: LanguageTags.normalize(spokenTag)
            ?: LanguageTags.normalize(recognitionLanguageTag)
            ?: LanguageTags.normalize(uiLocaleTag)
            ?: LanguageTags.normalize(systemTag)
            ?: "en"

    fun resolveDocumentationLanguage(resolvedResponseTag: String): String =
        LanguageTags.normalize(documentationLanguageTag) ?: resolvedResponseTag

    fun resolveUiLocale(systemTag: String): String =
        LanguageTags.normalize(uiLocaleTag) ?: LanguageTags.normalize(systemTag) ?: "en"
}

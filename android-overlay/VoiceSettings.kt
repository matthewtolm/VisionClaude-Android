package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.Context
import android.content.SharedPreferences

/** SharedPreferences-backed store. Safe to call from any thread; apply() writes asynchronously. */
class VoiceSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): VoiceSettingsSnapshot = VoiceSettingsSnapshot(
        uiLocaleTag = tag(KEY_UI),
        recognitionLanguageTag = tag(KEY_RECOGNITION),
        responseLanguageTag = tag(KEY_RESPONSE),
        documentationLanguageTag = tag(KEY_DOCUMENTATION),
        heyClaudeRequested = prefs.getBoolean(KEY_HEY_CLAUDE, false),
        followUpListening = prefs.getBoolean(KEY_FOLLOW_UP, false),
        spokenResponses = prefs.getBoolean(KEY_SPOKEN, true)
    )

    /** null selects the default ("follow system"). Returns false and stores nothing for an invalid tag. */
    fun setUiLocale(tag: String?): Boolean = putTag(KEY_UI, tag)

    /** null selects automatic recognition language. */
    fun setRecognitionLanguage(tag: String?): Boolean = putTag(KEY_RECOGNITION, tag)

    /** null selects "follow spoken language". */
    fun setResponseLanguage(tag: String?): Boolean = putTag(KEY_RESPONSE, tag)

    /** null selects "follow response language". */
    fun setDocumentationLanguage(tag: String?): Boolean = putTag(KEY_DOCUMENTATION, tag)

    /** Stores the preference only; [VoiceSettingsSnapshot.heyClaudeEnabled] stays false while unavailable. */
    fun setHeyClaudeRequested(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HEY_CLAUDE, enabled).apply()
    }

    fun setFollowUpListening(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FOLLOW_UP, enabled).apply()
    }

    fun setSpokenResponses(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SPOKEN, enabled).apply()
    }

    private fun tag(key: String): String? = LanguageTags.normalize(prefs.getString(key, null))

    private fun putTag(key: String, tag: String?): Boolean {
        if (tag == null || tag.isBlank()) {
            prefs.edit().remove(key).apply()
            return true
        }
        val canonical = LanguageTags.normalize(tag) ?: return false
        prefs.edit().putString(key, canonical).apply()
        return true
    }

    companion object {
        const val HEY_CLAUDE_AVAILABLE = VoiceFeatures.HEY_CLAUDE_AVAILABLE
        const val HEY_CLAUDE_LABEL = VoiceFeatures.HEY_CLAUDE_LABEL

        private const val PREFS = "visionclaude_voice"
        private const val KEY_UI = "ui_locale"
        private const val KEY_RECOGNITION = "recognition_language"
        private const val KEY_RESPONSE = "response_language"
        private const val KEY_DOCUMENTATION = "documentation_language"
        private const val KEY_HEY_CLAUDE = "hey_claude_requested"
        private const val KEY_FOLLOW_UP = "follow_up_listening"
        private const val KEY_SPOKEN = "spoken_responses"
    }
}

package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.Context
import android.content.SharedPreferences

/**
 * Wake-phrase preferences, stored in the same `visionclaude_voice` file as [VoiceSettings]. The English toggle
 * is the existing `hey_claude_requested` key, so [VoiceSettingsSnapshot.heyClaudeRequested] stays the single
 * source for "Hey Claude". Everything defaults to off.
 *
 * The diagnostics counters are local-only (for the owner's hardware test) and are never uploaded.
 */
class WakeSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): WakeSettingsSnapshot = WakeSettingsSnapshot(
        enabled = WakeLanguage.values().filter { prefs.getBoolean(enabledKey(it), false) }.toSet(),
        micSource = if (prefs.getBoolean(KEY_PREFER_BT, false)) WakeMicSource.BLUETOOTH_HEADSET else WakeMicSource.PHONE,
        tuning = WakeTuning(
            sherpaThreshold = prefs.getFloat(KEY_SHERPA_THRESHOLD, WakeDefaults.SHERPA_KEYWORDS_THRESHOLD),
            sherpaScore = prefs.getFloat(KEY_SHERPA_SCORE, WakeDefaults.SHERPA_KEYWORDS_SCORE),
            ruMinConf = prefs.getFloat(KEY_RU_CONF, WakeDefaults.RU_MIN_WORD_CONF),
            ukMinConf = prefs.getFloat(KEY_UK_CONF, WakeDefaults.UK_MIN_WORD_CONF)
        ).sanitized()
    )

    fun setEnabled(language: WakeLanguage, enabled: Boolean) {
        prefs.edit().putBoolean(enabledKey(language), enabled).apply()
    }

    fun setMicSource(source: WakeMicSource) {
        prefs.edit().putBoolean(KEY_PREFER_BT, source == WakeMicSource.BLUETOOTH_HEADSET).apply()
    }

    fun setTuning(tuning: WakeTuning) {
        val t = tuning.sanitized()
        prefs.edit().putFloat(KEY_SHERPA_THRESHOLD, t.sherpaThreshold).putFloat(KEY_SHERPA_SCORE, t.sherpaScore)
            .putFloat(KEY_RU_CONF, t.ruMinConf).putFloat(KEY_UK_CONF, t.ukMinConf).apply()
    }

    fun resetTuning() = setTuning(WakeTuning())

    // Local-only diagnostics.
    fun detections(language: WakeLanguage): Int = prefs.getInt("wake_detections_" + language.id, 0)
    fun falseTriggers(language: WakeLanguage): Int = prefs.getInt("wake_false_" + language.id, 0)
    fun lastDetected(): WakeLanguage? = WakeLanguage.fromId(prefs.getString(KEY_LAST, null))

    fun recordDetection(language: WakeLanguage) {
        prefs.edit().putInt("wake_detections_" + language.id, detections(language) + 1).putString(KEY_LAST, language.id).apply()
    }

    /** "That was a false trigger": counts against the most recent detection's language. */
    fun recordFalseTrigger(): WakeLanguage? {
        val language = lastDetected() ?: return null
        prefs.edit().putInt("wake_false_" + language.id, falseTriggers(language) + 1).remove(KEY_LAST).apply()
        return language
    }

    fun resetDiagnostics() {
        val edit = prefs.edit().remove(KEY_LAST)
        for (l in WakeLanguage.values()) edit.remove("wake_detections_" + l.id).remove("wake_false_" + l.id)
        edit.apply()
    }

    private fun enabledKey(language: WakeLanguage) =
        if (language == WakeLanguage.ENGLISH) KEY_HEY_CLAUDE else "wake_enabled_" + language.id

    companion object {
        private const val PREFS = "visionclaude_voice"
        /** Shared with VoiceSettings. */
        private const val KEY_HEY_CLAUDE = "hey_claude_requested"
        private const val KEY_PREFER_BT = "wake_prefer_bluetooth_mic"
        private const val KEY_SHERPA_THRESHOLD = "wake_sherpa_threshold"
        private const val KEY_SHERPA_SCORE = "wake_sherpa_score"
        private const val KEY_RU_CONF = "wake_ru_min_conf"
        private const val KEY_UK_CONF = "wake_uk_min_conf"
        private const val KEY_LAST = "wake_last_detected"
    }
}

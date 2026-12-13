package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import java.util.Locale

/** Pure BCP-47 helpers (no android.* imports) shared by voice settings, speech input and output. */
object LanguageTags {
    private const val MAX_TAG_LENGTH = 35

    private val rtlScripts = setOf("arab", "hebr", "thaa", "syrc", "nkoo", "adlm", "rohg", "mand", "samr", "mend")
    private val rtlLanguages = setOf(
        "ar", "fa", "he", "iw", "ur", "yi", "ji", "ps", "sd", "ug", "dv", "ckb", "syr", "arc", "ks", "prs"
    )

    /**
     * Returns the canonical tag if [tag] is a well-formed BCP-47 tag that survives a
     * java.util.Locale.forLanguageTag round trip (case-insensitive), otherwise null.
     * "und" and empty languages are rejected.
     */
    fun normalize(tag: String?): String? {
        val trimmed = tag?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_TAG_LENGTH) return null
        if (trimmed.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-') }) return null
        val locale = Locale.forLanguageTag(trimmed)
        if (locale.language.isNullOrEmpty()) return null
        val canonical = locale.toLanguageTag()
        if (canonical == "und" || !canonical.equals(trimmed, ignoreCase = true)) return null
        return canonical
    }

    fun isValid(tag: String?): Boolean = normalize(tag) != null

    fun toLocale(tag: String): Locale? = normalize(tag)?.let { Locale.forLanguageTag(it) }

    /** Right-to-left detection from the explicit script subtag, otherwise from the language. */
    fun isRtl(tag: String?): Boolean {
        val canonical = normalize(tag) ?: return false
        val locale = Locale.forLanguageTag(canonical)
        val script = locale.script.lowercase(Locale.ROOT)
        if (script.isNotEmpty()) return script in rtlScripts
        return locale.language.lowercase(Locale.ROOT) in rtlLanguages
    }

    /** Primary language subtag, lower case, or null for an invalid tag. */
    fun language(tag: String?): String? =
        normalize(tag)?.let { Locale.forLanguageTag(it).language.lowercase(Locale.ROOT) }
}

/** Outcome of matching a requested speech language against what an engine reports as available. */
sealed class LanguageMatch {
    /** The exact requested locale is available. */
    data class Exact(val tag: String) : LanguageMatch()

    /** Only another variant of the same language is available. Never applied silently: callers must disclose. */
    data class RegionalFallback(val requested: String, val used: String) : LanguageMatch()

    /** The language is not available at all (or its data is missing). Do not switch languages silently. */
    data class Unavailable(val requested: String, val missingData: Boolean) : LanguageMatch()
}

/** Availability as reported by an engine, independent of Android constants. */
enum class EngineLanguageSupport { EXACT, LANGUAGE_ONLY, MISSING_DATA, NOT_SUPPORTED }

object LanguageFallbackPolicy {
    /**
     * @param languageOnlyTag the tag the engine would actually use when support is LANGUAGE_ONLY
     *   (for example "en" or the engine default variant), or null if unknown.
     */
    fun decide(
        requestedTag: String,
        support: EngineLanguageSupport,
        languageOnlyTag: String?,
        allowRegionalFallback: Boolean
    ): LanguageMatch = when (support) {
        EngineLanguageSupport.EXACT -> LanguageMatch.Exact(requestedTag)
        EngineLanguageSupport.LANGUAGE_ONLY ->
            if (allowRegionalFallback) {
                LanguageMatch.RegionalFallback(requestedTag, languageOnlyTag ?: (LanguageTags.language(requestedTag) ?: requestedTag))
            } else {
                LanguageMatch.Unavailable(requestedTag, missingData = false)
            }
        EngineLanguageSupport.MISSING_DATA -> LanguageMatch.Unavailable(requestedTag, missingData = true)
        EngineLanguageSupport.NOT_SUPPORTED -> LanguageMatch.Unavailable(requestedTag, missingData = false)
    }
}

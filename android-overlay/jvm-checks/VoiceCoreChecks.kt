// Plain-JVM checks for the pure voice core (MicrophoneOwnership.kt, LanguageTags.kt).
// Not part of the Android build: scripts/assemble_android.py copies only android-overlay/*.kt.
// Run instructions are in docs/voice-foundation.md.
package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

private var failures = 0
private var checks = 0

private fun expect(condition: Boolean, label: String) {
    checks += 1
    if (!condition) {
        failures += 1
        println("FAIL: $label")
    }
}

private class Recorder : MicOwnershipListener {
    val events = ArrayList<String>()
    override fun onSuspended(owner: MicOwner, reason: MicSuspendReason, willResume: Boolean) {
        events.add("suspend:$owner:" + (if (reason is MicSuspendReason.Preempted) "pre:" + reason.by else "ext") + ":$willResume")
    }
    override fun onResumed(owner: MicOwner) {
        events.add("resume:$owner")
    }
}

private fun ownershipChecks() {
    val m = MicrophoneOwnership()
    val rec = Recorder()
    MicOwner.values().forEach { m.setListener(it, rec) }

    expect(m.request(MicOwner.VOICE_QUERY) == MicRequestResult.Granted(), "free mic grants query")
    expect(m.owner.value == MicOwner.VOICE_QUERY, "owner flow updates")
    expect(m.request(MicOwner.VOICE_QUERY) == MicRequestResult.Granted(), "re-request is idempotent")
    val busy = m.request(MicOwner.RECORDING_AUDIO)
    expect(busy is MicRequestResult.Denied && busy.reason is MicDenial.Busy, "explicit owners do not pre-empt each other")
    m.release(MicOwner.VOICE_QUERY)
    expect(m.owner.value == null, "release frees mic")

    // Recording is never silently stopped by a voice query.
    expect(m.request(MicOwner.RECORDING_AUDIO) is MicRequestResult.Granted, "recording granted")
    val q = m.request(MicOwner.VOICE_QUERY)
    expect(q is MicRequestResult.Denied && q.reason is MicDenial.RecordingActive, "query refused during recording")
    val t = m.request(MicOwner.LIVE_TRANSLATION)
    expect(t is MicRequestResult.Denied && t.reason is MicDenial.RecordingActive, "translation refused during recording")
    expect(m.owner.value == MicOwner.RECORDING_AUDIO, "recording still owns mic")
    expect(rec.events.isEmpty(), "no suspend events for refused requests")
    m.release(MicOwner.VOICE_QUERY) // releasing a non-held owner is a no-op
    expect(m.owner.value == MicOwner.RECORDING_AUDIO, "foreign release is no-op")

    // External call wins and recording resumes afterwards.
    m.externalStarted(ExternalMicUse.PHONE_CALL)
    expect(m.owner.value == null && m.state.value.externalActive, "call suspends recording")
    expect(rec.events.last() == "suspend:RECORDING_AUDIO:ext:true", "recording notified resumable suspend")
    val duringCall = m.request(MicOwner.VOICE_QUERY)
    expect(duringCall is MicRequestResult.Denied && duringCall.reason is MicDenial.ExternalActive, "query denied during call")
    m.externalStarted(ExternalMicUse.CAPTURE_SILENCED)
    m.externalEnded(ExternalMicUse.PHONE_CALL)
    expect(m.owner.value == null, "still external while another use remains")
    m.externalEnded(ExternalMicUse.CAPTURE_SILENCED)
    expect(m.owner.value == MicOwner.RECORDING_AUDIO, "recording resumes when external use ends")
    expect(rec.events.last() == "resume:RECORDING_AUDIO", "resume notified")
    m.externalEnded(ExternalMicUse.PHONE_CALL) // duplicate end ignored
    m.release(MicOwner.RECORDING_AUDIO)
    rec.events.clear()

    // Explicit action pre-empts wake listener, which resumes after release.
    expect(m.request(MicOwner.WAKE_LISTENER) is MicRequestResult.Granted, "wake listener granted when free")
    val pre = m.request(MicOwner.VOICE_QUERY)
    expect(pre == MicRequestResult.Granted(preempted = MicOwner.WAKE_LISTENER), "query pre-empts wake listener")
    expect(rec.events == listOf("suspend:WAKE_LISTENER:pre:VOICE_QUERY:true"), "wake listener told it was pre-empted")
    val wakeAgain = m.request(MicOwner.WAKE_LISTENER)
    expect(wakeAgain is MicRequestResult.Denied, "wake listener cannot pre-empt")

    // External use during query: query ends for good, wake listener resumes after the call.
    m.externalStarted(ExternalMicUse.NATIVE_ASSISTANT)
    expect(rec.events.last() == "suspend:VOICE_QUERY:ext:false", "query suspended without resume")
    expect(m.state.value.suspended == listOf(MicOwner.WAKE_LISTENER), "only wake listener remains suspended")
    m.release(MicOwner.VOICE_QUERY) // query cleanup path after suspension
    m.externalEnded(ExternalMicUse.NATIVE_ASSISTANT)
    expect(m.owner.value == MicOwner.WAKE_LISTENER, "wake listener resumes after external use")
    m.release(MicOwner.WAKE_LISTENER)
    expect(m.state.value == MicOwnershipState(), "clean final state")

    // Suspended owner that releases is dropped from the stack.
    m.request(MicOwner.LIVE_TRANSLATION)
    m.externalStarted(ExternalMicUse.PHONE_CALL)
    m.release(MicOwner.LIVE_TRANSLATION)
    m.externalEnded(ExternalMicUse.PHONE_CALL)
    expect(m.owner.value == null && m.state.value.suspended.isEmpty(), "released while suspended is not resumed")

    // Upstream mic mode: explicit, excludes recording audio both ways, ends for good on external use.
    rec.events.clear()
    expect(m.request(MicOwner.MIC_MODE) is MicRequestResult.Granted, "mic mode granted when free")
    val recDuringMode = m.request(MicOwner.RECORDING_AUDIO)
    expect(recDuringMode is MicRequestResult.Denied && recDuringMode.reason is MicDenial.Busy, "recording audio denied during mic mode")
    m.externalStarted(ExternalMicUse.PHONE_CALL)
    expect(rec.events.last() == "suspend:MIC_MODE:ext:false", "mic mode suspended without resume")
    expect(m.state.value.suspended.isEmpty(), "mic mode not kept for resume")
    m.externalEnded(ExternalMicUse.PHONE_CALL)
    expect(m.owner.value == null, "mic mode not resumed after call")
    m.release(MicOwner.MIC_MODE)
    expect(m.request(MicOwner.RECORDING_AUDIO) is MicRequestResult.Granted, "recording granted after mic mode")
    val modeDuringRec = m.request(MicOwner.MIC_MODE)
    expect(modeDuringRec is MicRequestResult.Denied && modeDuringRec.reason is MicDenial.RecordingActive, "mic mode refused during recording")
    expect(modeDuringRec is MicRequestResult.Denied && !modeDuringRec.reason.message.contains("type the question"), "mic mode denial does not suggest typing")
    val queryDuringRec = m.request(MicOwner.VOICE_QUERY)
    expect(queryDuringRec is MicRequestResult.Denied && queryDuringRec.reason.message.contains("type the question"), "query denial suggests typing")
    m.release(MicOwner.RECORDING_AUDIO)
    expect(m.state.value == MicOwnershipState(), "clean state after mic mode checks")

    // Concurrent requests: exactly one explicit owner wins.
    val m2 = MicrophoneOwnership()
    val wins = java.util.concurrent.atomic.AtomicInteger()
    val threads = (1..8).map { i ->
        Thread {
            val owner = if (i % 2 == 0) MicOwner.VOICE_QUERY else MicOwner.LIVE_TRANSLATION
            if (m2.request(owner) is MicRequestResult.Granted) wins.incrementAndGet()
        }
    }
    threads.forEach { it.start() }
    threads.forEach { it.join() }
    expect(wins.get() in 1..4, "concurrent requests grant a single owner (possibly re-granted to same owner)")
    expect(m2.owner.value != null, "some owner holds mic after race")
}

private fun languageChecks() {
    expect(LanguageTags.normalize("en-us") == "en-US", "canonical case")
    expect(LanguageTags.normalize(" ru-RU ") == "ru-RU", "trim")
    expect(LanguageTags.normalize("zh-Hant-TW") == "zh-Hant-TW", "script subtag")
    expect(LanguageTags.normalize("und") == null, "und rejected")
    expect(LanguageTags.normalize("") == null, "empty rejected")
    expect(LanguageTags.normalize("en_US") == null, "underscore rejected")
    expect(LanguageTags.normalize("e") == null && LanguageTags.normalize("englishlanguage") == null, "malformed language subtag")
    expect(LanguageTags.normalize("x-private") == null, "private-use only rejected")
    expect(LanguageTags.isRtl("ar-EG"), "arabic rtl")
    expect(LanguageTags.isRtl("he"), "hebrew rtl")
    expect(LanguageTags.isRtl("fa-IR"), "persian rtl")
    expect(!LanguageTags.isRtl("az-Latn"), "latin script ltr")
    expect(LanguageTags.isRtl("pa-Arab"), "arab script rtl")
    expect(!LanguageTags.isRtl("ru"), "russian ltr")
    expect(!LanguageTags.isRtl("bogus tag"), "invalid tag not rtl")

    val s = VoiceSettingsSnapshot()
    expect(!s.heyClaudeEnabled && !s.followUpListening && s.spokenResponses, "voice defaults")
    expect(s.copy(heyClaudeRequested = true).heyClaudeEnabled, "hey claude implemented, opt-in")
    expect(!VoiceFeatures.HEY_CLAUDE_HARDWARE_VALIDATED, "hey claude not claimed hardware-validated")
    expect(s.resolveResponseLanguage("es-MX", "en-US") == "es-MX", "response follows spoken")
    expect(s.copy(responseLanguageTag = "de").resolveResponseLanguage("es-MX", "en-US") == "de", "fixed response wins")
    expect(s.resolveResponseLanguage(null, "fr-FR") == "fr-FR", "falls back to system")
    expect(s.resolveDocumentationLanguage("es-MX") == "es-MX", "docs follow response")
    expect(s.copy(documentationLanguageTag = "ru").resolveDocumentationLanguage("es-MX") == "ru", "fixed docs language")

    val unavailable = LanguageFallbackPolicy.decide("sw-KE", EngineLanguageSupport.NOT_SUPPORTED, "sw", true)
    expect(unavailable == LanguageMatch.Unavailable("sw-KE", false), "unsupported language is reported, not switched")
    val regional = LanguageFallbackPolicy.decide("en-AU", EngineLanguageSupport.LANGUAGE_ONLY, "en", true)
    expect(regional == LanguageMatch.RegionalFallback("en-AU", "en"), "regional fallback disclosed")
    val strict = LanguageFallbackPolicy.decide("en-AU", EngineLanguageSupport.LANGUAGE_ONLY, "en", false)
    expect(strict is LanguageMatch.Unavailable, "strict mode refuses regional fallback")
    expect(LanguageFallbackPolicy.decide("ru", EngineLanguageSupport.MISSING_DATA, null, true) == LanguageMatch.Unavailable("ru", true), "missing data")
}

fun main() {
    ownershipChecks()
    languageChecks()
    println("$checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

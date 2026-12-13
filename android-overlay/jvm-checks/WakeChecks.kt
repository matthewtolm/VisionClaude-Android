// Plain-JVM checks for the pure wake-phrase core (WakeCore.kt, WakeArchive.kt).
// Not part of the Android build. Optional args: paths to the official vosk-model-small-ru-0.22.zip and
// vosk-model-small-uk-v3-nano.zip to verify the pinned SHA-256 and a full safe extraction.
package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private var failures = 0
private var checks = 0

private fun expect(condition: Boolean, label: String) {
    checks += 1
    if (!condition) {
        failures += 1
        println("FAIL: $label")
    }
}

private fun w(vararg pairs: Pair<String, Double>) = pairs.map { RecognizedWord(it.first, it.second.toFloat()) }

private fun ruleChecks() {
    val ru = WakeDefaults.RU_MIN_WORD_CONF
    expect(WakeRules.russian(w("эй" to 1.0, "клод" to 0.95), ru) == 0.95f, "ru phrase detected with min conf")
    expect(WakeRules.russian(w("эй" to 1.0, "клод" to 0.89), ru) == null, "ru below 0.9 rejected")
    expect(WakeRules.russian(w("эй" to 1.0, "кот" to 1.0), ru) == null, "ru distractor rejected")
    expect(WakeRules.russian(w("клод" to 1.0, "эй" to 1.0), ru) == null, "ru order matters")
    expect(WakeRules.russian(w("[unk]" to 1.0, "эй" to 0.99, "клод" to 0.97, "что" to 0.5), ru) == 0.97f, "ru phrase mid-result")
    expect(WakeRules.russian(w("эй" to 1.0, "[unk]" to 1.0, "клод" to 1.0), ru) == null, "ru must be consecutive")
    expect(WakeRules.russian(w("Эй" to 1.0, "Клод" to 1.0), ru) == 1.0f, "ru case-insensitive")
    expect(WakeRules.russian(emptyList(), ru) == null, "ru empty")
    val uk = WakeDefaults.UK_MIN_WORD_CONF
    expect(WakeRules.ukrainian(w("гей" to 0.9, "клод" to 0.85), uk) == 0.85f, "uk name second word")
    expect(WakeRules.ukrainian(w("клод" to 0.81, "котра" to 0.5), uk) == 0.81f, "uk name first word")
    expect(WakeRules.ukrainian(w("агов" to 0.9, "клод" to 0.7), uk) == null, "uk low conf rejected (lab: Агов, Клод)")
    expect(WakeRules.ukrainian(w("я" to 1.0, "розмовляв" to 1.0, "з" to 1.0, "клод" to 1.0), uk) == null, "uk name later in sentence rejected")
    expect(WakeRules.ukrainian(w("гей" to 1.0, "клодом" to 1.0), uk) == null, "uk inflected form rejected")
    expect(WakeRules.ukrainian(w("гей" to 1.0, "код" to 1.0), uk) == null, "uk distractor rejected")
    expect(WakeRules.sherpaDetected("HEY_CLAUDE") && !WakeRules.sherpaDetected("") && !WakeRules.sherpaDetected(null), "sherpa result")

    val json = WakeRules.grammarJson(WakeDefaults.RU_GRAMMAR)
    expect(json.startsWith("[\"эй клод\",\"[unk]\",\"эй\""), "grammar is raw UTF-8 JSON")
    expect(!json.contains("\\u"), "grammar has no \\u escapes")
    expect(WakeDefaults.RU_GRAMMAR.size == 18 && "[unk]" in WakeDefaults.RU_GRAMMAR, "grammar matches lab list")
    expect(WakeRules.grammarJson(listOf("a\"b\\c")) == "[\"a\\\"b\\\\c\"]", "grammar escapes quotes and backslashes")
    expect(WakeDefaults.SHERPA_KEYWORD_LINE == "▁HE Y ▁C LA U DE @HEY_CLAUDE", "sherpa keyword line from lab")

    val d = WakeTuning()
    expect(d.sherpaThreshold == 0.25f && d.sherpaScore == 1.0f && d.ruMinConf == 0.9f && d.ukMinConf == 0.8f, "tuning defaults from lab")
    val s = WakeTuning(Float.NaN, 100f, -1f, 0.85f).sanitized()
    expect(s.sherpaThreshold == 0.25f && s.sherpaScore == 5.0f && s.ruMinConf == 0.3f && s.ukMinConf == 0.85f, "tuning sanitized")
    expect(WakeSettingsSnapshot().enabled.isEmpty() && WakeSettingsSnapshot().micSource == WakeMicSource.PHONE, "wake off by default, phone mic")
    expect(WakeLanguage.values().map { it.speechTag } == listOf("en-US", "ru-RU", "uk-UA"), "speech tags")
    expect(WakeLanguage.values().all { LanguageTags.normalize(it.speechTag) == it.speechTag }, "speech tags are canonical BCP-47")
    for (k in WakeMessages.Key.values()) for (l in WakeLanguage.values()) expect(WakeMessages.text(k, l).isNotBlank(), "message $k $l")
    expect(WakeStatus.Suspended("phone call").describe() == "Suspended: phone call", "status text")
    expect(WakeStatus.Listening(setOf(WakeLanguage.UKRAINIAN, WakeLanguage.ENGLISH), "phone microphone").describe()
        .startsWith("Listening for \"Hey Claude\", \"Гей, Клод\""), "listening text ordered")

    val text = "First sentence. " + "word ".repeat(200) + "End."
    val chunks = WakeText.chunks(text, 100)
    expect(chunks.all { it.length <= 100 } && chunks.joinToString(" ").replace(Regex("\\s+"), " ") == text.replace(Regex("\\s+"), " "), "chunks bounded and lossless")
    expect(WakeText.chunks("x".repeat(250), 100).map { it.length } == listOf(100, 100, 50), "chunk hard split")
    expect(WakeText.chunks("  ", 100).isEmpty(), "chunk empty")
}

private fun fanoutChecks() {
    val f = PcmFanout()
    val a = f.subscribe(3)
    val b = f.subscribe(3)
    val buf = ShortArray(4) { it.toShort() }
    f.publish(buf, 2)
    buf[0] = 99
    val got = a.poll(10)
    expect(got != null && got.size == 2 && got[0] == 0.toShort(), "fanout copies frame")
    expect(b.queued == 1, "each subscriber gets the frame")
    repeat(5) { f.publish(ShortArray(1) { _ -> it.toShort() }, 1) }
    expect(a.queued == 3 && a.dropped == 2L, "bounded queue drops oldest")
    expect(a.poll(10)!![0] == 2.toShort(), "oldest dropped first")
    f.clear()
    expect(a.queued == 0 && b.queued == 0, "clear empties queues")
    a.close()
    expect(f.subscriberCount == 1 && a.poll(10) == null, "closed subscription removed")
    f.publish(buf, 0)
    expect(b.queued == 0, "empty publish ignored")
}

private fun spec(top: String, max: Long = 1_000_000L, required: List<String> = listOf("am/final.mdl")) =
    WakeModels.RUSSIAN.copy(topDir = top, maxExtractedBytes = max, requiredFiles = required, maxEntries = 10)

private fun makeZip(dir: File, name: String, entries: List<Pair<String, ByteArray?>>): File {
    val f = File(dir, name)
    ZipOutputStream(f.outputStream()).use { z ->
        for ((n, data) in entries) {
            z.putNextEntry(ZipEntry(n))
            if (data != null) z.write(data)
            z.closeEntry()
        }
    }
    return f
}

/** Mark the first central-directory entry as a Unix symlink. */
private fun markSymlink(zip: File) {
    val bytes = zip.readBytes()
    var i = 0
    while (i < bytes.size - 4) {
        if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() && bytes[i + 2] == 0x01.toByte() && bytes[i + 3] == 0x02.toByte()) break
        i++
    }
    bytes[i + 5] = 3 // made by Unix
    bytes[i + 40] = 0xFF.toByte(); bytes[i + 41] = 0xA1.toByte() // mode 0120777
    zip.writeBytes(bytes)
}

private fun archiveChecks(ruZip: File?, ukZip: File?) {
    val r = WakeArchive::relativeEntryPath
    expect(r("top/am/final.mdl", "top") == "am/final.mdl", "entry path ok")
    expect(r("top/", "top") == "" && r("top/am/", "top") == "am/", "dir entries ok")
    expect(r("/top/x", "top") == null, "absolute rejected")
    expect(r("top/../x", "top") == null && r("top/a/../../x", "top") == null, "dot-dot rejected")
    expect(r("top\\..\\x", "top") == null, "backslash rejected")
    expect(r("C:/top/x", "top") == null && r("other/x", "top") == null, "drive / other top rejected")
    expect(r("top//x", "top") == null && r("top/./x", "top") == null && r("", "top") == null, "empty / dot segments rejected")
    expect(r("top/x\u0000y", "top") == null, "NUL rejected")

    val tmp = Files.createTempDirectory("wake-checks").toFile()
    try {
        val good = makeZip(tmp, "good.zip", listOf("top/" to null, "top/am/final.mdl" to ByteArray(10), "top/conf/model.conf" to ByteArray(3)))
        val out = WakeArchive.extract(good, File(tmp, "s1"), spec("top"))
        expect(File(out, "am/final.mdl").length() == 10L && File(out, "conf/model.conf").isFile, "good archive extracted")

        fun rejects(name: String, zip: File, s: WakeModelSpec = spec("top")): Boolean {
            val staging = File(tmp, "st-$name")
            return try { WakeArchive.extract(zip, staging, s); false } catch (e: java.io.IOException) { !staging.exists() }
        }
        expect(rejects("slip", makeZip(tmp, "slip.zip", listOf("top/am/final.mdl" to ByteArray(1), "top/../evil" to ByteArray(1)))), "zip-slip rejected, staging removed")
        expect(!File(tmp, "evil").exists(), "zip-slip wrote nothing outside")
        expect(rejects("abs", makeZip(tmp, "abs.zip", listOf("/etc/evil" to ByteArray(1)))), "absolute path rejected")
        expect(rejects("other", makeZip(tmp, "other.zip", listOf("top/am/final.mdl" to ByteArray(1), "other/x" to ByteArray(1)))), "foreign top dir rejected")
        expect(rejects("big", makeZip(tmp, "big.zip", listOf("top/am/final.mdl" to ByteArray(2000))), spec("top", max = 1000)), "size cap enforced")
        expect(rejects("missing", makeZip(tmp, "missing.zip", listOf("top/conf/x" to ByteArray(1)))), "missing required file rejected")
        val many = makeZip(tmp, "many.zip", (0..11).map { "top/f$it" to ByteArray(1) } + ("top/am/final.mdl" to ByteArray(1)))
        expect(rejects("many", many), "entry count cap enforced")
        val link = makeZip(tmp, "link.zip", listOf("top/am/final.mdl" to "/etc/passwd".toByteArray()))
        markSymlink(link)
        expect(WakeArchive.readCentralDirectory(link).first().symlink, "symlink detected in central directory")
        expect(rejects("link", link), "symlink rejected")
        val notZip = File(tmp, "not.zip").apply { writeBytes(ByteArray(100)) }
        expect(rejects("notzip", notZip), "non-zip rejected")
        val existing = File(tmp, "exists").apply { mkdirs() }
        expect(try { WakeArchive.extract(good, existing, spec("top")); false } catch (e: java.io.IOException) { true }, "existing staging dir refused")

        for ((zip, s) in listOf(ruZip to WakeModels.RUSSIAN, ukZip to WakeModels.UKRAINIAN)) {
            if (zip == null) continue
            expect(zip.length() == s.archiveBytes, "${s.language} archive size matches pin")
            expect(WakeArchive.sha256Hex(zip) == s.sha256, "${s.language} SHA-256 matches pin")
            val dir = WakeArchive.extract(zip, File(tmp, "real-" + s.language.id), s)
            val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            expect(bytes <= s.maxExtractedBytes && s.requiredFiles.all { File(dir, it).isFile }, "${s.language} official archive extracts within caps")
            println("${s.language}: extracted $bytes bytes OK")
            File(tmp, "real-" + s.language.id).deleteRecursively()
        }
    } finally {
        tmp.deleteRecursively()
    }
}

fun main(args: Array<String>) {
    ruleChecks()
    fanoutChecks()
    archiveChecks(args.getOrNull(0)?.let(::File), args.getOrNull(1)?.let(::File))
    println("$checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

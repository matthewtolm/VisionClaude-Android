// Plain-JVM checks for the pure translation core (TranslationCore.kt, BergamotNative.kt).
// Not part of the Android build: scripts/assemble_android.py copies only android-overlay/*.kt.
// Run instructions are in docs/translation-engine.md. Optional arg: a directory holding the registry downloads as
// <pair>/<file>.gz (e.g. ru-en/model.ruen.intgemm.alphas.bin.gz) to verify every pin and install them. With
// -Djava.library.path pointing at a host libvc_bergamot.so, the installed models are also run through the real
// JNI bridge (ru->en, en->ru, uk->en, en->uk and the ru->uk pivot).
package com.meta.wearable.dat.externalsampleapps.cameraaccess.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

private var failures = 0
private var checks = 0

private fun expect(condition: Boolean, label: String) {
    checks += 1
    if (!condition) {
        failures += 1
        println("FAIL: $label")
    }
}

private inline fun <reified T : Throwable> throws(block: () -> Unit): Boolean =
    try { block(); false } catch (e: Throwable) { e is T }

private val EN = TranslationLanguage.ENGLISH
private val RU = TranslationLanguage.RUSSIAN
private val UK = TranslationLanguage.UKRAINIAN

private fun registryChecks() {
    expect(TranslationLanguage.fromCode("RU") == RU && TranslationLanguage.fromCode("de") == null, "language codes")
    expect(TranslationModels.ALL.map { it.pair.id } == listOf("ru-en", "en-ru", "uk-en", "en-uk"), "four pinned pairs")
    val hex = Regex("^[0-9a-f]{64}$")
    for (spec in TranslationModels.ALL) {
        val id = spec.pair.id
        val compact = id.replace("-", "")
        expect(spec.files.map { it.kind }.toSet() == ModelFileKind.values().toSet() && spec.files.size == 3, "$id has model, vocab, shortlist")
        for (f in spec.files) {
            expect(f.path.startsWith("models/$id/") && f.path.endsWith(".gz") && ".." !in f.path, "$id path ${f.path}")
            expect(f.fileName.contains(compact) && !f.fileName.endsWith(".gz") && '/' !in f.fileName, "$id file name ${f.fileName}")
            expect(hex.matches(f.gzSha256) && hex.matches(f.sha256), "$id ${f.kind} hashes are lowercase SHA-256")
            expect(f.gzBytes in 100_000..40_000_000 && f.bytes in f.gzBytes..50_000_000, "$id ${f.kind} sizes plausible")
        }
        expect(spec.files.map { it.path.substringBeforeLast('/') }.toSet().size == 1, "$id files come from one export")
        expect(spec.installId.split("/").size == 3, "$id install id")
    }
    expect(TranslationModels.BASE_URL.startsWith("https://storage.googleapis.com/") && TranslationModels.BASE_URL.endsWith("/"), "HTTPS base URL")
    expect(TranslationModels.RU_EN.downloadBytes == 25_387_047L, "ru-en download size")
    expect(TranslationModels.UK_EN.sizeLabel == "15 MB download, 22 MB installed", "uk-en size label")
}

private fun routeChecks() {
    expect(TranslationRoutes.route(RU, EN).map { it.id } == listOf("ru-en"), "ru->en direct")
    expect(TranslationRoutes.route(EN, UK).map { it.id } == listOf("en-uk"), "en->uk direct")
    expect(TranslationRoutes.route(RU, UK).map { it.id } == listOf("ru-en", "en-uk"), "ru->uk pivots through English")
    expect(TranslationRoutes.route(UK, RU).map { it.id } == listOf("uk-en", "en-ru"), "uk->ru pivots through English")
    expect(TranslationRoutes.route(RU, RU).isEmpty(), "same language is a no-op")
    expect(TranslationRoutes.requiredModels(UK, RU) == listOf(TranslationModels.UK_EN, TranslationModels.EN_RU), "pivot models")

    val dir = File("/data/user/0/app/no_backup/translation-models/ru-en/model")
    val yaml = MarianConfig.yaml(dir, TranslationModels.RU_EN)
    expect("models: ['/data/user/0/app/no_backup/translation-models/ru-en/model/model.ruen.intgemm.alphas.bin']" in yaml, "yaml model path quoted")
    expect("shortlist: ['${dir.path}/lex.50.50.ruen.s2t.bin', false]" in yaml, "yaml shortlist")
    expect("gemm-precision: int8shiftAlphaAll" in yaml && "beam-size: 1" in yaml && !yaml.contains("\n "), "yaml settings, no indentation")
    expect(MarianConfig.quote("/a/it's") == "'/a/it''s'", "yaml quote escapes")
    expect(throws<IllegalArgumentException> { MarianConfig.quote("/a\n- evil") }, "yaml newline rejected")

    expect(TranslationText.validate("  hi  ") == "hi", "input trimmed")
    expect(TranslationText.validate("x".repeat(TranslationText.MAX_INPUT_CHARS)).length == TranslationText.MAX_INPUT_CHARS, "max input accepted")
    expect(throws<IllegalArgumentException> { TranslationText.validate("x".repeat(TranslationText.MAX_INPUT_CHARS + 1)) }, "oversized input rejected")
}

private class FakeBackend : TranslationBackend {
    val calls = mutableListOf<Pair<String, List<String>>>()
    override fun translate(text: String, route: List<LanguagePair>): String {
        calls += text to route.map { it.id }
        return "[" + route.joinToString(">") { it.id } + "] " + text
    }
}

private fun engineChecks() = runBlocking {
    val installed = mutableSetOf(LanguagePair(RU, EN))
    val fake = FakeBackend()
    val engine = RoutedTranslationEngine({ installed.toSet() }, fake, Dispatchers.Default)
    expect(engine.translate(" Привет ", RU, EN) == "[ru-en] Привет", "direct translation trimmed and routed")
    expect(engine.translate("same", EN, EN) == "same" && engine.translate("   ", RU, EN) == "", "no-op inputs skip the backend")
    expect(fake.calls.size == 1, "backend called once")
    val missing = try { engine.translate("Привет", RU, UK); null } catch (e: ModelsMissingException) { e }
    expect(missing?.missing == listOf(TranslationModels.EN_UK), "pivot reports the missing second model")
    expect(missing?.message == "Download the en-uk translation model first", "missing model message")
    expect(engine.missingModels(UK, RU) == listOf(TranslationModels.UK_EN, TranslationModels.EN_RU), "missing models listed")
    installed += LanguagePair(EN, UK)
    expect(engine.translate("Привет", RU, UK) == "[ru-en>en-uk] Привет", "pivot routed")
    expect(throws<IllegalArgumentException> { runBlocking { engine.translate("x".repeat(2_001), RU, EN) } }, "engine rejects oversized input")
}

private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private fun gz(bytes: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}

private fun installerChecks() {
    val tmp = Files.createTempDirectory("translation-checks").toFile()
    try {
        val content = ByteArray(300_000) { (it * 31 % 251).toByte() }
        val packed = gz(content)
        val gzFile = File(tmp, "x.gz").apply { writeBytes(packed) }
        fun spec(gzBytes: Long = packed.size.toLong(), gzSha: String = sha(packed), bytes: Long = content.size.toLong(), s: String = sha(content)) =
            TranslationModelFile(ModelFileKind.MODEL, "models/xx-yy/e/model.xxyy.bin.gz", gzBytes, gzSha, bytes, s)
        val target = File(tmp, "model.bin")
        fun clean() = target.delete().also { File(tmp, "model.bin.part").delete() }
        fun leftovers() = target.exists() || File(tmp, "model.bin.part").exists()

        GzipModelInstaller.install(gzFile, target, spec())
        expect(target.readBytes().contentEquals(content) && !File(tmp, "model.bin.part").exists(), "valid gzip installed")
        clean()
        expect(throws<ModelInstallException> { GzipModelInstaller.install(gzFile, target, spec(gzBytes = packed.size + 1L)) } && !leftovers(), "gz size mismatch rejected")
        expect(throws<ModelInstallException> { GzipModelInstaller.install(gzFile, target, spec(gzSha = "0".repeat(64))) } && !leftovers(), "gz hash mismatch rejected")
        expect(throws<ModelInstallException> { GzipModelInstaller.install(gzFile, target, spec(bytes = content.size - 1L)) } && !leftovers(), "decompression past the cap stops")
        expect(throws<ModelInstallException> { GzipModelInstaller.install(gzFile, target, spec(bytes = content.size + 1L)) } && !leftovers(), "short content rejected")
        expect(throws<ModelInstallException> { GzipModelInstaller.install(gzFile, target, spec(s = "0".repeat(64))) } && !leftovers(), "content hash mismatch rejected")

        // A small "bomb": 1 KB of gzip that inflates to 50 MB must stop at the pinned size.
        val bomb = gz(ByteArray(50_000_000))
        val bombFile = File(tmp, "bomb.gz").apply { writeBytes(bomb) }
        expect(throws<ModelInstallException> { GzipModelInstaller.install(bombFile, target, spec(bomb.size.toLong(), sha(bomb), 1_000_000L, "0".repeat(64))) } && !leftovers(), "gzip bomb stopped at the cap")

        val corrupt = packed.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        val corruptFile = File(tmp, "corrupt.gz").apply { writeBytes(corrupt) }
        expect(throws<ModelInstallException> { GzipModelInstaller.install(corruptFile, target, spec(gzSha = sha(corrupt))) } && !leftovers(), "corrupt gzip rejected")
        target.writeText("old")
        expect(throws<ModelInstallException> { GzipModelInstaller.install(gzFile, target, spec(s = "0".repeat(64))) }, "failed reinstall")
        expect(target.readText() == "old", "failed install leaves the previous file untouched")
    } finally {
        tmp.deleteRecursively()
    }
}

private fun nativeUnavailableChecks() {
    if (BergamotNative.isAvailable) return
    expect(BergamotNative.availability is TranslationAvailability.Unavailable, "missing library reports unavailable")
    val backend = BergamotBackend { null }
    val error = try { backend.translate("hi", listOf(LanguagePair(EN, RU))); null } catch (e: IllegalStateException) { e }
    expect(error?.message == "On-device translation is not included in this build", "backend degrades with a message")
    backend.close()
    backend.close()
    expect(throws<IllegalStateException> { backend.translate("hi", listOf(LanguagePair(EN, RU))) }, "closed backend refuses work")
}

/** Verifies pins against real downloads, installs them, and (if the JNI library loads) translates. */
private fun realModelChecks(downloads: File) {
    val tmp = Files.createTempDirectory("translation-models").toFile()
    try {
        val dirs = HashMap<LanguagePair, File>()
        for (spec in TranslationModels.ALL) {
            val dir = File(tmp, spec.pair.id).apply { mkdirs() }
            for (f in spec.files) {
                val gzFile = File(File(downloads, spec.pair.id), f.fileName + ".gz")
                if (!gzFile.isFile) { expect(false, "missing download $gzFile"); continue }
                GzipModelInstaller.install(gzFile, File(dir, f.fileName), f)
            }
            expect(spec.files.all { File(dir, it.fileName).length() == it.bytes }, "${spec.pair} real files match every pin")
            dirs[spec.pair] = dir
        }
        if (!BergamotNative.isAvailable) {
            println("libvc_bergamot not on java.library.path: skipped JNI translation")
            return
        }
        BergamotBackend { dirs[it] }.use { backend ->
            val engine = RoutedTranslationEngine({ dirs.keys }, backend, Dispatchers.IO)
            val samples = listOf(
                Triple(RU, EN, "Проверьте давление в шинах перед поездкой."),
                Triple(EN, RU, "Check the tire pressure before the trip."),
                Triple(UK, EN, "Перевірте тиск у шинах перед поїздкою."),
                Triple(EN, UK, "Check the tire pressure before the trip."),
                Triple(RU, UK, "Проверьте давление в шинах перед поездкой."),
                Triple(EN, RU, "Emoji 🚗 and \"quotes\" survive the UTF-8 bridge.")
            )
            for ((from, to, text) in samples) {
                val start = System.nanoTime()
                val out = runBlocking { engine.translate(text, from, to) }
                val ms = (System.nanoTime() - start) / 1_000_000
                println("JNI ${from.code}->${to.code} ${ms} ms: $text => $out")
                expect(out.isNotBlank() && out != text, "JNI ${from.code}->${to.code} produced a translation")
            }
            val emoji = runBlocking { engine.translate("🚗", EN, RU) }
            expect(emoji.isNotEmpty(), "non-BMP input does not crash the bridge")
            backend.release(LanguagePair(RU, EN))
            expect(runBlocking { engine.translate("Да.", RU, EN) }.isNotBlank(), "released model reloads on demand")
            expect(throws<UnsupportedTranslationException> { backend.translate("x", listOf(LanguagePair(RU, UK))) }, "no direct ru-uk model")
        }
        // A broken install must surface as an exception, not kill the process.
        val empty = File(tmp, "empty").apply { mkdirs() }
        BergamotBackend { empty }.use { broken ->
            val error = try { broken.translate("Привет", listOf(LanguagePair(RU, EN))); null } catch (e: IllegalStateException) { e }
            println("missing model files -> ${error?.javaClass?.simpleName}: ${error?.message?.lineSequence()?.firstOrNull()}")
            expect(error != null, "missing model files raise IllegalStateException")
        }
    } finally {
        tmp.deleteRecursively()
    }
}

fun main(args: Array<String>) {
    registryChecks()
    routeChecks()
    engineChecks()
    installerChecks()
    nativeUnavailableChecks()
    args.getOrNull(0)?.let { realModelChecks(File(it)) }
    println("$checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

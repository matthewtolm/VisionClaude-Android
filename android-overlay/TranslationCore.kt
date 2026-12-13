package com.meta.wearable.dat.externalsampleapps.cameraaccess.translation

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/*
 * Pure Kotlin translation core (no android.* imports; JVM-checked by jvm-checks/TranslationChecks.kt).
 * Engine: Mozilla Bergamot with the Firefox translation models, on-device. See docs/translation-engine.md.
 */

enum class TranslationLanguage(val code: String, val label: String) {
    ENGLISH("en", "English"),
    RUSSIAN("ru", "Russian"),
    UKRAINIAN("uk", "Ukrainian");

    companion object {
        fun fromCode(code: String): TranslationLanguage? = values().firstOrNull { it.code == code.lowercase() }
    }
}

data class LanguagePair(val from: TranslationLanguage, val to: TranslationLanguage) {
    val id: String get() = from.code + "-" + to.code
    override fun toString() = id
}

enum class ModelFileKind { MODEL, VOCAB, SHORTLIST }

/**
 * One gzip file from the Mozilla model registry. [gzSha256]/[gzBytes] are pinned by us (the registry publishes no
 * hash for vocab and shortlist files); [sha256]/[bytes] are of the decompressed file (for the model they equal the
 * registry's uncompressedHash/uncompressedSize).
 */
data class TranslationModelFile(
    val kind: ModelFileKind,
    val path: String,
    val gzBytes: Long,
    val gzSha256: String,
    val bytes: Long,
    val sha256: String
) {
    val fileName: String get() = path.substringAfterLast('/').removeSuffix(".gz")
}

data class TranslationModelSpec(
    val pair: LanguagePair,
    val architecture: String,
    val releaseStatus: String,
    val files: List<TranslationModelFile>
) {
    fun file(kind: ModelFileKind): TranslationModelFile = files.single { it.kind == kind }
    val downloadBytes: Long get() = files.sumOf { it.gzBytes }
    val installedBytes: Long get() = files.sumOf { it.bytes }
    val sizeLabel: String get() = "${mb(downloadBytes)} MB download, ${mb(installedBytes)} MB installed"
    /** Marker written after a verified install; changes whenever any pinned file changes. */
    val installId: String get() = files.joinToString("/") { it.sha256.take(16) }

    private fun mb(bytes: Long) = (bytes + 500_000) / 1_000_000
}

/**
 * Pinned Firefox translation models (registry `db/models.json`, generated 2026-12-13T00:45:43Z, verified the same
 * day: every model's uncompressedHash matched, and all four produced correct translations with Bergamot).
 */
object TranslationModels {
    const val BASE_URL = "https://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data/"
    const val REGISTRY_URL = BASE_URL + "db/models.json"

    private fun f(kind: ModelFileKind, path: String, gzBytes: Long, gzSha: String, bytes: Long, sha: String) =
        TranslationModelFile(kind, path, gzBytes, gzSha, bytes, sha)

    private val EN = TranslationLanguage.ENGLISH
    private val RU = TranslationLanguage.RUSSIAN
    private val UK = TranslationLanguage.UKRAINIAN

    val RU_EN = TranslationModelSpec(LanguagePair(RU, EN), "base-memory", "Release", listOf(
        f(ModelFileKind.MODEL, "models/ru-en/next26_RSpwfHrcSUC_rKTnhOEXzw/exported/model.ruen.intgemm.alphas.bin.gz",
            22_805_722, "1dc70ffc7dce84d46ad13b8c1908c46f0dfbf4e2ed1daaffb8b8b04315e00aa3",
            31_561_787, "aa0efa194b3dbd2da129ba0b8db8ef139126cb0914e57072f62061294746f1e2"),
        f(ModelFileKind.VOCAB, "models/ru-en/next26_RSpwfHrcSUC_rKTnhOEXzw/exported/vocab.ruen.spm.gz",
            441_622, "20f7d8032b12a7c1bba99784fca60ccf1d49e782f3cad8791e8cf0c2063b334c",
            952_371, "de8af5f87e231ee4016cec4bb482e6b584cb1ca34dcb624fc7b8398f25bb35df"),
        f(ModelFileKind.SHORTLIST, "models/ru-en/next26_RSpwfHrcSUC_rKTnhOEXzw/exported/lex.50.50.ruen.s2t.bin.gz",
            2_139_703, "012674431e3a248e5f647e88e254331eca37f661960ea82ceb93dab78850ccd8",
            4_397_908, "c944e753f298bbdf6506388de7257fb48cbd12c83e2807e2c284fc323771895b")
    ))

    val UK_EN = TranslationModelSpec(LanguagePair(UK, EN), "tiny", "Release", listOf(
        f(ModelFileKind.MODEL, "models/uk-en/spring-2024_WEPBsc-zQWSDn34b5KFscw/exported/model.uken.intgemm.alphas.bin.gz",
            12_677_432, "7cbdd1d664b22e757320ba47f79c7f658d3a581383e1f73868fce83b3fcad3d1",
            17_141_051, "2e7b8bc9d2569d8b4ae244e964cdc343a0aa3735cc83ecb664be84a37cb45f48"),
        f(ModelFileKind.VOCAB, "models/uk-en/spring-2024_WEPBsc-zQWSDn34b5KFscw/exported/vocab.uken.spm.gz",
            415_266, "7dbbba94effd24a118ade251686c0cea991217c29123362b36f56ea5f2de6362",
            886_410, "8b51480dfc4ca2d7a08d2bfdaa9e57353ca97e6cf3d5f9aba4c0179d3665bfc0"),
        f(ModelFileKind.SHORTLIST, "models/uk-en/spring-2024_WEPBsc-zQWSDn34b5KFscw/exported/lex.50.50.uken.s2t.bin.gz",
            1_790_588, "86af22d2c43268f87fc5b5ba32485d25defceba5ed38195b27e6c25c44c07ab9",
            3_914_120, "32b5e0df493671a223cb5cb32430181cbb7fe6b5562c91dbc3d35410d37e5ff6")
    ))

    /** "Release Android" entry (smaller base-memory student); the desktop entry is a larger "base" model. */
    val EN_RU = TranslationModelSpec(LanguagePair(EN, RU), "base-memory", "Release Android", listOf(
        f(ModelFileKind.MODEL, "models/en-ru/retrain_base-memory_KJ23-iDVTcymG1ZldWY17w/exported/model.enru.intgemm.alphas.bin.gz",
            21_988_864, "e766bc83434f4a9ff4110abe5450043a62cd402c6a7a8bca5e3e4d83b408dcb4",
            31_561_787, "184cb5cda528eeefc0f75f5d0035d787b71d74af135e3c5608d01ae02ecfb920"),
        f(ModelFileKind.VOCAB, "models/en-ru/retrain_base-memory_KJ23-iDVTcymG1ZldWY17w/exported/vocab.enru.spm.gz",
            419_005, "9aa498dce5d27c02ac998c646c51a7475a421500ecdbbd1dff9ff3e77e64b21c",
            904_455, "56ee63e14e8cb926c394242adc3ed7cc602644c3d33058cff2ce2959d52a6258"),
        f(ModelFileKind.SHORTLIST, "models/en-ru/retrain_base-memory_KJ23-iDVTcymG1ZldWY17w/exported/lex.50.50.enru.s2t.bin.gz",
            1_378_563, "9c111984d8207f8dc6b9dd5c17ab4d18042f7c0e34105a09a35909538facc958",
            2_774_540, "4d91839726b960e70b6d05c53d0cffd16262832b1c0e1ea99d66f412dcc6a239")
    ))

    val EN_UK = TranslationModelSpec(LanguagePair(EN, UK), "base-memory", "Release", listOf(
        f(ModelFileKind.MODEL, "models/en-uk/docmt-vocab_a2OVwdI-Sg-SBZ_0Joqb0w/exported/model.enuk.intgemm.alphas.bin.gz",
            22_864_374, "a832a434ce97764c285dd9f7c193d0c283b80a61bf93fbafdcb8a6bd02273e12",
            31_561_787, "ed8bb4a811e1c45a259e91052080d25e5c8b4e2df0e59cb1521c04a57855ef97"),
        f(ModelFileKind.VOCAB, "models/en-uk/docmt-vocab_a2OVwdI-Sg-SBZ_0Joqb0w/exported/vocab.enuk.spm.gz",
            436_850, "3e8e291d2c09f9ef98bace26e8092269807bbdad69f367d9a11b5c7c2cc009bb",
            922_077, "4dd6a91feff71e745395dcc0d52f885848ca0d843d5f70628ca51b3be1b70b45"),
        f(ModelFileKind.SHORTLIST, "models/en-uk/docmt-vocab_a2OVwdI-Sg-SBZ_0Joqb0w/exported/lex.50.50.enuk.s2t.bin.gz",
            1_564_122, "0c368488f43c5165c341b5112a02e42a1fabcc7bd0103d56262da025a9b3196f",
            3_054_364, "dbfd4f8dc95da9c575164f7fc95ef00a2fb5f7d9f51b656559f99eeebdb57c87")
    ))

    val ALL: List<TranslationModelSpec> = listOf(RU_EN, EN_RU, UK_EN, EN_UK)

    fun spec(pair: LanguagePair): TranslationModelSpec? = ALL.firstOrNull { it.pair == pair }
}

class UnsupportedTranslationException(message: String) : IllegalArgumentException(message)

/** Direct model if one exists, otherwise pivot through English (ru<->uk = ru->en->uk). */
object TranslationRoutes {
    fun route(from: TranslationLanguage, to: TranslationLanguage): List<LanguagePair> {
        if (from == to) return emptyList()
        val direct = LanguagePair(from, to)
        if (TranslationModels.spec(direct) != null) return listOf(direct)
        val first = LanguagePair(from, TranslationLanguage.ENGLISH)
        val second = LanguagePair(TranslationLanguage.ENGLISH, to)
        if (from != TranslationLanguage.ENGLISH && to != TranslationLanguage.ENGLISH &&
            TranslationModels.spec(first) != null && TranslationModels.spec(second) != null) {
            return listOf(first, second)
        }
        throw UnsupportedTranslationException("No translation model for ${from.label} to ${to.label}")
    }

    fun requiredModels(from: TranslationLanguage, to: TranslationLanguage): List<TranslationModelSpec> =
        route(from, to).map { TranslationModels.spec(it)!! }
}

/** Marian/Bergamot model configuration, matching Mozilla's own inference settings (pipeline/eval/translators.py). */
object MarianConfig {
    fun yaml(modelDir: File, spec: TranslationModelSpec): String {
        fun p(kind: ModelFileKind) = quote(File(modelDir, spec.file(kind).fileName).absolutePath)
        val vocab = p(ModelFileKind.VOCAB)
        return """
            |bergamot-mode: wasm
            |models: [${p(ModelFileKind.MODEL)}]
            |vocabs: [$vocab, $vocab]
            |shortlist: [${p(ModelFileKind.SHORTLIST)}, false]
            |beam-size: 1
            |normalize: 1.0
            |word-penalty: 0
            |max-length-break: 128
            |mini-batch-words: 1024
            |workspace: 128
            |max-length-factor: 2.0
            |skip-cost: true
            |cpu-threads: 0
            |quiet: true
            |quiet-translation: true
            |gemm-precision: int8shiftAlphaAll
            |alignment: soft
            |""".trimMargin()
    }

    /** YAML single-quoted scalar. Paths are app-private, but never let one break the document. */
    fun quote(path: String): String {
        require(path.none { it == '\n' || it == '\r' || it == '\u0000' }) { "Invalid model path" }
        return "'" + path.replace("'", "''") + "'"
    }
}

object TranslationText {
    /** Upper bound per request: keeps one call to a few seconds on a phone and bounds memory. */
    const val MAX_INPUT_CHARS = 2_000

    fun validate(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length > MAX_INPUT_CHARS) {
            throw IllegalArgumentException("Text is too long to translate at once (max $MAX_INPUT_CHARS characters)")
        }
        return trimmed
    }
}

/** What the app (dialog, later live speech translation) uses. */
interface TranslationEngine {
    /** Pairs whose models are installed (direct models only; pivots are derived). */
    fun installedPairs(): Set<LanguagePair>

    /** Missing model downloads needed for [from] -> [to] (empty when ready). Throws if the pair is unsupported. */
    fun missingModels(from: TranslationLanguage, to: TranslationLanguage): List<TranslationModelSpec> =
        TranslationRoutes.requiredModels(from, to).filter { it.pair !in installedPairs() }

    suspend fun translate(text: String, from: TranslationLanguage, to: TranslationLanguage): String
}

/** A blocking backend that runs one route (1 or 2 hops). Implemented by BergamotNative on Android. */
interface TranslationBackend {
    fun translate(text: String, route: List<LanguagePair>): String
}

class ModelsMissingException(val missing: List<TranslationModelSpec>) :
    IllegalStateException("Download the " + missing.joinToString(", ") { it.pair.id } + " translation model first")

/** Routing, validation and threading around a [TranslationBackend]; every call runs on [dispatcher]. */
class RoutedTranslationEngine(
    private val installed: () -> Set<LanguagePair>,
    private val backend: TranslationBackend,
    private val dispatcher: CoroutineDispatcher
) : TranslationEngine {
    override fun installedPairs(): Set<LanguagePair> = installed()

    override suspend fun translate(text: String, from: TranslationLanguage, to: TranslationLanguage): String {
        val input = TranslationText.validate(text)
        val route = TranslationRoutes.route(from, to)
        if (input.isEmpty() || route.isEmpty()) return input
        val missing = missingModels(from, to)
        if (missing.isNotEmpty()) throw ModelsMissingException(missing)
        return withContext(dispatcher) { backend.translate(input, route) }
    }
}

class ModelInstallException(message: String) : IOException(message)

/** Verify a downloaded .gz against its pins and decompress it with a hard size cap. */
object GzipModelInstaller {
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    /**
     * [gz] must already match [TranslationModelFile.gzBytes]; its SHA-256 is checked here again. Writes [target]
     * only if the decompressed bytes match exactly in size and SHA-256; never leaves a partial [target].
     */
    fun install(gz: File, target: File, file: TranslationModelFile) {
        if (gz.length() != file.gzBytes) throw ModelInstallException("${file.fileName}: unexpected download size")
        if (sha256Hex(gz) != file.gzSha256) throw ModelInstallException("${file.fileName} failed the integrity check")
        val part = File(target.parentFile, target.name + ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            GZIPInputStream(gz.inputStream().buffered(), 64 * 1024).use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        written += n
                        if (written > file.bytes) throw ModelInstallException("${file.fileName}: larger than expected")
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            if (written != file.bytes) throw ModelInstallException("${file.fileName}: incomplete ($written of ${file.bytes} bytes)")
            if (hex(digest.digest()) != file.sha256) throw ModelInstallException("${file.fileName} failed the integrity check")
            target.delete()
            if (!part.renameTo(target)) throw ModelInstallException("Could not install ${file.fileName}")
        } catch (e: java.util.zip.ZipException) {
            throw ModelInstallException("${file.fileName}: corrupt download")
        } finally {
            part.delete()
        }
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}

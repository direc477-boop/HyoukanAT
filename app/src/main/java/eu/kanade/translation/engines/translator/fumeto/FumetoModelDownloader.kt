package eu.kanade.translation.engines.translator.fumeto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import logcat.LogPriority
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * On-demand SHA-256-verified downloader for FumetoTranslate (~431 MB) when the
 * APK is built without bundled `models/fumeto/` assets (default build).
 */
internal object FumetoModelDownloader {

    private const val REPO_PATH =
        "fumetodev/fumetotranslate-manga-ja-translator/resolve/d30bf6fc9a8656e80800d5362e7bcb2b9199f6b2/int8"

    private val BASE_URLS = listOf(
        "https://huggingface.co/$REPO_PATH",
        "https://hf-mirror.com/$REPO_PATH",
    )

    private const val MAX_ATTEMPTS_PER_HOST = 3
    private const val INITIAL_RETRY_BACKOFF_MS = 1_500L

    private const val ENCODER_SIZE = 358_353_978L
    private const val ENCODER_SHA256 = "55f914d801a3b5259b5ce556017dc2ba8a8d692fb8d6d6005d7dbed6c1387c0e"

    private const val DECODER_SIZE = 90_095_234L
    private const val DECODER_SHA256 = "f49ca242e7bf58d32a8603c834c7763653df74b9c2babc51f30112ea23034bbf"

    private const val TOKENIZER_SIZE = 7_137_261L
    private const val TOKENIZER_SHA256 = "0c4ee1d8c68b53c06965a7a93fda4d3976c2cce593bcc6174d48a87a8388e0d5"

    private const val SPM_MODEL_SIZE = 263_858L
    private const val SPM_MODEL_SHA256 = "727ebc8b3f8c5acba88c9d49300a77e9792f6bf1526288121c67b104b7384eb0"

    fun areAllVerified(dir: File): Boolean =
        verifyFile(File(dir, "encoder.int8.onnx"), ENCODER_SIZE, ENCODER_SHA256) &&
            verifyFile(File(dir, "decoder.int8.onnx"), DECODER_SIZE, DECODER_SHA256) &&
            File(dir, "enc-vocab.tsv").let { it.isFile && it.length() > 0L } &&
            File(dir, "spm-pieces.txt").let { it.isFile && it.length() > 0L }

    fun ensureDownloaded(dir: File) {
        if (!dir.exists() && !dir.mkdirs()) {
            error("Cannot create Fumeto model directory: ${dir.absolutePath}")
        }
        val encoder = File(dir, "encoder.int8.onnx")
        if (!verifyFile(encoder, ENCODER_SIZE, ENCODER_SHA256)) {
            downloadFromMirrors("encoder.int8.onnx", encoder, ENCODER_SIZE, ENCODER_SHA256)
        }
        val decoder = File(dir, "decoder.int8.onnx")
        if (!verifyFile(decoder, DECODER_SIZE, DECODER_SHA256)) {
            downloadFromMirrors("decoder.int8.onnx", decoder, DECODER_SIZE, DECODER_SHA256)
        }
        val encVocab = File(dir, "enc-vocab.tsv")
        if (!encVocab.isFile || encVocab.length() == 0L) {
            val tokJson = File(dir, "tokenizer.json")
            try {
                downloadFromMirrors("tokenizer/tokenizer.json", tokJson, TOKENIZER_SIZE, TOKENIZER_SHA256)
                extractUnigramVocab(tokJson, encVocab)
            } finally {
                tokJson.delete()
            }
        }
        val spmPieces = File(dir, "spm-pieces.txt")
        if (!spmPieces.isFile || spmPieces.length() == 0L) {
            val spmModel = File(dir, "decoder-spm.model")
            try {
                downloadFromMirrors("tokenizer/decoder-spm.model", spmModel, SPM_MODEL_SIZE, SPM_MODEL_SHA256)
                extractSpmPieces(spmModel, spmPieces)
            } finally {
                spmModel.delete()
            }
        }
    }

    private fun verifyFile(file: File, expectedSize: Long, expectedSha256: String): Boolean {
        if (!file.isFile || file.length() != expectedSize) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return hex == expectedSha256
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    internal fun downloadFromMirrors(
        relativePath: String,
        target: File,
        expectedSize: Long,
        expectedSha256: String,
        baseUrls: List<String> = BASE_URLS,
        client: OkHttpClient = httpClient,
        maxAttemptsPerHost: Int = MAX_ATTEMPTS_PER_HOST,
        initialBackoffMs: Long = INITIAL_RETRY_BACKOFF_MS,
    ) {
        var lastError: Throwable? = null
        for (base in baseUrls) {
            val url = "$base/$relativePath"
            for (attempt in 1..maxAttemptsPerHost) {
                try {
                    downloadVerified(url, target, expectedSize, expectedSha256, client)
                    return
                } catch (failure: Throwable) {
                    if (failure is Error) throw failure
                    lastError = failure
                    logcat(LogPriority.WARN, failure) {
                        "Fumeto download attempt $attempt/$maxAttemptsPerHost failed for $url"
                    }
                    if (attempt < maxAttemptsPerHost && initialBackoffMs > 0L) {
                        Thread.sleep(initialBackoffMs * attempt)
                    }
                }
            }
        }
        throw IllegalStateException(
            "Failed downloading ${target.name} from all mirrors: ${lastError?.message}",
            lastError,
        )
    }

    internal fun downloadVerified(
        url: String,
        target: File,
        expectedSize: Long,
        expectedSha256: String,
        client: OkHttpClient = httpClient,
    ) {
        logcat(LogPriority.INFO) { "Fumeto on-demand download: $url -> ${target.name}" }
        val tmp = File(target.parentFile, "${target.name}.part")
        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "HyoukanAT-FumetoDownloader/1.0")
                .build()
            client.newCall(request).execute().use { response ->
                val code = response.code
                check(code in 200..299) { "HTTP $code downloading ${target.name} from $url" }
                val body = checkNotNull(response.body) { "Empty response body downloading ${target.name} from $url" }

                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                body.byteStream().use { inp ->
                    tmp.outputStream().buffered().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            total += n
                            check(total <= expectedSize) { "Download exceeded $expectedSize bytes for ${target.name}" }
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                        }
                    }
                }
                check(total == expectedSize) { "Size mismatch for ${target.name}: expected $expectedSize, got $total" }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                check(actualSha == expectedSha256) { "SHA-256 mismatch for ${target.name}: expected $expectedSha256, got $actualSha" }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun extractUnigramVocab(tokenizerJson: File, outTsv: File) {
        val root = Json.parseToJsonElement(tokenizerJson.readText(Charsets.UTF_8)).jsonObject
        val vocab = root["model"]?.jsonObject?.get("vocab")?.jsonArray
            ?: error("Fumeto tokenizer.json missing model.vocab")
        val tmp = File(outTsv.parentFile, "${outTsv.name}.part")
        tmp.bufferedWriter(Charsets.UTF_8).use { w ->
            for (entry in vocab) {
                val pair = entry.jsonArray
                val piece = pair[0].jsonPrimitive.content
                val score = pair[1].jsonPrimitive.content
                w.write("$piece\t$score\n")
            }
        }
        if (outTsv.exists()) outTsv.delete()
        if (!tmp.renameTo(outTsv)) tmp.copyTo(outTsv, overwrite = true)
        tmp.delete()
    }

    private fun extractSpmPieces(spmModel: File, outTxt: File) {
        val data = spmModel.readBytes()
        val tmp = File(outTxt.parentFile, "${outTxt.name}.part")
        tmp.bufferedWriter(Charsets.UTF_8).use { w ->
            var offset = 0
            while (offset < data.size) {
                val (tag, next) = readVarint(data, offset)
                offset = next
                val field = tag ushr 3
                val wire = tag and 0x7
                when {
                    field == 1 && wire == 2 -> {
                        val (len, bodyStart) = readVarint(data, offset)
                        val (piece, type) = parseSentencePiece(data, bodyStart, bodyStart + len)
                        w.write("$piece\t$type\n")
                        offset = bodyStart + len
                    }
                    wire == 2 -> {
                        val (len, bodyStart) = readVarint(data, offset)
                        offset = bodyStart + len
                    }
                    wire == 0 -> offset = readVarint(data, offset).second
                    wire == 5 -> offset += 4
                    wire == 1 -> offset += 8
                    else -> error("Unsupported wire type $wire in decoder-spm.model")
                }
            }
        }
        if (outTxt.exists()) outTxt.delete()
        if (!tmp.renameTo(outTxt)) tmp.copyTo(outTxt, overwrite = true)
        tmp.delete()
    }

    private fun parseSentencePiece(data: ByteArray, start: Int, end: Int): Pair<String, Int> {
        var piece = ""
        var type = 1
        var offset = start
        while (offset < end) {
            val (tag, next) = readVarint(data, offset)
            offset = next
            val field = tag ushr 3
            val wire = tag and 0x7
            when {
                field == 1 && wire == 2 -> {
                    val (len, bodyStart) = readVarint(data, offset)
                    piece = String(data, bodyStart, len, Charsets.UTF_8)
                    offset = bodyStart + len
                }
                field == 3 && wire == 0 -> {
                    val (v, nextOff) = readVarint(data, offset)
                    type = v
                    offset = nextOff
                }
                wire == 2 -> {
                    val (len, bodyStart) = readVarint(data, offset)
                    offset = bodyStart + len
                }
                wire == 0 -> offset = readVarint(data, offset).second
                wire == 5 -> offset += 4
                wire == 1 -> offset += 8
                else -> error("Unsupported wire type $wire in SentencePiece proto")
            }
        }
        return piece to type
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Int, Int> {
        var result = 0
        var shift = 0
        var offset = start
        while (true) {
            val b = data[offset++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return result to offset
            shift += 7
        }
    }
}

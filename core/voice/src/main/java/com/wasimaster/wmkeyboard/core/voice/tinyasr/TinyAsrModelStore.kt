package com.wasimaster.wmkeyboard.core.voice.tinyasr

import com.wasimaster.wmkeyboard.core.integrity.IntegrityChecks
import java.io.File
import java.security.MessageDigest

/**
 * Where the TinyASR Bengali model lives: `filesDir/tinyasr_models/`, the same
 * layout BornoBit / Bit2Board use, so a model already downloaded there is the
 * same pair of files: the Zapformer recognizer (`bn.tzf`) and the Silero VAD
 * (`silero_vad.onnx`) it needs beside it.
 *
 * Both arrive gzip-compressed from Telegram's TinyASR repository on Hugging
 * Face and are only unpacked once the archive's SHA-256 matches the pin
 * below — the pins BornoBit ships, checked there against the same files.
 */
object TinyAsrModelStore {
    const val MODEL_FILE_NAME = "bn.tzf"
    const val MODEL_URL =
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/bn.tzf.gz"

    /** SHA-256 of the `.gz` archive at [MODEL_URL], as pinned in BornoBit. */
    const val MODEL_ARCHIVE_SHA256 =
        "acf676cdf33b97072f83224a5af7af105f1a4d86d7e448b6a4afc5d387cba791"

    /** Approximate archive size, for the download row and progress. */
    const val MODEL_ARCHIVE_BYTES = 35_834_382L

    const val VAD_FILE_NAME = "silero_vad.onnx"
    const val VAD_URL =
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz"

    /** SHA-256 of the `.gz` archive at [VAD_URL], as pinned in BornoBit. */
    const val VAD_ARCHIVE_SHA256 =
        "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"

    const val VAD_ARCHIVE_BYTES = 1_936_861L

    /** The unpacked model is tens of megabytes; anything smaller is not one. */
    private const val MIN_MODEL_BYTES = 8_000_000L
    private const val MIN_VAD_BYTES = 500_000L

    /** The languages the downloaded model hears. Bengali only, for now. */
    val LANGUAGES: Set<String> = setOf("bn")

    fun supports(languageId: String): Boolean =
        languageId.substringBefore('-').lowercase() in LANGUAGES

    fun rootDir(filesDir: File): File = File(filesDir, "tinyasr_models")
    fun modelFile(filesDir: File): File = File(rootDir(filesDir), MODEL_FILE_NAME)
    fun vadFile(filesDir: File): File = File(rootDir(filesDir), VAD_FILE_NAME)
    fun modelArchivePart(filesDir: File): File = File(rootDir(filesDir), "$MODEL_FILE_NAME.gz.part")
    fun vadArchivePart(filesDir: File): File = File(rootDir(filesDir), "$VAD_FILE_NAME.gz.part")

    /** A TinyASR model file starts with its `TZF` magic. */
    fun looksLikeModel(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_MODEL_BYTES) return false
        val head = ByteArray(3)
        val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
        return read == 3 && head[0] == 'T'.code.toByte() &&
            head[1] == 'Z'.code.toByte() && head[2] == 'F'.code.toByte()
    }

    fun hasValidVad(filesDir: File): Boolean =
        vadFile(filesDir).let { it.isFile && it.length() >= MIN_VAD_BYTES }

    /** Model and VAD both in place: dictation can run. */
    fun isReady(filesDir: File): Boolean =
        looksLikeModel(modelFile(filesDir)) && hasValidVad(filesDir)

    /** Whether [file]'s SHA-256 is [expected]. */
    fun hasChecksum(file: File, expected: String): Boolean {
        if (!file.isFile) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return IntegrityChecks.accept(
            digest.digest().joinToString("") { "%02x".format(it) } == expected,
            file.name,
        )
    }

    /** Deletes the model, the VAD and any partial archives. */
    fun delete(filesDir: File) {
        modelFile(filesDir).delete()
        vadFile(filesDir).delete()
        modelArchivePart(filesDir).delete()
        vadArchivePart(filesDir).delete()
    }
}

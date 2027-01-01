package com.wasimaster.wmkeyboard.core.voice.tinyasr

import android.os.Build
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Telegram TinyASR (Zapformer + Silero VAD), the offline Bengali dictation
 * engine carried over from BornoBit / Bit2Board, where it is proven for
 * Bangla voice typing. One model, Bengali only for now
 * ([TinyAsrModelStore.LANGUAGES]).
 *
 * The native library (`libwmtinyasr.so`, built by `native/tinyasr-jni` from
 * the prebuilt `libtinyasr.a`) ships in `src/tinyasr/jniLibs` for arm64
 * only, on the `speech` gate with Whistle and whisper.cpp. Where the
 * library is absent — another ABI, or a build made before it was added —
 * [available] is false and dictation falls back to the other engines; there
 * is no stub to keep in step. The model itself downloads in-app with
 * SHA-256 verification ([TinyAsrDownloadManager]).
 *
 * The engine is process-global and holds one model, loaded on first use and
 * kept. Every call is serialized on [lock]: TinyASR objects are not
 * thread-safe.
 */
object TinyAsrEngine {

    private val lock = Any()

    /** Whether this device's ABI can carry the library at all. */
    val shipped: Boolean
        get() = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

    private val libraryLoaded: Boolean by lazy {
        shipped && runCatching { System.loadLibrary("wmtinyasr") }.isSuccess
    }

    /** Whether the native engine is loaded on this device and build. */
    val available: Boolean get() = libraryLoaded

    private var modelsPtr: Long = 0L
    private var loadedModelPath: String? = null

    /** Whether a model is loaded and resident, for the resources screen. */
    val isOpen: Boolean get() = synchronized(lock) { modelsPtr != 0L }

    /**
     * Loads the downloaded model if it is not the one already loaded. Called
     * while the phrase is still being said, so the first clip does not wait
     * for it. Blocking; call off the main thread.
     */
    fun warm(filesDir: File) = synchronized(lock) {
        ensureLoaded(filesDir)
    }

    /** Frees the loaded model. Blocking; call off the main thread. */
    fun release() = synchronized(lock) {
        if (modelsPtr != 0L && libraryLoaded) runCatching { nativeFree(modelsPtr) }
        modelsPtr = 0L
        loadedModelPath = null
    }

    private fun ensureLoaded(filesDir: File) {
        check(available) { "TinyASR is not available on this device" }
        val model = TinyAsrModelStore.modelFile(filesDir)
        val vad = TinyAsrModelStore.vadFile(filesDir)
        require(TinyAsrModelStore.isReady(filesDir)) {
            "The TinyASR Bengali model is not downloaded. Download it in Voice typing settings."
        }
        if (modelsPtr != 0L && loadedModelPath == model.absolutePath) return
        if (modelsPtr != 0L) {
            runCatching { nativeFree(modelsPtr) }
            modelsPtr = 0L
            loadedModelPath = null
        }
        // Pin TinyASR's worker pool to the big cores, as BornoBit does, and
        // give it as many threads as that found (capped at four).
        val bigCores = runCatching { nativePinBigCores(90) }.getOrDefault(0)
        val threads = (if (bigCores > 0) bigCores else 2).coerceIn(1, 4)
        val errOut = arrayOfNulls<String>(1)
        val ptr = nativeLoadFile(model.absolutePath, vad.absolutePath, null, threads, errOut)
        check(ptr != 0L) {
            errOut[0]?.takeIf { it.isNotBlank() } ?: "Failed to load the TinyASR Bengali model"
        }
        modelsPtr = ptr
        loadedModelPath = model.absolutePath
    }

    /**
     * [pcm] (16 kHz mono, in [-1, 1]) as Bengali text. The clip is pushed
     * through a streaming session in one go and finished, the way the other
     * phrase-at-a-time engines here are run; TinyASR's own VAD and
     * end-of-turn detection punctuate it (danda included). [language] is a
     * keyboard language id; anything but Bengali is refused, so the caller
     * can fall back instead of hearing Bangla for another language.
     * Blocking; call off the main thread.
     */
    fun transcribe(filesDir: File, pcm: FloatArray, language: String? = null): String = synchronized(lock) {
        require(language == null || TinyAsrModelStore.supports(language)) {
            "TinyASR hears Bengali only, not $language"
        }
        ensureLoaded(filesDir)
        val errOut = arrayOfNulls<String>(1)
        val session = nativeSessionNew(modelsPtr, "bn", 0, false, errOut)
        check(session != 0L) {
            errOut[0]?.takeIf { it.isNotBlank() } ?: "Could not start a TinyASR session"
        }
        try {
            nativeSessionSetPause(session, 0, true)
            val commits = ArrayList<String>()
            var replaced: String? = null
            // Push in half-second pieces: the session decodes as it hears,
            // and one giant push would hold the lock through all of it.
            val piece = 8_000
            var at = 0
            while (at < pcm.size) {
                val end = minOf(at + piece, pcm.size)
                val events = parseEvents(nativeSessionPush(session, pcm.copyOfRange(at, end)))
                commits += events.commits
                events.replacedText?.let { replaced = it }
                at = end
            }
            val tail = parseEvents(nativeSessionFinish(session))
            commits += tail.commits
            tail.replacedText?.let { replaced = it }
            val text = commits.filter { it.isNotBlank() }.joinToString(" ")
            (replaced?.takeIf { it.isNotBlank() && text.isEmpty() } ?: text).trim()
        } finally {
            runCatching { nativeSessionFree(session) }
        }
    }

    private class Events(val commits: List<String>, val replacedText: String?)

    /**
     * TinyASR's `events_json`: an array of `commit` / `replace` / `partial` /
     * `eou` objects, each carrying word tokens. Only commits (and a replace
     * when nothing committed) become text here; partials are for a live
     * surface this engine does not drive yet.
     */
    private fun parseEvents(json: String?): Events {
        if (json.isNullOrBlank()) return Events(emptyList(), null)
        val array = runCatching { Json.parseToJsonElement(json).jsonArray }.getOrNull()
            ?: return Events(emptyList(), null)
        val commits = ArrayList<String>()
        var replaced: String? = null
        for (element in array) {
            val obj = element as? JsonObject ?: continue
            val words = (obj["words"] as? JsonArray).orEmpty()
            val text = formatWords(words)
            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "commit" -> if (text.isNotEmpty()) commits += text
                "replace" -> replaced = text
            }
        }
        return Events(commits, replaced)
    }

    /** Joins word tokens obeying `join = true` (no leading space for suffixes and newlines). */
    private fun formatWords(words: JsonArray): String {
        val sb = StringBuilder()
        for (element in words) {
            val obj = element as? JsonObject ?: continue
            val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (text.isEmpty()) continue
            val join = obj["join"]?.jsonPrimitive?.booleanOrNull == true
            if (sb.isNotEmpty() && !join && sb[sb.length - 1] != '\n' && text != "\n" && text != "\n\n") {
                sb.append(' ')
            }
            sb.append(text)
        }
        return sb.toString().trim()
    }

    private external fun nativePinBigCores(minPct: Int): Int
    private external fun nativeLoadFile(
        asrPath: String,
        vadPath: String,
        paraPath: String?,
        threads: Int,
        errOut: Array<String?>?,
    ): Long
    private external fun nativeFree(modelsPtr: Long)
    private external fun nativeSessionNew(
        modelsPtr: Long,
        lang: String,
        beam: Int,
        lowCpu: Boolean,
        errOut: Array<String?>?,
    ): Long
    private external fun nativeSessionPush(sessionPtr: Long, pcm: FloatArray): String?
    private external fun nativeSessionFinish(sessionPtr: Long): String?
    private external fun nativeSessionSetPause(sessionPtr: Long, minPauseMs: Int, autoPunctuate: Boolean)
    private external fun nativeSessionFree(sessionPtr: Long)
}

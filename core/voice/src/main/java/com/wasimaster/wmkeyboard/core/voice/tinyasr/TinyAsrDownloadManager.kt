package com.wasimaster.wmkeyboard.core.voice.tinyasr

import android.os.StatFs
import androidx.annotation.StringRes
import com.wasimaster.wmkeyboard.common.R as CommonR
import com.wasimaster.wmkeyboard.core.download.DownloadException
import com.wasimaster.wmkeyboard.core.download.FileDownloader
import com.wasimaster.wmkeyboard.core.netlog.NetSource
import com.wasimaster.wmkeyboard.core.netlog.OfflineBuild
import com.wasimaster.wmkeyboard.voice.R
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Downloads the TinyASR Bengali model and its Silero VAD into
 * [TinyAsrModelStore], on the same spine as Whistle's manager: its own IO
 * scope so progress outlives the screen, [FileDownloader]'s resumable
 * `.part`, and each archive is only unpacked once its SHA-256 matches the
 * pin. The model is fetched first, then the VAD; progress counts both.
 */
object TinyAsrDownloadManager {

    sealed interface Status {
        data object NotDownloaded : Status
        data class Downloading(val bytes: Long, val total: Long) : Status

        /** Cancelled or interrupted with a `.part` on disk: resumable. */
        data class Paused(val bytes: Long, val total: Long) : Status
        data object Downloaded : Status

        /** [messageArg] is the one argument [messageRes] takes, or "" for none. */
        data class Failed(@StringRes val messageRes: Int, val messageArg: String = "") : Status
    }

    private const val SPACE_MARGIN_BYTES = 16L * 1024 * 1024

    /** Both archives together, for progress. */
    val TOTAL_BYTES: Long = TinyAsrModelStore.MODEL_ARCHIVE_BYTES + TinyAsrModelStore.VAD_ARCHIVE_BYTES

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _status = MutableStateFlow<Status>(Status.NotDownloaded)
    val status: StateFlow<Status> = _status.asStateFlow()

    val isBusy: Boolean get() = job?.isActive == true

    private fun bytesDone(filesDir: File): Long {
        val model = if (TinyAsrModelStore.looksLikeModel(TinyAsrModelStore.modelFile(filesDir))) {
            TinyAsrModelStore.MODEL_ARCHIVE_BYTES
        } else {
            FileDownloader.bytesDone(TinyAsrModelStore.modelArchivePart(filesDir))
        }
        val vad = if (TinyAsrModelStore.hasValidVad(filesDir)) {
            TinyAsrModelStore.VAD_ARCHIVE_BYTES
        } else {
            FileDownloader.bytesDone(TinyAsrModelStore.vadArchivePart(filesDir))
        }
        return model + vad
    }

    /** Seeds [status] from disk; call when the screen appears. */
    fun refresh(filesDir: File) {
        if (isBusy) return
        val done = bytesDone(filesDir)
        _status.value = when {
            TinyAsrModelStore.isReady(filesDir) -> Status.Downloaded
            done > 0 -> Status.Paused(done, TOTAL_BYTES)
            else -> Status.NotDownloaded
        }
    }

    fun start(filesDir: File) {
        if (isBusy || TinyAsrModelStore.isReady(filesDir)) return
        _status.value = Status.Downloading(bytesDone(filesDir), TOTAL_BYTES)
        job = scope.launch {
            try {
                download(filesDir)
                _status.value = Status.Downloaded
            } catch (e: CancellationException) {
                val done = bytesDone(filesDir)
                _status.value = if (done > 0) Status.Paused(done, TOTAL_BYTES) else Status.NotDownloaded
                throw e
            } catch (e: FailedException) {
                _status.value = Status.Failed(e.messageRes, e.messageArg)
            } catch (_: Exception) {
                _status.value = Status.Failed(OfflineBuild.download(CommonR.string.common_error_network))
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    fun delete(filesDir: File) {
        cancel()
        TinyAsrEngine.release()
        TinyAsrModelStore.delete(filesDir)
        _status.value = Status.NotDownloaded
    }

    private class FailedException(@StringRes val messageRes: Int, val messageArg: String = "") : IOException()

    private suspend fun download(filesDir: File) {
        val root = TinyAsrModelStore.rootDir(filesDir)
        root.mkdirs()
        val needed = TOTAL_BYTES - bytesDone(filesDir)
        if (StatFs(root.path).availableBytes < needed + SPACE_MARGIN_BYTES) {
            throw FailedException(
                R.string.core_voice_download_space_error,
                ((needed + SPACE_MARGIN_BYTES) / 1e6).roundToInt().toString(),
            )
        }
        if (!TinyAsrModelStore.looksLikeModel(TinyAsrModelStore.modelFile(filesDir))) {
            fetchArchive(
                url = TinyAsrModelStore.MODEL_URL,
                part = TinyAsrModelStore.modelArchivePart(filesDir),
                archiveBytes = TinyAsrModelStore.MODEL_ARCHIVE_BYTES,
                sha256 = TinyAsrModelStore.MODEL_ARCHIVE_SHA256,
                target = TinyAsrModelStore.modelFile(filesDir),
                doneBefore = 0L,
            )
        }
        if (!TinyAsrModelStore.hasValidVad(filesDir)) {
            fetchArchive(
                url = TinyAsrModelStore.VAD_URL,
                part = TinyAsrModelStore.vadArchivePart(filesDir),
                archiveBytes = TinyAsrModelStore.VAD_ARCHIVE_BYTES,
                sha256 = TinyAsrModelStore.VAD_ARCHIVE_SHA256,
                target = TinyAsrModelStore.vadFile(filesDir),
                doneBefore = TinyAsrModelStore.MODEL_ARCHIVE_BYTES,
            )
        }
        check(TinyAsrModelStore.isReady(filesDir)) { "TinyASR model did not unpack into place" }
    }

    /**
     * One archive: fetch it resumably, verify its SHA-256 against the pin,
     * then gunzip it onto [target]. Wrong bytes cannot be resumed into right
     * ones, so a checksum failure discards the `.part`.
     */
    private suspend fun fetchArchive(
        url: String,
        part: File,
        archiveBytes: Long,
        sha256: String,
        target: File,
        doneBefore: Long,
    ) {
        try {
            // No exact size: the catalog's byte count is approximate, and the
            // SHA-256 below is the real check on what arrived.
            FileDownloader.fetch(url, part, null, NetSource.DOWNLOAD_WHISPER) {
                _status.value = Status.Downloading(doneBefore + it.coerceAtMost(archiveBytes), TOTAL_BYTES)
            }
        } catch (e: DownloadException) {
            throw when (e) {
                is DownloadException.Http -> FailedException(R.string.core_voice_download_http_error, e.status.toString())
                is DownloadException.Interrupted -> FailedException(R.string.core_voice_download_interrupted_error)
                is DownloadException.Blocked -> FailedException(CommonR.string.common_error_download_held)
                is DownloadException.WrongSize, is DownloadException.Mismatch ->
                    FailedException(R.string.core_voice_tinyasr_checksum_error)
            }
        }
        if (!TinyAsrModelStore.hasChecksum(part, sha256)) {
            FileDownloader.discard(part)
            throw FailedException(R.string.core_voice_tinyasr_checksum_error)
        }
        val unpacked = File(target.path + ".part")
        try {
            GZIPInputStream(part.inputStream().buffered()).use { input ->
                unpacked.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            target.delete()
            check(unpacked.renameTo(target)) { "could not move the unpacked model into place" }
        } finally {
            unpacked.delete()
            part.delete()
            FileDownloader.discard(part)
        }
    }
}

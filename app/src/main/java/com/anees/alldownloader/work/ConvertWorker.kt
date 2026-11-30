package com.anees.alldownloader.work

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.anees.alldownloader.App
import com.anees.alldownloader.MainActivity
import com.anees.alldownloader.R
import com.anees.alldownloader.data.Engine
import com.anees.alldownloader.data.HistoryStore
import com.anees.alldownloader.data.Status
import com.anees.alldownloader.data.Storage
import com.anees.alldownloader.data.YtDlpRepository
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Converts a finished library file ("mp3") or shrinks a video ("720"/"480"/"360") with yt-dlp's bundled ffmpeg. */
class ConvertWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    private val recId = inputData.getString(DownloadWorker.KEY_REC_ID) ?: id.toString()
    private val notifId = recId.hashCode()
    private val inputTitle = inputData.getString(DownloadWorker.KEY_TITLE) ?: "Convert"
    private val title get() = HistoryStore.get(recId)?.title ?: inputTitle

    override suspend fun doWork(): Result {
        val rec = HistoryStore.get(recId)
        // Record gone (dismissed/cleared) or no longer wanted: never run invisibly.
        if (rec == null || !rec.status.isActive) return Result.success()
        val src = rec.convertSrc?.let { HistoryStore.get(it) }
        val mode = rec.convertMode
        val srcUri = src?.outUri
        if (src == null || mode == null || srcUri == null) return fail("The original file is missing.")
        val processId = id.toString()
        val dir = File(applicationContext.cacheDir, "dl/$recId").apply { deleteRecursively(); mkdirs() }
        var acquired = false
        return try {
            DownloadGate.acquire(rec.createdAt, recId); acquired = true
            if (!wanted()) return Result.success()
            HistoryStore.modify(recId) { it.copy(status = Status.RUNNING, error = null) }
            runCatching { setForeground(foregroundInfo("Converting…")) }
            setProgress(progressData("Converting…"))
            Engine.await()
            val out = withContext(Dispatchers.IO) {
                val input = copyInput(srcUri, src.outName, mode, dir)
                coroutineScope {
                    val killer = launch { try { awaitCancellation() } finally { YtDlpRepository.cancel(processId) } }
                    val onLine: (Float, Long, String) -> Unit = { _, _, _ -> if (gone()) YtDlpRepository.cancel(processId) }
                    try {
                        YoutubeDL.getInstance().execute(buildRequest(input, mode, dir), processId, onLine)
                    } catch (t: Throwable) {
                        val m = t.message.orEmpty()
                        // Some ffmpeg builds ship without libx264: retry with the built-in mpeg4 encoder.
                        if (t is YoutubeDL.CanceledException || mode == "mp3" ||
                            !(m.contains("libx264") || m.contains("Unknown encoder", true) || m.contains("Encoder not found", true))) throw t
                        dir.listFiles().orEmpty().filter { it.name.startsWith("out.") }.forEach { it.delete() }
                        YoutubeDL.getInstance().execute(buildRequest(input, mode, dir, simple = true), processId, onLine)
                    }
                    killer.cancel()
                }
                if (gone()) return@withContext null
                input.delete()
                val result = dir.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("out.") && it.extension !in setOf("part", "ytdl", "temp") }
                    .maxByOrNull { it.length() } ?: error("No output file produced")
                val suffix = if (mode == "mp3") "MP3" else "${mode}p"
                val base = (src.outName ?: src.title).substringBeforeLast('.')
                val name = "$base ($suffix).${result.extension}"
                setProgress(progressData("Saving…"))
                val saved = Storage.publish(applicationContext, result, name, rec.folder)
                Triple(name, saved, Storage.mimeOf(name))
            }
            if (out == null) return Result.success()
            val (name, saved, mime) = out
            HistoryStore.modify(recId) {
                it.copy(status = Status.DONE, finishedAt = System.currentTimeMillis(), error = null,
                    outUri = saved.first, outName = name, mime = mime, sizeBytes = saved.second)
            }
            notifyDone(true, name)
            Result.success(workDataOf(DownloadWorker.KEY_REC_ID to recId))
        } catch (t: Throwable) {
            if (gone()) return Result.success()
            if (isStopped) {
                if (stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP && HistoryStore.get(recId)?.status?.isActive == true) {
                    HistoryStore.modify(recId) { it.copy(status = Status.CANCELLED) }
                }
                val st = HistoryStore.get(recId)?.status
                if (st != Status.CANCELLED && st != Status.PAUSED) HistoryStore.modify(recId) { it.copy(status = Status.QUEUED) }
                return Result.failure()
            }
            android.util.Log.w("ConvertWorker", "convert failed: ${t.message}")
            fail(YtDlpRepository.errorLine(t).take(300))
        } finally {
            if (acquired) DownloadGate.release()
            dir.deleteRecursively()
        }
    }

    private fun fail(msg: String): Result {
        HistoryStore.modify(recId) { it.copy(status = Status.FAILED, error = msg, finishedAt = System.currentTimeMillis()) }
        notifyDone(false, msg)
        return Result.success(workDataOf(DownloadWorker.KEY_REC_ID to recId, DownloadWorker.KEY_ERROR to msg))
    }

    /** Copies the library file into cache so yt-dlp can read it as file://. */
    private fun copyInput(ref: String, outName: String?, mode: String, dir: File): File {
        var ext = (outName ?: "").substringAfterLast('.', "").lowercase().takeIf { it.length in 2..4 } ?: "mp4"
        // yt-dlp skips "--recode-video mp4" for files that already look like mp4; ffmpeg probes content, not the name.
        if (mode != "mp3" && ext in setOf("mp4", "m4v", "mov")) ext = "mkv"
        val f = File(dir, "in.$ext")
        val input = applicationContext.contentResolver.openInputStream(Uri.parse(ref)) ?: error("The original file is missing.")
        input.use { i -> f.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        return f
    }

    /** All yt-dlp/ffmpeg arguments live here; adjust if the engine's file-URL handling changes. */
    private fun buildRequest(input: File, mode: String, dir: File, simple: Boolean = false) = YoutubeDLRequest("file://" + input.absolutePath).apply {
        addOption("--enable-file-urls")
        addOption("--newline")
        addOption("--no-playlist")
        addOption("--no-mtime")
        addOption("-o", File(dir, "out.%(ext)s").absolutePath)
        if (mode == "mp3") {
            addOption("-x")
            addOption("--audio-format", "mp3")
            addOption("--audio-quality", "0")
        } else {
            addOption("--recode-video", "mp4")
            addOption("--postprocessor-args", if (simple) "VideoConvertor:-vf scale=-2:$mode -c:v mpeg4 -q:v 5 -c:a aac -b:a 128k"
                else "VideoConvertor:-vf scale=-2:$mode -c:v libx264 -crf 28 -preset veryfast -c:a aac -b:a 128k")
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Waiting in queue")

    private fun wanted() = HistoryStore.get(recId)?.status?.isActive == true
    private fun gone() = HistoryStore.get(recId).let { it == null || it.status == Status.CANCELLED }

    private fun contentIntent(tab: Int = 1): PendingIntent = PendingIntent.getActivity(
        applicationContext, tab,
        Intent(applicationContext, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, tab)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun foregroundInfo(status: String): ForegroundInfo {
        val n = NotificationCompat.Builder(applicationContext, App.CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_download_glyph)
            .setContentTitle(title)
            .setContentText(status)
            .setContentIntent(contentIntent())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(100, 0, true)
            .addAction(0, "Cancel", androidx.work.WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notifId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notifId, n)
    }

    private fun notifyDone(ok: Boolean, text: String) {
        val rec = HistoryStore.get(recId)
        val open = if (ok && rec?.outUri != null) runCatching {
            PendingIntent.getActivity(
                applicationContext, notifId, Storage.openIntent(applicationContext, rec.outUri, rec.mime),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull() else null
        val n = NotificationCompat.Builder(applicationContext, App.CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_download_glyph)
            .setContentTitle(if (ok) "Saved · $title" else "Failed · $title")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open ?: contentIntent(if (ok) 2 else 1))
            .setAutoCancel(true)
            .apply {
                if (!ok) addAction(0, "Retry", PendingIntent.getActivity(
                    applicationContext, notifId,
                    Intent(applicationContext, MainActivity::class.java).putExtra(MainActivity.EXTRA_RETRY, recId)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ))
            }
            .build()
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(notifId + 1, n) }
    }

    private fun progressData(status: String): Data = workDataOf(
        DownloadWorker.KEY_REC_ID to recId, DownloadWorker.KEY_PROGRESS to -1f, DownloadWorker.KEY_STATUS to status,
        DownloadWorker.KEY_SPEED to null, DownloadWorker.KEY_TOTAL to null,
    )
}

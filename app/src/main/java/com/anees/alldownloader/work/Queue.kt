package com.anees.alldownloader.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.anees.alldownloader.data.DownloadRecord
import com.anees.alldownloader.data.HistoryStore
import com.anees.alldownloader.data.Settings
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Turns records into WorkManager jobs. Shared by the UI and background workers. */
object Queue {
    const val TAG_REC = "rec:"
    private val FILE_RE = Regex("""\.(zip|apk|pdf|rar|7z|exe|dmg|iso|tar|gz|mp4|mkv|mp3|m4a|flac|jpg|png)(\?|$)""", RegexOption.IGNORE_CASE)

    /** One store write and one WorkManager transaction, so big playlists stay cheap. Pair.second = direct file. */
    fun enqueue(ctx: Context, recs: List<Pair<DownloadRecord, Boolean>>, infoJson: String? = null) {
        if (recs.isEmpty()) return
        HistoryStore.upsertAll(recs.map { it.first })
        WorkManager.getInstance(ctx).enqueue(recs.map { (r, d) -> request(r, d, infoJson) })
    }

    fun isDirect(url: String) = FILE_RE.containsMatchIn(url)

    fun quickRecord(url: String, quality: com.anees.alldownloader.data.Quality, at: Long): Pair<DownloadRecord, Boolean> {
        val host = runCatching { java.net.URI(url).host.removePrefix("www.").removePrefix("m.") }.getOrNull().orEmpty()
        return DownloadRecord(
            id = UUID.randomUUID().toString(), url = url, title = url, thumb = null,
            site = host.substringBeforeLast('.').replaceFirstChar { it.uppercase() }, uploader = null, durationSec = 0,
            quality = quality, status = com.anees.alldownloader.data.Status.QUEUED, createdAt = at,
        ) to isDirect(url)
    }

    /** New record + job that converts a finished library file ("mp3" or a height like "480"). */
    fun enqueueConvert(ctx: Context, src: DownloadRecord, mode: String) {
        val suffix = if (mode == "mp3") "MP3" else "${mode}p"
        val rec = DownloadRecord(
            id = UUID.randomUUID().toString(), url = src.url, title = "${src.title} ($suffix)", thumb = src.thumb,
            site = "Convert", uploader = src.uploader, durationSec = src.durationSec,
            quality = if (mode == "mp3") com.anees.alldownloader.data.Quality.MP3 else com.anees.alldownloader.data.Quality.BEST,
            status = com.anees.alldownloader.data.Status.QUEUED, createdAt = System.currentTimeMillis(),
            folder = src.folder, convertSrc = src.id, convertMode = mode,
        )
        enqueue(ctx, listOf(rec to false))
    }

    private fun request(rec: DownloadRecord, isDirect: Boolean, infoJson: String?): OneTimeWorkRequest {
        val net = if (Settings.current.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        if (rec.site == "Convert" && rec.convertSrc != null) return OneTimeWorkRequestBuilder<ConvertWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_REC_ID to rec.id, DownloadWorker.KEY_TITLE to rec.title))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(DownloadWorker.TAG)
            .addTag(TAG_REC + rec.id)
            .build()
        return OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(
                workDataOf(
                    DownloadWorker.KEY_REC_ID to rec.id,
                    DownloadWorker.KEY_URL to rec.url,
                    DownloadWorker.KEY_TITLE to rec.title,
                    DownloadWorker.KEY_QUALITY to rec.quality.name,
                    DownloadWorker.KEY_DIRECT to isDirect,
                    DownloadWorker.KEY_SECTION to rec.section,
                    DownloadWorker.KEY_INFO to infoJson,
                    DownloadWorker.KEY_FOLDER to rec.folder,
                    DownloadWorker.KEY_INDEX to (rec.index ?: -1),
                    DownloadWorker.KEY_CHAPTERS to rec.splitChapters,
                    DownloadWorker.KEY_FORMAT to rec.formatId,
                    DownloadWorker.KEY_SUBS to rec.subLangs,
                )
            )
            .setConstraints(Constraints(requiredNetworkType = net))
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(DownloadWorker.TAG)
            .addTag(TAG_REC + rec.id)
            .build()
    }
}

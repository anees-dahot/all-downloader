package com.anees.alldownloader.work

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.anees.alldownloader.App
import com.anees.alldownloader.MainActivity
import com.anees.alldownloader.R
import com.anees.alldownloader.data.DownloadRecord
import com.anees.alldownloader.data.Settings
import com.anees.alldownloader.data.Status
import com.anees.alldownloader.data.Storage
import com.anees.alldownloader.data.WatchStore
import com.anees.alldownloader.data.YtDlpRepository
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Checks watched channels/playlists for new uploads and queues them. */
class WatchWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        var anyFailed = false
        for (w in WatchStore.items.value.filter { it.enabled }) {
            val entries = runCatching { YtDlpRepository.fetchLatest(w.url, LIMIT) }
                .onFailure { anyFailed = true; android.util.Log.w("WatchWorker", "check failed for ${w.url}: ${it.message}") }
                .getOrNull() ?: continue
            val fresh = entries.filter { it.id !in w.seenIds }
            val folder = if (Settings.current.playlistFolders) Storage.folderName(w.title) else null
            if (fresh.isNotEmpty()) {
                val base = System.currentTimeMillis()
                // Oldest first so they land in upload order.
                Queue.enqueue(applicationContext, fresh.reversed().mapIndexed { i, e ->
                    DownloadRecord(
                        id = UUID.randomUUID().toString(), url = e.url, title = e.title, thumb = e.thumb,
                        site = "Watch", uploader = e.uploader, durationSec = e.durationSec, quality = w.quality,
                        status = Status.QUEUED, createdAt = base + i, folder = folder,
                    ) to false
                })
                notifyNew(w.id.hashCode(), fresh.size, w.title)
            }
            WatchStore.modify(w.id) { it.copy(seenIds = (it.seenIds + entries.map { e -> e.id }).toList().takeLast(1000).toSet(), lastCheck = System.currentTimeMillis()) }
        }
        return if (anyFailed && runAttemptCount < 2) Result.retry() else Result.success()
    }

    private fun notifyNew(notifId: Int, n: Int, title: String) {
        val open = PendingIntent.getActivity(
            applicationContext, 1,
            Intent(applicationContext, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, 1).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val note = NotificationCompat.Builder(applicationContext, App.CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_download_glyph)
            .setContentTitle("$n new from $title")
            .setContentText("Added to your downloads")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(notifId, note) }
    }

    companion object {
        const val UNIQUE = "watch"
        private const val LIMIT = 30

        private fun constraints() = Constraints(
            requiredNetworkType = if (Settings.current.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
        )

        /** Keeps one 12-hour check alive while anything is watched; removes it otherwise. */
        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (WatchStore.items.value.isEmpty()) { wm.cancelUniqueWork(UNIQUE); return }
            wm.enqueueUniquePeriodicWork(
                UNIQUE, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WatchWorker>(12, TimeUnit.HOURS).setConstraints(constraints()).build(),
            )
        }

        fun checkNow(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "$UNIQUE-now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WatchWorker>().setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build(),
            )
        }
    }
}

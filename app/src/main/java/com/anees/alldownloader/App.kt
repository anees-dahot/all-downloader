package com.anees.alldownloader

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.crossfade
import com.anees.alldownloader.data.Engine
import com.anees.alldownloader.data.HistoryStore
import com.anees.alldownloader.data.Settings

class App : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        Settings.init(this)
        HistoryStore.init(this)
        com.anees.alldownloader.data.WatchStore.init(this)
        com.anees.alldownloader.data.Cookies.init(this)
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_DOWNLOADS, "Active downloads", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        }
        com.anees.alldownloader.data.YtDlpRepository.init(cacheDir)
        Engine.start(this)
        sweepOrphans()
        com.anees.alldownloader.work.WatchWorker.schedule(this)
    }

    /** Cancel queued/running jobs whose record was removed or cancelled, so nothing downloads unseen. */
    private fun sweepOrphans() = Thread {
        runCatching {
            val wm = androidx.work.WorkManager.getInstance(this)
            wm.getWorkInfosByTag(com.anees.alldownloader.work.DownloadWorker.TAG).get()
                .filter { !it.state.isFinished }
                .forEach { w ->
                    val rec = w.tags.firstOrNull { it.startsWith("rec:") }?.removePrefix("rec:")
                    val r = rec?.let { HistoryStore.get(it) }
                    if (r == null || !r.status.isActive) wm.cancelWorkById(w.id)
                }
        }
    }.start()

    override fun newImageLoader(context: PlatformContext) =
        ImageLoader.Builder(context).crossfade(true).build()

    companion object {
        const val CHANNEL_DOWNLOADS = "downloads"
        const val CHANNEL_DONE = "done"
    }
}

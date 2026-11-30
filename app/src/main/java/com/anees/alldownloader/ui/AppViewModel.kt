package com.anees.alldownloader.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.anees.alldownloader.data.DownloadRecord
import com.anees.alldownloader.data.Engine
import com.anees.alldownloader.data.HistoryStore
import com.anees.alldownloader.data.Kind
import com.anees.alldownloader.data.MediaInfo
import com.anees.alldownloader.data.Quality
import com.anees.alldownloader.data.Settings
import com.anees.alldownloader.data.Status
import com.anees.alldownloader.data.Storage
import com.anees.alldownloader.data.WatchStore
import com.anees.alldownloader.data.Watched
import com.anees.alldownloader.work.WatchWorker
import com.anees.alldownloader.data.YtDlpRepository
import com.anees.alldownloader.update.AppUpdater
import com.anees.alldownloader.update.Release
import com.anees.alldownloader.work.DownloadWorker
import com.anees.alldownloader.work.Queue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

data class HomeState(
    val url: String = "",
    val loading: Boolean = false,
    val info: MediaInfo? = null,
    val error: String? = null,
    val quality: Quality = Settings.current.defaultQuality,
    /** Selected playlist entry ids. */
    val selected: Set<String> = emptySet(),
    /** More than one link pasted: offer to queue them all. */
    val batch: List<String> = emptyList(),
    /** Clip: download only [clipStart, clipEnd] seconds. */
    val clipOn: Boolean = false,
    val clipStart: Int = 0,
    val clipEnd: Int = 0,
    /** Same link already saved in the library (shown as a gentle heads-up, never a block). */
    val existing: DownloadRecord? = null,
    /** Advanced format selector ("137+140"); null = use [quality]. */
    val formatId: String? = null,
    val subLangs: Set<String> = emptySet(),
    val splitChapters: Boolean = false,
    /** Playlist entries already saved in the library. */
    val savedIds: Set<String> = emptySet(),
    val loadingMore: Boolean = false,
)

data class ActiveItem(
    val rec: DownloadRecord,
    val progress: Float,     // -1 = indeterminate
    val status: String,
    val speed: String?,
    val total: String?,
    val waitingForNetwork: Boolean,
)

enum class LibrarySort(val label: String) { NEWEST("Newest"), OLDEST("Oldest"), LARGEST("Largest"), NAME("Name") }
data class LibraryFilter(val query: String = "", val kind: Kind? = null, val sort: LibrarySort = LibrarySort.NEWEST)

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx get() = getApplication<Application>()
    private val wm = WorkManager.getInstance(app)
    private val _home = MutableStateFlow(HomeState())
    val home: StateFlow<HomeState> = _home.asStateFlow()
    private var fetchJob: Job? = null
    private var fetchingKey: String? = null

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages = _messages.asSharedFlow()

    val settings = Settings.state
    val engine = Engine.state
    val update = AppUpdater.state

    private val works = wm.getWorkInfosByTagFlow(DownloadWorker.TAG)

    /** Queued, running and failed jobs (failed stay until retried or dismissed). */
    val active: StateFlow<List<ActiveItem>> = combine(HistoryStore.items, works) { recs, infos ->
        val byRec = infos.associateBy { w -> w.tags.firstOrNull { it.startsWith(TAG_REC) }?.removePrefix(TAG_REC) }
        recs.filter { it.status != Status.DONE && it.status != Status.CANCELLED }.map { r ->
            val w = byRec[r.id]
            // Process may have died mid-download; trust WorkManager over our record.
            val st = when {
                // Just enqueued: WorkManager's flow hasn't caught up yet, so don't flash "Interrupted".
                r.status.isActive && w == null && System.currentTimeMillis() - maxOf(justStarted[r.id] ?: 0L, r.createdAt) < 30_000 -> r.status
                r.status.isActive && w == null -> Status.FAILED
                r.status.isActive && w!!.state == WorkInfo.State.FAILED -> Status.FAILED
                r.status.isActive && w!!.state == WorkInfo.State.CANCELLED -> Status.CANCELLED
                else -> r.status
            }
            val rec = if (st != r.status) r.copy(status = st, error = r.error ?: "Interrupted") else r
            val running = w?.state == WorkInfo.State.RUNNING
            ActiveItem(
                rec = rec,
                progress = if (running) w!!.progress.getFloat(DownloadWorker.KEY_PROGRESS, -1f) else -1f,
                status = when {
                    rec.status == Status.FAILED -> rec.error ?: "Failed"
                    rec.status == Status.PAUSED -> "Paused"
                    running -> w!!.progress.getString(DownloadWorker.KEY_STATUS) ?: "Starting…"
                    (w?.runAttemptCount ?: 0) > 0 -> rec.error?.substringBefore(" · ")?.let { "$it · retrying shortly" } ?: "Retrying shortly"
                    else -> "Waiting in queue"
                },
                speed = if (running) w!!.progress.getString(DownloadWorker.KEY_SPEED) else null,
                total = if (running) w!!.progress.getString(DownloadWorker.KEY_TOTAL) else null,
                waitingForNetwork = w?.state == WorkInfo.State.ENQUEUED && w.runAttemptCount == 0 && !running,
            )
        }.filter { it.rec.status != Status.CANCELLED }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val justStarted = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val _filter = MutableStateFlow(LibraryFilter())
    val filter = _filter.asStateFlow()
    private val _missing = MutableStateFlow<Set<String>>(emptySet())
    val missing = _missing.asStateFlow()

    val library: StateFlow<List<DownloadRecord>> = combine(HistoryStore.items, _filter) { recs, f ->
        recs.asSequence().filter { it.status == Status.DONE }
            .filter { f.kind == null || it.kind == f.kind }
            .filter { f.query.isBlank() || it.title.contains(f.query, true) || it.site.contains(f.query, true) || (it.outName?.contains(f.query, true) == true) || (it.uploader?.contains(f.query, true) == true) }
            .let { seq ->
                when (f.sort) {
                    LibrarySort.NEWEST -> seq.sortedByDescending { it.finishedAt }
                    LibrarySort.OLDEST -> seq.sortedBy { it.finishedAt }
                    LibrarySort.LARGEST -> seq.sortedByDescending { it.sizeBytes }
                    LibrarySort.NAME -> seq.sortedBy { it.title.lowercase() }
                }
            }
            .toList()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch { AppUpdater.takeIf { Settings.current.autoCheckApp }?.check(manual = false) }
        // Network rule is baked into each WorkRequest, so re-enqueue jobs that haven't started yet.
        viewModelScope.launch {
            Settings.state.map { it.wifiOnly }.distinctUntilChanged().drop(1).collect { requeueWaiting() }
        }
    }

    // ---------- Home ----------
    fun setUrl(url: String) = _home.update {
        val links = URL_RE.findAll(url).map { m -> m.value.trimEnd('.', ',', ')', ']') }.distinct().toList()
        it.copy(url = url, error = null, batch = if (links.size > 1) links else emptyList())
    }

    private var autoJob: Job? = null
    /** Typed/pasted into the field: read the link on its own once it looks complete. */
    fun onUrlTyped(url: String) {
        val prev = _home.value.url
        setUrl(url)
        autoJob?.cancel()
        val t = url.trim()
        if (t == prev.trim() || !URL_RE.matches(t) || _home.value.batch.isNotEmpty()) return
        // A big jump (paste) fetches at once; typing waits for a pause.
        val wait = if (t.length - prev.trim().length > 8) 0L else 900L
        autoJob = viewModelScope.launch { kotlinx.coroutines.delay(wait); if (_home.value.url.trim() == t && _home.value.info?.url != t) fetch() }
    }
    fun setClip(on: Boolean, start: Int, end: Int) = _home.update { it.copy(clipOn = on, clipStart = start, clipEnd = end) }
    fun setQuality(q: Quality) = _home.update { it.copy(quality = q, formatId = null) }
    fun setFormat(id: String?, subs: Set<String>) = _home.update { it.copy(formatId = id, subLangs = subs) }
    fun setSplit(on: Boolean) = _home.update { it.copy(splitChapters = on, clipOn = if (on) false else it.clipOn) }
    fun clearHome() { fetchJob?.cancel(); _home.value = HomeState() }

    /** Pull first URL out of shared or pasted text. */
    fun onShared(text: String, autoFetch: Boolean = true) {
        val all = URL_RE.findAll(text).map { it.value.trimEnd('.', ',', ')', ']') }.distinct().toList()
        if (all.size > 1) { setUrl(text.trim()); return }
        val url = URL_RE.find(text)?.value?.trimEnd('.', ',', ')', ']') ?: run {
            _home.update { it.copy(url = text.trim(), error = "No link found in that text") }; return
        }
        setUrl(url)
        if (autoFetch) fetch()
    }

    fun toggleEntry(id: String) = _home.update { it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id) }
    fun selectAll(all: Boolean) = _home.update { s -> s.copy(selected = if (all) s.info?.entries?.map { it.id }?.toSet().orEmpty() else emptySet()) }

    /** From a playlist link, grab only the video it points at (watch?v=…&list=…). */
    fun fetchSingle() {
        val u = _home.value.url
        if (!u.contains("v=")) return
        setUrl(u.replace(Regex("[?&](list|index|start_radio)=[^&]*"), "").let { if (!it.contains('?')) it.replaceFirst('&', '?') else it })
        fetch(allowPlaylist = false)
    }

    fun fetch(allowPlaylist: Boolean = true) {
        var url = _home.value.url.trim()
        // "youtube.com/watch?v=…" without a scheme is still clearly a link.
        if (!url.contains("://") && BARE_DOMAIN_RE.containsMatchIn(url) && !url.contains(' ')) {
            url = "https://$url"; _home.update { it.copy(url = url) }
        }
        if (!URL_RE.matches(url)) {
            _home.update { it.copy(error = "That doesn't look like a link. It should start with http:// or https://") }
            return
        }
        // Already reading this exact link (auto-fetch beat the button): don't restart it.
        if (fetchJob?.isActive == true && fetchingKey == "$allowPlaylist|$url") return
        fetchingKey = "$allowPlaylist|$url"
        fetchJob?.cancel()
        _home.update { it.copy(loading = true, error = null, info = null, formatId = null, subLangs = emptySet(), splitChapters = false) }
        fetchJob = viewModelScope.launch {
            runCatching { YtDlpRepository.fetchInfo(url, allowPlaylist) }
                .onSuccess { info ->
                    _home.update { s ->
                        val q = when {
                            s.quality.isAudio -> s.quality
                            s.quality.height == null -> Quality.BEST
                            info.heights.any { it == s.quality.height } -> s.quality
                            else -> Quality.BEST
                        }
                        val existing = if (info.isPlaylist) null else HistoryStore.items.value
                            .firstOrNull { it.status == Status.DONE && (it.url == info.url || it.url == url) }
                        val saved = if (info.isPlaylist && !info.isSearch) savedEntryIds(info) else emptySet()
                        s.copy(loading = false, info = info, quality = q, existing = existing, savedIds = saved,
                            selected = if (info.isSearch) emptySet() else info.entries.map { it.id }.filter { it !in saved }.toSet(),
                            clipOn = false, clipStart = 0, clipEnd = info.durationSec)
                    }
                }
                .onFailure { t ->
                    if (t is kotlinx.coroutines.CancellationException) return@onFailure
                    _home.update { it.copy(loading = false, error = YtDlpRepository.errorLine(t)) }
                }
        }
    }

    /** Watch / stop watching the channel or playlist on screen. */
    fun toggleWatch() {
        val s = _home.value
        val info = s.info?.takeIf { it.isPlaylist && !it.isSearch } ?: return
        val existing = WatchStore.items.value.firstOrNull { it.url == info.url }
        if (existing != null) {
            WatchStore.remove(existing.id)
            _messages.tryEmit("Stopped watching")
        } else {
            WatchStore.add(Watched(
                id = UUID.randomUUID().toString(), url = info.url, title = info.title, thumb = info.thumbnail,
                quality = s.quality, seenIds = info.entries.map { it.id }.toSet(), lastCheck = System.currentTimeMillis(),
            ))
            _messages.tryEmit("Watching for new uploads")
        }
        WatchWorker.schedule(ctx)
    }

    fun unwatch(id: String) { WatchStore.remove(id); WatchWorker.schedule(ctx) }
    fun checkWatchNow() { WatchWorker.checkNow(ctx); _messages.tryEmit("Checking now") }
    val watched = WatchStore.items

    /** Text that isn't a link: search YouTube and show the results like a playlist. */
    fun search(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
        if (fetchJob?.isActive == true && fetchingKey == "search|$query") return
        fetchingKey = "search|$query"
        fetchJob?.cancel()
        _home.update { it.copy(loading = true, error = null, info = null, formatId = null, subLangs = emptySet(), splitChapters = false) }
        fetchJob = viewModelScope.launch {
            runCatching { YtDlpRepository.search(query) }
                .onSuccess { info ->
                    _home.update { it.copy(loading = false, info = info, existing = null, savedIds = emptySet(), selected = emptySet(), clipOn = false) }
                }
                .onFailure { t ->
                    if (t is kotlinx.coroutines.CancellationException) return@onFailure
                    _home.update { it.copy(loading = false, error = YtDlpRepository.errorLine(t)) }
                }
        }
    }

    /** Re-run the current search with more results, keeping what's already ticked. */
    fun searchMore() {
        val info = _home.value.info?.takeIf { it.isSearch } ?: return
        if (_home.value.loadingMore) return
        val query = info.url.substringAfter(':')
        _home.update { it.copy(loadingMore = true) }
        fetchJob = viewModelScope.launch {
            runCatching { YtDlpRepository.search(query, 60) }
                .onSuccess { r -> _home.update { s -> if (s.info?.isSearch == true) s.copy(loadingMore = false, info = r, selected = s.selected.filter { id -> r.entries.any { it.id == id } }.toSet()) else s } }
                .onFailure { t ->
                    if (t is kotlinx.coroutines.CancellationException) return@onFailure
                    _home.update { it.copy(loadingMore = false, error = YtDlpRepository.errorLine(t)) }
                }
        }
    }

    private fun savedEntryIds(info: MediaInfo): Set<String> {
        val done = HistoryStore.items.value.filter { it.status == Status.DONE }
        val urls = done.map { it.url }.toSet()
        val ytIds = done.mapNotNull { YT_ID_RE.find(it.url)?.groupValues?.get(1) }.toSet()
        return info.entries.filter { it.url in urls || it.id in ytIds }.map { it.id }.toSet()
    }

    fun enqueue() {
        val s = _home.value
        val info = s.info ?: return
        val quality = if (info.isDirect) Quality.BEST else s.quality
        if (info.isPlaylist) {
            val picks = info.entries.filter { it.id in s.selected }
            if (picks.isEmpty()) { _messages.tryEmit("Pick at least one item"); return }
            val base = System.currentTimeMillis()
            val folder = if (Settings.current.playlistFolders && !info.isSearch) Storage.folderName(info.title) else null
            startAll(picks.mapIndexed { i, e ->
                DownloadRecord(
                    id = UUID.randomUUID().toString(), url = e.url, title = e.title, thumb = e.thumb,
                    site = info.site.removeSuffix("Tab").removeSuffix("Playlist").ifEmpty { "Playlist" }, uploader = e.uploader ?: info.uploader,
                    durationSec = e.durationSec, quality = quality, status = Status.QUEUED, createdAt = base + i,
                    folder = folder, index = if (folder != null) info.entries.indexOfFirst { it.id == e.id } + 1 else null,
                ) to false
            })
            _home.value = HomeState()
            _messages.tryEmit("${picks.size} items added · ${Settings.current.parallel} at a time")
            return
        }
        val split = s.splitChapters && info.chapters.size >= 2 && !info.isDirect
        val section = if (!split && s.clipOn && !info.isDirect && s.clipEnd > s.clipStart &&
            (s.clipStart > 0 || s.clipEnd < info.durationSec)) "${s.clipStart}-${s.clipEnd}" else null
        val rec = DownloadRecord(
            id = UUID.randomUUID().toString(), url = info.url, title = info.title, thumb = info.thumbnail,
            site = info.site, uploader = info.uploader,
            durationSec = if (section != null) s.clipEnd - s.clipStart else info.durationSec, quality = quality,
            status = Status.QUEUED, createdAt = System.currentTimeMillis(), section = section,
            splitChapters = split,
            formatId = if (info.isDirect) null else s.formatId,
            subLangs = if (info.isDirect || s.subLangs.isEmpty()) null else s.subLangs.sorted().joinToString(","),
        )
        start(rec, info.isDirect, info.infoJson?.absolutePath)
        _home.value = HomeState()
        _messages.tryEmit("Added to downloads")
    }

    /** Queue every pasted link with the default quality; titles fill in when each finishes. */
    fun enqueueBatch() {
        val links = _home.value.batch.ifEmpty { return }
        val base = System.currentTimeMillis()
        startAll(links.mapIndexed { i, u -> quickRecord(u, Settings.current.defaultQuality, base + i) })
        _home.value = HomeState()
        _messages.tryEmit("${links.size} links added")
    }

    /** Start without reading info first (share → instant, batch). */
    fun quickStart(url: String, quality: Quality, at: Long = System.currentTimeMillis()) {
        val (rec, direct) = quickRecord(url, quality, at)
        start(rec, direct)
    }

    private fun quickRecord(url: String, quality: Quality, at: Long) = Queue.quickRecord(url, quality, at)

    private fun start(rec: DownloadRecord, isDirect: Boolean, infoJson: String? = null) {
        justStarted[rec.id] = System.currentTimeMillis()
        Queue.enqueue(ctx, listOf(rec to isDirect), infoJson)
    }

    /** Big playlists: one store write and one WorkManager transaction instead of hundreds. */
    private fun startAll(items: List<Pair<DownloadRecord, Boolean>>) {
        if (items.isEmpty()) return
        val now = System.currentTimeMillis()
        items.forEach { justStarted[it.first.id] = now }
        Queue.enqueue(ctx, items)
    }

    private suspend fun requeueWaiting() {
        HistoryStore.items.value.filter { it.status == Status.QUEUED }.forEach { r ->
            val infos = wm.getWorkInfosByTagFlow(TAG_REC + r.id).first()
            if (infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }) {
                wm.cancelAllWorkByTag(TAG_REC + r.id)
                start(r, isDirectRec(r))
            }
        }
    }

    // ---------- Downloads ----------
    fun cancel(rec: DownloadRecord) {
        wm.cancelAllWorkByTag(TAG_REC + rec.id)
        // Removing the record is enough: the worker treats a missing record as cancelled.
        HistoryStore.remove(listOf(rec.id))
        // Paused or not-yet-started jobs have no worker left to clean their partial files.
        dropPartials(rec.id)
    }

    private fun dropPartials(id: String) = viewModelScope.launch(Dispatchers.IO) {
        java.io.File(ctx.cacheDir, "dl/$id").deleteRecursively()
    }

    fun pause(rec: DownloadRecord) {
        HistoryStore.modify(rec.id) { it.copy(status = Status.PAUSED) }
        wm.cancelAllWorkByTag(TAG_REC + rec.id)
    }

    /** Same record id → same temp dir → yt-dlp --continue picks up the partial file. */
    fun resume(rec: DownloadRecord) {
        wm.cancelAllWorkByTag(TAG_REC + rec.id)
        start(rec.copy(status = Status.QUEUED, error = null), isDirectRec(rec))
    }

    fun pauseAll() {
        val recs = active.value.filter { it.rec.status.isActive }.map { it.rec }
        HistoryStore.modifyAll(recs.map { it.id }) { it.copy(status = Status.PAUSED) }
        recs.forEach { wm.cancelAllWorkByTag(TAG_REC + it.id) }
    }
    fun resumeAll() = startAll(active.value.filter { it.rec.status == Status.PAUSED }
        .map { it.rec.copy(status = Status.QUEUED, error = null) to isDirectRec(it.rec) })

    private fun isDirectRec(rec: DownloadRecord) = rec.site.equals("Generic", true) || Queue.isDirect(rec.url)

    fun retry(rec: DownloadRecord) {
        wm.cancelAllWorkByTag(TAG_REC + rec.id)
        start(rec.copy(status = Status.QUEUED, error = null, createdAt = System.currentTimeMillis()), isDirectRec(rec))
    }

    fun retryById(id: String) {
        val rec = HistoryStore.get(id) ?: return
        if (rec.status == Status.FAILED) retry(rec)
    }

    /** Removing a record always stops its job too, or it would keep downloading unseen. */
    fun dismiss(rec: DownloadRecord) = dismissMany(listOf(rec))

    private fun dismissMany(recs: List<DownloadRecord>) {
        if (recs.isEmpty()) return
        recs.forEach { wm.cancelAllWorkByTag(TAG_REC + it.id) }
        HistoryStore.remove(recs.map { it.id })
        recs.forEach { dropPartials(it.id) }
    }

    fun clearFailed() = dismissMany(active.value.filter { it.rec.status == Status.FAILED }.map { it.rec })

    /** Stop everything in the queue: running, waiting and paused. */
    fun cancelAll() {
        val recs = HistoryStore.items.value.filter { it.status.isActive || it.status == Status.PAUSED }
        HistoryStore.remove(recs.map { it.id })
        wm.cancelAllWorkByTag(DownloadWorker.TAG)
        recs.forEach { dropPartials(it.id) }
        _messages.tryEmit("Cancelled ${recs.size} ${if (recs.size == 1) "download" else "downloads"}")
    }

    fun redownload(rec: DownloadRecord) {
        start(rec.copy(id = UUID.randomUUID().toString(), status = Status.QUEUED, createdAt = System.currentTimeMillis(),
            outUri = null, outName = null, mime = null, sizeBytes = 0, finishedAt = 0, error = null), isDirectRec(rec))
        _messages.tryEmit("Downloading again")
    }

    // ---------- Library ----------
    fun convert(rec: DownloadRecord, mode: String) {
        Queue.enqueueConvert(ctx, rec, mode)
        _messages.tryEmit(if (mode == "mp3") "Converting to MP3" else "Compressing to ${mode}p")
    }
    fun setQuery(q: String) = _filter.update { it.copy(query = q) }
    fun setKind(k: Kind?) = _filter.update { it.copy(kind = k) }

    fun refreshMissing() = viewModelScope.launch(Dispatchers.IO) {
        _missing.value = HistoryStore.items.value.filter { it.status == Status.DONE && it.outUri != null }
            .filterNot { Storage.exists(ctx, it.outUri!!) }.map { it.id }.toSet()
    }

    /** Drop library entries whose file was deleted outside the app. */
    fun removeMissing() {
        val ids = _missing.value
        if (ids.isEmpty()) return
        HistoryStore.remove(ids)
        _missing.value = emptySet()
        _messages.tryEmit("Removed ${ids.size} missing ${if (ids.size == 1) "file" else "files"}")
    }

    fun openSource(rec: DownloadRecord) {
        runCatching {
            ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(rec.url))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { _messages.tryEmit("No browser to open the link") }
    }

    fun open(rec: DownloadRecord) {
        val ref = rec.outUri ?: return
        if (rec.id in _missing.value) { _messages.tryEmit("File was moved or deleted"); return }
        try { ctx.startActivity(Storage.openIntent(ctx, ref, rec.mime)) }
        catch (_: ActivityNotFoundException) { _messages.tryEmit("No app installed that can open this file") }
        catch (_: Exception) { _messages.tryEmit("Couldn't open file") }
    }

    fun shareMany(recs: List<DownloadRecord>) {
        if (recs.size == 1) return share(recs[0])
        val uris = recs.mapNotNull { r -> r.outUri?.let { runCatching { Storage.shareable(ctx, it) }.getOrNull() } }
        if (uris.isEmpty()) return
        val i = android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(uris))
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { ctx.startActivity(android.content.Intent.createChooser(i, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { _messages.tryEmit("Couldn't share files") }
    }

    fun share(rec: DownloadRecord) {
        val ref = rec.outUri ?: return
        runCatching { ctx.startActivity(Storage.shareIntent(ctx, ref, rec.mime)) }
            .onFailure { _messages.tryEmit("Couldn't share file") }
    }

    fun removeFromLibrary(rec: DownloadRecord, deleteFile: Boolean) = removeMany(listOf(rec), deleteFile)

    fun removeMany(recs: List<DownloadRecord>, deleteFile: Boolean) = viewModelScope.launch {
        if (deleteFile) withContext(Dispatchers.IO) { recs.forEach { r -> r.outUri?.let { Storage.delete(ctx, it) } } }
        HistoryStore.remove(recs.map { it.id })
        val n = if (recs.size == 1) "" else "${recs.size} "
        _messages.tryEmit(if (deleteFile) "${n}File${if (recs.size == 1) "" else "s"} deleted" else "Removed from library")
    }

    fun setSort(s: LibrarySort) = _filter.update { it.copy(sort = s) }

    // ---------- Clipboard ----------
    private val _clipOffer = MutableStateFlow<String?>(null)
    val clipOffer = _clipOffer.asStateFlow()

    fun onClipboard(text: String?) {
        if (!Settings.current.clipboardDetect || text == null) return
        val url = URL_RE.find(text)?.value?.trimEnd('.', ',', ')', ']') ?: return
        if (url == Settings.lastClipOffered || url == _home.value.url.trim()) return
        _clipOffer.value = url
    }
    fun dismissClip() { Settings.lastClipOffered = _clipOffer.value; _clipOffer.value = null }
    fun useClip() { val u = _clipOffer.value ?: return; dismissClip(); onShared(u) }

    // ---------- Settings / engine / updates ----------
    fun updateEngine() = viewModelScope.launch {
        // Engine.update() rethrows the init failure when the engine never started.
        _messages.emit(runCatching { Engine.update() }.getOrElse { "Engine isn't running: ${it.message ?: "init failed"}. Restart the app." })
    }

    /** Partial files left by paused or abandoned downloads. */
    fun cacheBytes(): Long = java.io.File(ctx.cacheDir, "dl").walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    fun clearCache() = viewModelScope.launch(Dispatchers.IO) {
        val keep = HistoryStore.items.value.filter { it.status.isActive || it.status == Status.PAUSED }.map { it.id }.toSet()
        java.io.File(ctx.cacheDir, "dl").listFiles().orEmpty().filter { it.name !in keep }.forEach { it.deleteRecursively() }
        java.io.File(ctx.cacheDir, "update").deleteRecursively()
        _messages.emit("Cache cleared")
    }
    fun checkAppUpdate() = viewModelScope.launch { AppUpdater.check(manual = true) }
    fun downloadUpdate(rel: Release) {
        AppUpdater.downloadJob?.cancel()
        AppUpdater.downloadJob = viewModelScope.launch { AppUpdater.download(ctx, rel) }
    }
    fun cancelUpdateDownload() { AppUpdater.downloadJob?.cancel() }
    fun install(file: java.io.File) {
        if (!AppUpdater.install(ctx, file)) _messages.tryEmit("Allow installs from All Downloader, then tap Install again")
    }
    fun skipUpdate(rel: Release) = AppUpdater.skip(rel)
    fun dismissUpdate() = AppUpdater.dismiss()

    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val TAG_REC = Queue.TAG_REC
        val URL_RE = Regex("""https?://[^\s]+""")
        private val YT_ID_RE = Regex("""(?:[?&]v=|youtu\.be/|/shorts/)([\w-]{11})""")
        private val BARE_DOMAIN_RE = Regex("""^[\w-]+(\.[\w-]+)+(/|$)""")
        /** A link or bare domain; anything else typed in the field is a search. */
        fun isUrlLike(t: String): Boolean {
            val u = t.trim()
            return URL_RE.containsMatchIn(u) || (BARE_DOMAIN_RE.containsMatchIn(u) && !u.contains(' '))
        }
    }
}

package com.anees.alldownloader.data

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

object YtDlpRepository {

    private val IMAGE_RE = Regex("""\.(jpe?g|png|webp|gif|avif)(\?|$)""", RegexOption.IGNORE_CASE)
    private val PLAYLIST_HINT = Regex("""[?&]list=|/playlist|/sets/|/album/|/@[^/]+/?(videos|shorts|streams)?/?$|/channel/|/c/""", RegexOption.IGNORE_CASE)

    /** Info dir: extraction results saved so the download can skip a second extraction. */
    private var infoDir: File? = null
    fun init(cacheDir: File) {
        infoDir = File(cacheDir, "info").apply {
            mkdirs()
            File(cacheDir, "ck").deleteRecursively()
            // Media URLs inside expire within hours; old ones are useless.
            listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > INFO_TTL_MS }?.forEach { it.delete() }
        }
    }

    private data class Cached(val at: Long, val info: MediaInfo)
    private val cache = object : LinkedHashMap<String, Cached>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Cached>) = size > 24
    }

    suspend fun fetchInfo(url: String, allowPlaylist: Boolean = true): MediaInfo = withContext(Dispatchers.IO) {
        val key = "$allowPlaylist|$url"
        synchronized(cache) { cache[key] }?.takeIf { System.currentTimeMillis() - it.at < CACHE_TTL_MS && (it.info.infoJson?.exists() != false) }
            ?.let { return@withContext it.info }
        Engine.await()
        val info = extract(url, allowPlaylist)
        synchronized(cache) { cache[key] = Cached(System.currentTimeMillis(), info) }
        info
    }

    private fun extract(url: String, allowPlaylist: Boolean): MediaInfo {
        if (allowPlaylist && PLAYLIST_HINT.containsMatchIn(url)) {
            runCatching { fetchPlaylist(url) }.getOrNull()?.let { return it }
        }
        // One -J call; raw JSON is kept so the download can --load-info-json instead of re-extracting.
        val raw = withBotFallback { fallback ->
            YoutubeDL.getInstance().execute(YoutubeDLRequest(url).apply {
                addOption("-J"); addOption("--no-playlist"); addOption("--no-warnings")
                addOption("--socket-timeout", "15")
                if (fallback) addOption("--extractor-args", FALLBACK_ARGS)
                withCookies()
            }).out
        }
        val o = org.json.JSONObject(raw)
        val fa = o.optJSONArray("formats")
        val formats = (0 until (fa?.length() ?: 0)).mapNotNull { fa!!.optJSONObject(it) }
        fun JSONObject.s(k: String) = if (isNull(k)) null else optString(k).ifEmpty { null }
        fun JSONObject.h() = optInt("height", 0)
        fun hasAudio(f: JSONObject) = f.s("acodec").let { it != null && it != "none" }
        fun size(f: JSONObject) = f.optLong("filesize", 0).takeIf { it > 0 } ?: f.optDouble("filesize_approx", 0.0).toLong().takeIf { it > 0 }
        val heights = formats.map { it.h() }.filter { it > 0 }.distinct().sortedDescending()
        val bestAudio = formats.filter { it.s("vcodec") == "none" && hasAudio(it) }.mapNotNull(::size).maxOrNull()
        val sizeByHeight = heights.mapNotNull { h ->
            formats.filter { it.h() == h }.mapNotNull(::size).maxOrNull()?.let { v ->
                val muxed = formats.any { it.h() == h && hasAudio(it) }
                h to if (muxed) v else v + (bestAudio ?: 0)
            }
        }.toMap()

        val chapters = o.optJSONArray("chapters")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val c = a.optJSONObject(i) ?: return@mapNotNull null
                val st = c.optDouble("start_time", 0.0); val en = c.optDouble("end_time", 0.0)
                if (en <= st) null else Chapter(c.s("title") ?: "Chapter ${i + 1}", st, en)
            }
        }.orEmpty()
        val options = formats.filter { f ->
            f.s("format_id") != null && f.s("ext") != "mhtml" && f.s("format_note")?.contains("storyboard", true) != true
        }.map { f ->
            FormatOption(
                id = f.s("format_id")!!, ext = f.s("ext") ?: "", height = f.h(), fps = f.optDouble("fps", 0.0).toInt(),
                vcodec = f.s("vcodec"), acodec = f.s("acodec"), sizeBytes = size(f), abr = f.optDouble("abr", 0.0).toInt(),
                language = f.s("language"), note = f.s("format_note"),
            )
        }
        val subLangs = o.optJSONObject("subtitles")?.keys()?.asSequence()?.filter { it != "live_chat" }?.sorted()?.toList().orEmpty()

        val extractor = o.s("extractor_key") ?: o.s("extractor") ?: "Generic"
        val jsonFile = infoDir?.let { d -> runCatching { File(d, "${java.util.UUID.randomUUID()}.json").apply { writeText(raw) } }.getOrNull() }
        return MediaInfo(
            url = url,
            title = o.s("title") ?: o.s("fulltitle") ?: url.substringAfterLast('/'),
            // Direct image links have no thumbnail of their own; the image is its own preview.
            thumbnail = o.s("thumbnail") ?: url.takeIf { IMAGE_RE.containsMatchIn(it) },
            uploader = o.s("uploader") ?: o.s("channel"),
            durationSec = o.optDouble("duration", 0.0).toInt(),
            site = extractor,
            heights = heights,
            sizeByHeight = sizeByHeight,
            audioSize = bestAudio,
            isDirect = extractor.equals("Generic", ignoreCase = true),
            infoJson = jsonFile,
            chapters = chapters,
            formats = options,
            subtitleLangs = subLangs,
        )
    }

    /** In-app search: a flat YouTube search shown like a playlist. */
    suspend fun search(q: String, count: Int = 25): MediaInfo = withContext(Dispatchers.IO) {
        Engine.await()
        val r = fetchPlaylist("ytsearch$count:$q") ?: error("No results for “$q”")
        r.copy(title = "Results for “$q”", isSearch = true, url = "ytsearch$count:$q")
    }

    /** Newest [limit] entries of a playlist/channel, for new-upload checks. */
    suspend fun fetchLatest(url: String, limit: Int): List<PlaylistEntry> = withContext(Dispatchers.IO) {
        Engine.await()
        // Channels list newest first; playlists append new items at the end. Return newest first either way.
        if (CHANNEL_RE.containsMatchIn(url)) fetchPlaylist(url, limit)?.entries.orEmpty()
        else fetchPlaylist(url, -limit)?.entries.orEmpty().reversed()
    }

    private val CHANNEL_RE = Regex("""youtube\.com/(@[^/?#]+|channel/[^/?#]+|c/[^/?#]+|user/[^/?#]+)""", RegexOption.IGNORE_CASE)
    private val CHANNEL_ROOT_RE = Regex("""^(https?://(?:www\.|m\.)?youtube\.com/(?:@[^/?#]+|channel/[^/?#]+|c/[^/?#]+|user/[^/?#]+))/?(?:[?#].*)?$""", RegexOption.IGNORE_CASE)

    /** Flat listing: fast, one request, no per-video extraction. */
    private fun fetchPlaylist(link: String, limit: Int? = null): MediaInfo? {
        // A bare channel link lists its tabs (Videos, Shorts, Live), not videos: go to Videos.
        val url = CHANNEL_ROOT_RE.find(link)?.let { "${it.groupValues[1]}/videos" } ?: link
        val req = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist"); addOption("--yes-playlist"); addOption("-J")
            addOption("--no-warnings"); addOption("--socket-timeout", "15")
            when {
                limit == null -> {}
                limit > 0 -> addOption("--playlist-end", limit.toString())
                else -> addOption("--playlist-items=$limit:")
            }
            withCookies()
        }
        val o = org.json.JSONObject(YoutubeDL.getInstance().execute(req).out)
        if (o.optString("_type") != "playlist") return null
        val arr = o.optJSONArray("entries") ?: return null
        val entries = (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = e.optString("id").ifEmpty { return@mapNotNull null }
            val link = e.optString("url").takeIf { it.startsWith("http") }
                ?: e.optString("webpage_url").takeIf { it.startsWith("http") }
                ?: if (e.optString("ie_key").equals("Youtube", true)) "https://www.youtube.com/watch?v=$id" else return@mapNotNull null
            val thumbs = e.optJSONArray("thumbnails")
            val thumb = thumbs?.let { t -> (t.length() - 1 downTo 0).firstNotNullOfOrNull { t.optJSONObject(it)?.optString("url")?.ifEmpty { null } } }
                ?: e.optString("thumbnail").ifEmpty { null }
            val title = e.optString("title").ifEmpty { id }
            if (title == "[Private video]" || title == "[Deleted video]") return@mapNotNull null
            PlaylistEntry(id, link, title, e.optDouble("duration", 0.0).toInt(), thumb, e.optString("uploader").ifEmpty { e.optString("channel").ifEmpty { null } })
        }
        if (entries.isEmpty()) return null
        return MediaInfo(
            url = url,
            title = o.optString("title").ifEmpty { "Playlist" },
            thumbnail = entries.firstNotNullOfOrNull { it.thumb },
            uploader = o.optString("uploader").ifEmpty { o.optString("channel").ifEmpty { null } },
            durationSec = entries.sumOf { it.durationSec },
            site = o.optString("extractor_key").ifEmpty { "Playlist" },
            heights = emptyList(), sizeByHeight = emptyMap(), audioSize = null, isDirect = false,
            entries = entries,
        )
    }

    /** Blocking. Call from IO thread. */
    fun download(
        url: String,
        quality: Quality,
        isDirect: Boolean,
        outDir: File,
        processId: String,
        section: String? = null,
        infoJson: File? = null,
        splitChapters: Boolean = false,
        formatId: String? = null,
        subLangs: String? = null,
        onProgress: (percent: Float, etaSec: Long, line: String) -> Unit,
    ) {
        val s = Settings.current
        val info = infoJson?.takeIf { it.exists() && System.currentTimeMillis() - it.lastModified() < INFO_TTL_MS }
        if (info != null) {
            // Reuse the extraction done for the preview: starts instantly instead of re-reading the page.
            try {
                runDownload(url, quality, isDirect, outDir, processId, s, false, section, onProgress, info, splitChapters, formatId, subLangs)
                return
            } catch (t: Throwable) {
                if (t is YoutubeDL.CanceledException || t is InterruptedException) throw t
                android.util.Log.i("YtDlp", "info-json download failed, re-extracting: ${t.message?.take(200)}")
            } finally { info.delete() }
        }
        withBotFallback { fallback -> runDownload(url, quality, isDirect, outDir, processId, s, fallback, section, onProgress, null, splitChapters, formatId, subLangs) }
    }

    private fun runDownload(
        url: String, quality: Quality, isDirect: Boolean, outDir: File, processId: String,
        s: AppSettings, fallback: Boolean, section: String?, onProgress: (Float, Long, String) -> Unit,
        info: File? = null, splitChapters: Boolean = false, formatId: String? = null, subLangs: String? = null,
    ) {
        val req = (if (info != null) YoutubeDLRequest(emptyList()) else YoutubeDLRequest(url)).apply {
            if (info != null) addOption("--load-info-json", info.absolutePath)
            if (section != null && !isDirect) addOption("--download-sections", "*$section")
            if (fallback) addOption("--extractor-args", FALLBACK_ARGS)
            addOption("--no-playlist")
            addOption("--no-mtime")
            withCookies(outDir)
            addOption("--newline")
            addOption("--continue")
            // Network hiccups shouldn't kill a long download.
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            addOption("--retry-sleep", "fragment:exp=1:20")
            addOption("--socket-timeout", "20")
            if (s.speedBoost > 1) {
                // Speed booster: fetch DASH/HLS fragments in parallel, and chunk plain HTTP
                // streams so sites that throttle long single requests stay fast.
                addOption("-N", s.speedBoost.toString())
                if (!isDirect) addOption("--http-chunk-size", "10M")
            }
            addOption("-o", File(outDir, "${s.nameTemplate.pattern} [%(id)s].%(ext)s").absolutePath)
            if (splitChapters && !isDirect) {
                addOption("--split-chapters")
                addOption("-o", "chapter:" + File(outDir, "chapters/%(section_number)02d - %(section_title).80B.%(ext)s").absolutePath)
            }
            if (s.embedMetadata) addOption("--embed-metadata")
            if (quality.isAudio) {
                // A track picked in Advanced (e.g. another language) wins over "best audio".
                addOption("-f", formatId?.substringAfter('+') ?: "ba/b")
                addOption("-x")
                addOption("--audio-format", quality.audio!!)
                addOption("--audio-quality", "0")
                if (s.embedThumbnail) addOption("--embed-thumbnail")
            } else {
                if (formatId != null) {
                    addOption("-f", formatId)
                    addOption("--merge-output-format", "mp4/mkv")
                } else {
                    addOption("-f", "bv*+ba/b")
                    val sort = buildString {
                        quality.height?.let { append("res:$it,") }
                        append("ext:mp4:m4a")
                    }
                    addOption("-S", sort)
                    addOption("--merge-output-format", "mp4")
                }
                if (s.embedThumbnail) addOption("--embed-thumbnail")
                if (!subLangs.isNullOrBlank()) {
                    addOption("--write-subs"); addOption("--embed-subs")
                    addOption("--sub-langs", subLangs)
                } else if (s.subtitles) {
                    addOption("--write-subs"); addOption("--embed-subs")
                    addOption("--sub-langs", "en.*,${java.util.Locale.getDefault().language}.*")
                }
            }
            if (s.sponsorBlock && !isDirect) addOption("--sponsorblock-remove", "sponsor,selfpromo,interaction")
            if (isDirect && s.aria2) {
                addOption("--downloader", "aria2c")
                val n = s.speedBoost.coerceIn(1, 16)
                addOption("--external-downloader-args", "aria2c:-x $n -s $n -k 1M --file-allocation=none")
            }
        }
        YoutubeDL.getInstance().execute(req, processId) { progress, eta, line ->
            onProgress(progress, eta, line)
        }
    }

    private const val CACHE_TTL_MS = 20 * 60_000L
    private const val INFO_TTL_MS = 60 * 60_000L

    /** YouTube sometimes bot-checks the default web client; the VR client usually still works. */
    private const val FALLBACK_ARGS = "youtube:player_client=android_vr,tv_simply"

    private inline fun <T> withBotFallback(block: (fallback: Boolean) -> T): T = try {
        block(false)
    } catch (t: Throwable) {
        val m = t.message.orEmpty()
        if (t is YoutubeDL.CanceledException || !(m.contains("Sign in to confirm", true) || m.contains("not a bot", true))) throw t
        block(true)
    }

    /**
     * yt-dlp rewrites the cookie file when it exits; parallel runs sharing one file can corrupt it.
     * Each run gets its own copy (in [dir], or a temp file that's cleaned up on next start).
     */
    private fun YoutubeDLRequest.withCookies(dir: File? = null) {
        val src = Cookies.fileForYtDlp() ?: return
        val d = dir ?: infoDir?.let { File(it.parentFile, "ck").apply { mkdirs() } } ?: return run { addOption("--cookies", src.absolutePath) }
        val copy = runCatching { File(d, if (dir != null) "cookies.txt" else "${java.util.UUID.randomUUID()}.txt").also { src.copyTo(it, overwrite = true) } }.getOrNull()
        addOption("--cookies", (copy ?: src).absolutePath)
    }

    fun cancel(processId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }

    /** yt-dlp errors are multi-line; keep the most useful line. */
    fun errorLine(t: Throwable): String {
        val lines = t.message.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val raw = lines.lastOrNull { it.startsWith("ERROR") }?.removePrefix("ERROR:")?.trim()
            ?: lines.lastOrNull() ?: t.javaClass.simpleName
        return friendly(raw)
    }

    /** Errors where trying again won't help. */
    fun isPermanent(msg: String) = listOf("isn't supported", "private", "404", "sign-in", "No output file", "copyright", "removed", "unavailable",
        "quality isn't offered", "age-restricted", "your region", "storage is full", "hasn't started")
        .any { msg.contains(it, true) }

    private fun friendly(msg: String): String = when {
        msg.contains("Unsupported URL", true) -> "This site isn't supported, or the link doesn't point to media."
        msg.contains("Unable to resolve host", true) || msg.contains("Failed to resolve", true) ||
            msg.contains("getaddrinfo", true) -> "No internet connection."
        msg.contains("Private video", true) -> "This video is private."
        msg.contains("Sign in to confirm", true) -> "The site wants a sign-in. Sign in under Settings → Site Sign-In, then retry."
        msg.contains("HTTP Error 403", true) -> "The site refused the request (403). Updating the engine in Settings often fixes this."
        msg.contains("429", true) || msg.contains("Too Many Requests", true) ->
            "The site is rate-limiting this network (429). Wait a few minutes and retry."
        msg.contains("HTTP Error 404", true) -> "Nothing found at this link (404)."
        msg.contains("Requested format is not available", true) -> "That quality isn't offered for this one. Pick Best and retry."
        msg.contains("confirm your age", true) || msg.contains("age-restricted", true) || msg.contains("age restricted", true) ->
            "Age-restricted. Sign in under Settings → Site Sign-In, then retry."
        msg.contains("not available in your country", true) || msg.contains("geo restrict", true) || msg.contains("geo-restrict", true) ->
            "Not available in your region."
        msg.contains("live event will begin", true) || msg.contains("Premieres in", true) -> "This stream hasn't started yet."
        msg.contains("No space left", true) || msg.contains("ENOSPC", true) -> "Phone storage is full. Free up space and retry."
        msg.contains("timed out", true) -> "The connection timed out. Retry on a steadier network."
        msg.contains("members-only", true) || msg.contains("Join this channel", true) -> "Members-only. Sign in under Settings → Site Sign-In, then retry."
        else -> msg.replace(Regex("^\\[[^]]+] [^:]+: "), "")
    }
}

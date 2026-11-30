package com.anees.alldownloader.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A channel or playlist checked in the background for new uploads. */
data class Watched(
    val id: String,
    val url: String,
    val title: String,
    val thumb: String?,
    val quality: Quality,
    val seenIds: Set<String>,
    val lastCheck: Long = 0,
    val enabled: Boolean = true,
)

/** Tiny JSON-file store for watched sources (same approach as [HistoryStore]). */
object WatchStore {
    private lateinit var file: File
    private val lock = Any()
    private val _items = MutableStateFlow<List<Watched>>(emptyList())
    val items: StateFlow<List<Watched>> = _items.asStateFlow()

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "watch.json")
        _items.value = runCatching { parse(file.readText()) }.getOrElse { emptyList() }
    }

    fun isWatching(url: String) = _items.value.any { it.url == url }

    fun add(w: Watched) = mutate { list -> if (list.any { it.url == w.url }) list else list + w }

    fun remove(id: String) = mutate { list -> list.filterNot { it.id == id } }

    fun modify(id: String, block: (Watched) -> Watched) = mutate { list -> list.map { if (it.id == id) block(it) else it } }

    private fun mutate(block: (List<Watched>) -> List<Watched>) {
        synchronized(lock) {
            _items.update(block)
            runCatching {
                val tmp = File(file.parentFile, "watch.json.tmp")
                tmp.writeText(serialize(_items.value))
                tmp.renameTo(file)
            }.onFailure { Log.w("WatchStore", "write failed", it) }
        }
    }

    private fun serialize(list: List<Watched>) = JSONArray().apply {
        list.forEach { w ->
            put(JSONObject().apply {
                put("id", w.id); put("url", w.url); put("title", w.title); put("thumb", w.thumb)
                put("q", w.quality.name); put("seen", JSONArray(w.seenIds.toList()))
                put("last", w.lastCheck); put("on", w.enabled)
            })
        }
    }.toString()

    private fun parse(text: String): List<Watched> {
        val arr = JSONArray(text)
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val seen = o.optJSONArray("seen")
            Watched(
                id = o.getString("id"), url = o.getString("url"), title = o.optString("title", o.getString("url")),
                thumb = if (o.isNull("thumb")) null else o.optString("thumb").ifEmpty { null },
                quality = Quality.of(o.optString("q")),
                seenIds = (0 until (seen?.length() ?: 0)).map { seen!!.getString(it) }.toSet(),
                lastCheck = o.optLong("last"), enabled = o.optBoolean("on", true),
            )
        }
    }
}

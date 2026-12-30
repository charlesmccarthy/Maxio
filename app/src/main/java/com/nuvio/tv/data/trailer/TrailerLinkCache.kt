package com.nuvio.tv.data.trailer

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolved trailer links by YouTube video id, kept on disk until they expire so a restart
 * does not ask YouTube for the same trailers again. YouTube's links carry their own expiry
 * (about six hours) in an `expire` parameter; links without one are kept for two hours.
 */
@Singleton
class TrailerLinkCache @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private companion object {
        // Renamed once to drop links saved with a dubbed audio track.
        const val PREFS = "trailer_link_cache_v2"
        const val EXPIRY_MARGIN_MS = 10 * 60_000L
        const val DEFAULT_TTL_MS = 2 * 60 * 60_000L
        const val MAX_ENTRIES = 400
    }

    private data class Entry(val source: TrailerPlaybackSource, val expiresAtMs: Long)

    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val memory = ConcurrentHashMap<String, Entry>()

    operator fun get(videoId: String): TrailerPlaybackSource? {
        val entry = memory[videoId] ?: readFromDisk(videoId)?.also { memory[videoId] = it } ?: return null
        // Links from the android_vr client can be formats a TV cannot decode; one crashed a
        // Hisense set. That client is no longer used, and anything it left behind is dropped.
        // A link the player could not play is not handed out again either.
        if (System.currentTimeMillis() >= entry.expiresAtMs || entry.source.videoUrl.contains("c=ANDROID_VR") ||
            TrailerFailover.hasFailed(videoId)
        ) {
            memory.remove(videoId)
            prefs.edit().remove(videoId).apply()
            return null
        }
        TrailerFailover.register(entry.source.videoUrl, videoId)
        return entry.source
    }

    operator fun set(videoId: String, source: TrailerPlaybackSource) {
        val entry = Entry(source, expiryOf(source))
        memory[videoId] = entry
        TrailerFailover.register(source.videoUrl, videoId)
        if (prefs.all.size >= MAX_ENTRIES) pruneExpired()
        prefs.edit()
            .putString(videoId, listOf(entry.expiresAtMs.toString(), source.videoUrl, source.audioUrl.orEmpty()).joinToString("\n"))
            .apply()
    }

    /** True once a link handed out earlier can no longer be played. */
    fun isExpired(source: TrailerPlaybackSource): Boolean {
        val expire = expireParamMs(source.videoUrl) ?: return false
        return System.currentTimeMillis() >= expire - EXPIRY_MARGIN_MS
    }

    fun clear() {
        memory.clear()
        prefs.edit().clear().apply()
    }

    private fun expiryOf(source: TrailerPlaybackSource): Long =
        expireParamMs(source.videoUrl)?.minus(EXPIRY_MARGIN_MS)
            ?: (System.currentTimeMillis() + DEFAULT_TTL_MS)

    private fun expireParamMs(url: String): Long? = runCatching {
        Uri.parse(url).getQueryParameter("expire")?.toLongOrNull()?.times(1000L)
    }.getOrNull()

    private fun readFromDisk(videoId: String): Entry? {
        val parts = prefs.getString(videoId, null)?.split("\n") ?: return null
        val expiresAtMs = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val videoUrl = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return Entry(TrailerPlaybackSource(videoUrl, parts.getOrNull(2)?.takeIf { it.isNotBlank() }), expiresAtMs)
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        val editor = prefs.edit()
        var kept = 0
        prefs.all.forEach { (key, value) ->
            val expiresAtMs = (value as? String)?.substringBefore("\n")?.toLongOrNull() ?: 0L
            if (expiresAtMs <= now) editor.remove(key) else kept += 1
        }
        // Still full of live links: start over rather than grow without limit.
        if (kept >= MAX_ENTRIES) editor.clear()
        editor.apply()
    }
}

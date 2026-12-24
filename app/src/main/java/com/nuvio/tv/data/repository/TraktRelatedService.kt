package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.data.remote.api.TraktApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Trakt's "related" titles: what people who watched a title also watched. Public data,
 * requested with the app's key alone, and matched by id, so two titles that share a name
 * cannot be confused. Returns TMDB ids, best first; empty on any failure.
 */
@Singleton
class TraktRelatedService @Inject constructor(
    private val traktApi: TraktApi
) {
    private val cache = ConcurrentHashMap<String, List<Int>>()

    suspend fun relatedTmdbIds(tmdbId: Int, imdbId: String?, isTv: Boolean): List<Int> =
        withContext(Dispatchers.IO) {
            val cacheKey = "${if (isTv) "t" else "m"}$tmdbId"
            cache[cacheKey]?.let { return@withContext it }
            try {
                val pathId = imdbId?.takeIf { it.startsWith("tt") } ?: resolveSlug(tmdbId, isTv)
                    ?: return@withContext emptyList()
                val ids = if (isTv) {
                    traktApi.getRelatedShows(pathId).body().orEmpty().mapNotNull { it.ids?.tmdb }
                } else {
                    traktApi.getRelatedMovies(pathId).body().orEmpty().mapNotNull { it.ids?.tmdb }
                }
                if (ids.isNotEmpty()) cache[cacheKey] = ids
                ids
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("TraktRelated", "Related lookup failed for $cacheKey: ${error.message}")
                emptyList()
            }
        }

    private suspend fun resolveSlug(tmdbId: Int, isTv: Boolean): String? {
        val type = if (isTv) "show" else "movie"
        val match = traktApi.searchById(
            authorization = null,
            idType = "tmdb",
            id = tmdbId.toString(),
            type = type
        ).body().orEmpty().firstOrNull() ?: return null
        val ids = if (isTv) match.show?.ids else match.movie?.ids
        return ids?.slug ?: ids?.trakt?.toString()
    }
}

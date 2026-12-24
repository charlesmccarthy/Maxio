package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "More like this" from MovieGoated's recommendation engine ("people who loved this also
 * loved…"), which is public and keyed by TMDB id. Returns an empty list on any failure so
 * the caller can fall back to TMDB's own recommendations.
 */
@Singleton
class MovieGoatedRecsService @Inject constructor(
    private val okHttpClient: OkHttpClient
) {
    private companion object {
        const val TAG = "MovieGoatedRecs"
        const val BASE_URL = "https://moviegoated.com/api/recs"
        const val IMAGE_BASE = "https://image.tmdb.org/t/p/"
        const val OWN_ENGINE = "movielens"
    }

    private val cache = ConcurrentHashMap<String, List<MetaPreview>>()
    // Seeds the server answered from the title-matching service, not its own data.
    private val titleMatchedSeeds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Picks for one title, but only when they come from MovieGoated's own ratings data
     * ("people who loved this also loved"). For titles that data does not know, the server
     * asks a service that matches by title, which confuses titles sharing a name; those
     * answers are refused here so the caller can use id-matched sources instead.
     */
    suspend fun similarTo(tmdbId: Int, isTv: Boolean, maxItems: Int = 20): List<MetaPreview> =
        recommendationsFor(listOf("${if (isTv) "t" else "m"}$tmdbId"), maxItems, ownDataOnly = true)

    /**
     * Picks for up to six seeds at once; each seed is "m<tmdb id>" for a movie or
     * "t<tmdb id>" for a show. Titles that match several seeds rank first.
     */
    suspend fun recommendationsFor(
        seedKeys: List<String>,
        maxItems: Int = 60,
        ownDataOnly: Boolean = false
    ): List<MetaPreview> =
        withContext(Dispatchers.IO) {
            val seed = seedKeys.take(6).joinToString(",")
            if (ownDataOnly && seed in titleMatchedSeeds) return@withContext emptyList()
            if (seed.isBlank()) return@withContext emptyList()
            cache[seed]?.let { return@withContext it.take(maxItems) }
            try {
                val request = Request.Builder().url("$BASE_URL?s=$seed").get().build()
                val body = okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext emptyList()
                    response.body?.string().orEmpty()
                }
                val json = JSONObject(body)
                if (json.optString("engine") != OWN_ENGINE) {
                    titleMatchedSeeds += seed
                    if (ownDataOnly) return@withContext emptyList()
                }
                val results = json.optJSONArray("results") ?: return@withContext emptyList()
                val items = buildList {
                    for (index in 0 until results.length()) {
                        val item = results.optJSONObject(index) ?: continue
                        val id = item.optInt("id", 0).takeIf { it > 0 } ?: continue
                        val title = item.optString("title").takeIf { it.isNotBlank() } ?: continue
                        val posterPath = item.optString("poster").takeIf { it.isNotBlank() && it != "null" } ?: continue
                        val backdropPath = item.optString("backdrop").takeIf { it.isNotBlank() && it != "null" }
                        val landscape = backdropPath?.let { "${IMAGE_BASE}w1280$it" }
                        add(
                            MetaPreview(
                                id = "tmdb:$id",
                                type = if (item.optString("type") == "tv") ContentType.SERIES else ContentType.MOVIE,
                                name = title,
                                poster = "${IMAGE_BASE}w500$posterPath",
                                posterShape = PosterShape.POSTER,
                                background = landscape,
                                landscapePoster = landscape,
                                logo = null,
                                description = item.optString("overview").takeIf { it.isNotBlank() },
                                releaseInfo = item.optString("year").takeIf { it.isNotBlank() },
                                imdbRating = item.optDouble("rating").takeIf { !it.isNaN() && it > 0 }?.toFloat(),
                                genres = item.optJSONArray("genres")?.let { genres ->
                                    (0 until genres.length()).map { genres.optString(it) }.filter { it.isNotBlank() }
                                }.orEmpty()
                            )
                        )
                        if (size >= maxItems) break
                    }
                }
                if (items.isNotEmpty()) cache[seed] = items
                items
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "MovieGoated recs failed for $seed: ${error.message}")
                emptyList()
            }
        }
}

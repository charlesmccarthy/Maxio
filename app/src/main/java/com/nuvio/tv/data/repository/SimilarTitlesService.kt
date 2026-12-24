package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Titles similar to a given one, used by "More like this" and the Reels "For you" feed.
 *
 * MovieGoated's own data only covers movies (up to about 2020); it is asked for those and
 * answers only when it knows the film. Everything else, shows included, uses Trakt's
 * related titles and TMDB's recommendations together.
 */
@Singleton
class SimilarTitlesService @Inject constructor(
    private val movieGoatedRecsService: MovieGoatedRecsService,
    private val traktRelatedService: TraktRelatedService,
    private val tmdbMetadataService: TmdbMetadataService
) {
    private companion object {
        const val TAG = "SimilarTitles"
    }

    suspend fun similarTo(
        tmdbId: Int,
        imdbId: String?,
        isTv: Boolean,
        genres: List<String>,
        language: String = "en",
        seedYear: Int? = null,
        maxItems: Int = 20,
        traktLimit: Int = 16
    ): List<MetaPreview> {
        val own = if (isTv) emptyList() else movieGoatedRecsService.similarTo(tmdbId, isTv, maxItems)
        // A second check on MovieGoated's answer: picks that share none of this title's
        // genres are treated as a wrong match (a crime drama called "Nocturne" once got
        // the anime that goes with "Castlevania: Nocturne").
        if (own.isNotEmpty()) {
            if (fitGenres(genres, own)) return own
            Log.w(TAG, "MovieGoated picks for $tmdbId do not match its genres; using Trakt and TMDB")
        }
        return blended(tmdbId, imdbId, isTv, language, seedYear, maxItems, traktLimit)
    }

    /**
     * A title both sources suggest comes first, then the two lists alternate. Either list
     * alone is used when the other has nothing.
     */
    private suspend fun blended(
        tmdbId: Int,
        imdbId: String?,
        isTv: Boolean,
        language: String,
        seedYear: Int?,
        maxItems: Int,
        traktLimit: Int
    ): List<MetaPreview> = coroutineScope {
        val fromTmdb = async {
            try {
                tmdbMetadataService.fetchMoreLikeThis(
                    tmdbId = tmdbId.toString(),
                    contentType = if (isTv) ContentType.SERIES else ContentType.MOVIE,
                    language = language,
                    seedYear = seedYear
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "TMDB recommendations failed for $tmdbId: ${error.message}")
                emptyList()
            }
        }
        val fromTrakt = async {
            val ids = traktRelatedService.relatedTmdbIds(tmdbId, imdbId, isTv).filter { it != tmdbId }
            if (ids.isEmpty()) emptyList() else tmdbMetadataService.fetchPreviewsByTmdbIds(ids.take(traktLimit), isTv)
        }
        val tmdbPicks = fromTmdb.await()
        val traktPicks = fromTrakt.await()
        val tmdbIds = tmdbPicks.map { it.id }.toSet()

        val merged = LinkedHashMap<String, MetaPreview>()
        traktPicks.filter { it.id in tmdbIds }.forEach { merged[it.id] = it }
        for (index in 0 until maxOf(traktPicks.size, tmdbPicks.size)) {
            traktPicks.getOrNull(index)?.let { merged.putIfAbsent(it.id, it) }
            tmdbPicks.getOrNull(index)?.let { merged.putIfAbsent(it.id, it) }
        }
        merged.values.take(maxItems)
    }

    private fun genreTokens(genres: List<String>): Set<String> =
        genres.flatMap { it.split("&", "/", ",") }
            .map { it.trim().lowercase() }
            .map { if (it == "science fiction") "sci-fi" else it }
            .filter { it.isNotBlank() }
            .toSet()

    /**
     * True when enough of the picks share a genre with the title. "Drama" alone is too
     * broad to count unless it is all the title has. With no genres to go on, picks pass.
     */
    private fun fitGenres(titleGenres: List<String>, picks: List<MetaPreview>): Boolean {
        val all = genreTokens(titleGenres)
        val wanted = (all - "drama").ifEmpty { all }
        val sample = picks.take(12).filter { it.genres.isNotEmpty() }
        if (wanted.isEmpty() || sample.size < 4) return true
        val matching = sample.count { pick -> genreTokens(pick.genres).any { it in wanted } }
        return matching * 4 >= sample.size
    }
}

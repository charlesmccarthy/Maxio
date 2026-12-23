package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LikedMediaDataStore
import com.nuvio.tv.data.local.XRaySettingsDataStore
import com.nuvio.tv.data.remote.api.OpenRouterApi
import com.nuvio.tv.data.remote.api.OpenRouterChatRequest
import com.nuvio.tv.data.remote.api.OpenRouterContentPart
import com.nuvio.tv.data.remote.api.OpenRouterMessage
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.TraktCommentReview
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

data class DetailInsights(
    /** One sentence tying this title to ones the user liked; null when there is no real link. */
    val why: String? = null,
    val liked: String? = null,
    val disliked: String? = null,
    val bestFor: String? = null
) {
    val hasDigest: Boolean
        get() = !liked.isNullOrBlank() || !disliked.isNullOrBlank() || !bestFor.isNullOrBlank()
    val isEmpty: Boolean
        get() = why.isNullOrBlank() && !hasDigest
}

/**
 * Short AI-written notes for the details page: why the user might like a title, judged from
 * their liked list, and a digest of what reviewers said. Uses the OpenRouter key from the
 * X-Ray settings; with no key nothing is requested and nothing is shown.
 */
@Singleton
class DetailInsightsService @Inject constructor(
    private val openRouterApi: OpenRouterApi,
    private val xRaySettingsDataStore: XRaySettingsDataStore,
    private val likedMediaDataStore: LikedMediaDataStore,
    private val profileManager: ProfileManager,
    @ApplicationContext private val context: Context
) {
    private companion object {
        const val TAG = "DetailInsights"
        const val PREFS = "detail_insights_cache"
        const val MODEL = "~google/gemini-flash-latest"
        const val CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000
        const val MAX_CACHE_ENTRIES = 400
        const val MAX_LIKED_TITLES = 60
        const val MAX_REVIEWS = 12
        const val MAX_REVIEW_CHARS = 700
        const val MIN_REVIEWS_FOR_DIGEST = 2
    }

    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    suspend fun getInsights(meta: Meta, reviews: List<TraktCommentReview>): DetailInsights? =
        withContext(Dispatchers.IO) {
            val settings = xRaySettingsDataStore.settings.first()
            val apiKey = settings.apiKey.trim()
            if (apiKey.isBlank()) return@withContext null

            val usableReviews = reviews
                .filter { !it.hasSpoilerContent && it.comment.isNotBlank() }
                .take(MAX_REVIEWS)
            val wantsDigest = usableReviews.size >= MIN_REVIEWS_FOR_DIGEST
            val liked = likedMediaDataStore.likedItems.first()
                .filter { it.id != meta.id && it.name.isNotBlank() }
                .take(MAX_LIKED_TITLES)
            if (!wantsDigest && liked.isEmpty()) return@withContext null

            val cacheKey = "p${profileManager.activeProfileId.value}|${meta.id}"
            readCache(cacheKey, wantsDigest, liked.size)?.let { cached ->
                return@withContext cached.takeUnless { it.isEmpty }
            }

            val prompt = buildPrompt(meta, liked.map { item ->
                item.releaseInfo?.take(4)?.takeIf { it.isNotBlank() }?.let { "${item.name} ($it)" } ?: item.name
            }, if (wantsDigest) usableReviews else emptyList())

            val models = listOf(MODEL, settings.model.trim()).filter { it.isNotBlank() }.distinct()
            for (model in models) {
                try {
                    val response = openRouterApi.chatCompletion(
                        "Bearer $apiKey",
                        OpenRouterChatRequest(
                            model = model,
                            messages = listOf(
                                OpenRouterMessage(
                                    role = "user",
                                    content = listOf(OpenRouterContentPart(type = "text", text = prompt))
                                )
                            )
                        )
                    )
                    val content = response.body()?.choices?.firstOrNull()?.message?.content
                    if (!response.isSuccessful || content.isNullOrBlank()) {
                        Log.w(TAG, "Insights request failed on $model (HTTP ${response.code()})")
                        continue
                    }
                    val insights = parse(content) ?: continue
                    writeCache(cacheKey, insights, wantsDigest, liked.size)
                    return@withContext insights.takeUnless { it.isEmpty }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Insights request failed on $model: ${error.message}")
                }
            }
            null
        }

    private fun buildPrompt(meta: Meta, likedTitles: List<String>, reviews: List<TraktCommentReview>): String =
        buildString {
            appendLine("You write short notes for a TV app's title page. Be specific and plain; no hype, no spoilers.")
            appendLine()
            appendLine("TITLE: ${meta.name}" + (meta.releaseInfo?.take(4)?.let { " ($it)" } ?: ""))
            if (meta.genres.isNotEmpty()) appendLine("GENRES: ${meta.genres.joinToString(", ")}")
            if (meta.director.isNotEmpty()) appendLine("DIRECTOR/CREATOR: ${meta.director.joinToString(", ")}")
            if (meta.cast.isNotEmpty()) appendLine("CAST: ${meta.cast.take(6).joinToString(", ")}")
            meta.description?.takeIf { it.isNotBlank() }?.let { appendLine("SYNOPSIS: ${it.take(900)}") }
            appendLine()
            if (likedTitles.isNotEmpty()) {
                appendLine("TITLES THE VIEWER LIKED:")
                appendLine(likedTitles.joinToString("; "))
                appendLine()
            }
            if (reviews.isNotEmpty()) {
                appendLine("VIEWER REVIEWS:")
                reviews.forEachIndexed { index, review ->
                    val rating = review.rating?.let { " [$it/10]" }.orEmpty()
                    appendLine("${index + 1}.$rating ${review.comment.replace(Regex("\\s+"), " ").take(MAX_REVIEW_CHARS)}")
                }
                appendLine()
            }
            appendLine("Reply with one JSON object and nothing else, with these string fields:")
            appendLine(
                "\"why\": one sentence (max 22 words) on why this viewer might like this title, naming one or two " +
                    "of their liked titles that genuinely share its tone, subject, director or cast. If none of " +
                    "their liked titles is a real match, or no liked titles are given, use an empty string. " +
                    "Never invent a connection."
            )
            appendLine(
                "\"liked\", \"disliked\", \"bestFor\": each one short phrase (max 16 words) summarising what the " +
                    "reviews praise, what they criticise, and who it suits. Base these only on the reviews " +
                    "given; use empty strings when no reviews are given or they do not say."
            )
        }

    private fun parse(content: String): DetailInsights? {
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val json = JSONObject(content.substring(start, end + 1))
            fun field(name: String): String? = json.optString(name).trim().takeIf { it.isNotBlank() }
            DetailInsights(
                why = field("why"),
                liked = field("liked"),
                disliked = field("disliked"),
                bestFor = field("bestFor")
            )
        } catch (error: Exception) {
            null
        }
    }

    private fun readCache(key: String, wantsDigest: Boolean, likedCount: Int): DetailInsights? {
        val raw = prefs.getString(key, null) ?: return null
        return try {
            val json = JSONObject(raw)
            if (System.currentTimeMillis() - json.optLong("t") > CACHE_TTL_MS) return null
            // Written before reviews existed, or before the viewer had liked anything: redo it.
            if (wantsDigest && !json.optBoolean("digest")) return null
            if (likedCount > 0 && json.optInt("nLiked") == 0) return null
            parse(raw)
        } catch (error: Exception) {
            null
        }
    }

    private fun writeCache(key: String, insights: DetailInsights, hadReviews: Boolean, likedCount: Int) {
        if (prefs.all.size >= MAX_CACHE_ENTRIES) prefs.edit().clear().apply()
        val json = JSONObject()
            .put("t", System.currentTimeMillis())
            .put("digest", hadReviews)
            .put("nLiked", likedCount)
            .put("why", insights.why.orEmpty())
            .put("liked", insights.liked.orEmpty())
            .put("disliked", insights.disliked.orEmpty())
            .put("bestFor", insights.bestFor.orEmpty())
        prefs.edit().putString(key, json.toString()).apply()
    }
}

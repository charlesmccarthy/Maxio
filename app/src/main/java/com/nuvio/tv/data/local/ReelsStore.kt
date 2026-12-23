package com.nuvio.tv.data.local

import android.content.Context
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the Reels screen remembers per profile on this device: titles marked "not
 * interested" and the shortlist built while browsing.
 */
@Singleton
class ReelsStore @Inject constructor(
    private val profileManager: ProfileManager,
    @ApplicationContext private val context: Context
) {
    private companion object {
        const val PREFS = "reels_store"
        const val MAX_HIDDEN = 2000
        const val MAX_SHORTLIST = 100
    }

    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private fun key(name: String) = "p${profileManager.activeProfileId.value}_$name"

    fun hiddenKeys(): Set<String> = prefs.getStringSet(key("hidden"), emptySet()).orEmpty().toSet()

    fun hide(keys: Collection<String>) {
        val updated = (hiddenKeys() + keys).toList().takeLast(MAX_HIDDEN).toSet()
        prefs.edit().putStringSet(key("hidden"), updated).apply()
    }

    fun shortlist(): List<MetaPreview> {
        val raw = prefs.getString(key("shortlist"), null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val rawType = item.optString("type", "movie")
                    add(
                        MetaPreview(
                            id = id,
                            type = ContentType.fromString(rawType),
                            rawType = rawType,
                            name = item.optString("name"),
                            poster = item.optString("poster").takeIf { it.isNotBlank() },
                            posterShape = PosterShape.POSTER,
                            background = item.optString("background").takeIf { it.isNotBlank() },
                            logo = null,
                            description = item.optString("description").takeIf { it.isNotBlank() },
                            releaseInfo = item.optString("year").takeIf { it.isNotBlank() },
                            imdbRating = item.optDouble("rating").takeIf { !it.isNaN() && it > 0 }?.toFloat(),
                            genres = item.optJSONArray("genres")?.let { genres ->
                                (0 until genres.length()).map { genres.optString(it) }.filter { it.isNotBlank() }
                            }.orEmpty()
                        )
                    )
                }
            }
        } catch (error: Exception) {
            emptyList()
        }
    }

    fun saveShortlist(items: List<MetaPreview>) {
        val array = JSONArray()
        items.takeLast(MAX_SHORTLIST).forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("type", item.apiType)
                    .put("name", item.name)
                    .put("poster", item.poster.orEmpty())
                    .put("background", item.background.orEmpty())
                    .put("description", item.description.orEmpty())
                    .put("year", item.releaseInfo.orEmpty())
                    .put("rating", item.imdbRating?.toDouble() ?: 0.0)
                    .put("genres", JSONArray(item.genres))
            )
        }
        prefs.edit().putString(key("shortlist"), array.toString()).apply()
    }
}

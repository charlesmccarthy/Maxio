package com.nuvio.tv.data.local

import android.content.Context
import androidx.datastore.preferences.core.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the Reels screen remembers per profile: titles marked "not interested" and the
 * shortlist built while browsing. Stored as a profile settings feature so it follows the
 * account to other devices (see ProfileSettingsSyncService.syncedFeatures).
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class ReelsStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager,
    @ApplicationContext private val context: Context
) {
    companion object {
        const val FEATURE = "reels"
        private const val MAX_HIDDEN = 2000
        private const val MAX_SHORTLIST = 100
    }

    private val hiddenKey = stringPreferencesKey("hidden_json")
    private val shortlistKey = stringPreferencesKey("shortlist_json")

    private fun store() = factory.get(profileManager.activeProfileId.value, FEATURE)

    /** The shortlist, oldest first; emits again when another device changes it. */
    val shortlistFlow: Flow<List<MetaPreview>> =
        profileManager.activeProfileId.flatMapLatest { profileId ->
            factory.get(profileId, FEATURE).data.map { prefs -> parseShortlist(prefs[shortlistKey]) }
        }

    /**
     * v0.9.12 kept these in a device-only file. Moves anything found there into the synced
     * store once, then empties the old file.
     */
    suspend fun migrateLegacy() {
        val legacy = context.getSharedPreferences("reels_store", Context.MODE_PRIVATE)
        val prefix = "p${profileManager.activeProfileId.value}_"
        val oldShortlist = parseShortlist(legacy.getString(prefix + "shortlist", null))
        val oldHidden = legacy.getStringSet(prefix + "hidden", emptySet()).orEmpty()
        if (oldShortlist.isEmpty() && oldHidden.isEmpty()) return
        if (oldShortlist.isNotEmpty()) {
            val current = shortlist()
            saveShortlist(current + oldShortlist.filterNot { old -> current.any { it.id == old.id } })
        }
        if (oldHidden.isNotEmpty()) hide(oldHidden)
        legacy.edit().remove(prefix + "shortlist").remove(prefix + "hidden").apply()
    }

    suspend fun hiddenKeys(): Set<String> = parseHidden(store().data.first()[hiddenKey])

    suspend fun hide(keys: Collection<String>) {
        store().edit { prefs ->
            val updated = (parseHidden(prefs[hiddenKey]) + keys).toList().takeLast(MAX_HIDDEN)
            prefs[hiddenKey] = JSONArray(updated).toString()
        }
    }

    suspend fun shortlist(): List<MetaPreview> = parseShortlist(store().data.first()[shortlistKey])

    private fun parseHidden(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.toCollection(LinkedHashSet())
        } catch (error: Exception) {
            emptySet()
        }
    }

    private fun parseShortlist(raw: String?): List<MetaPreview> {
        if (raw.isNullOrBlank()) return emptyList()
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

    suspend fun saveShortlist(items: List<MetaPreview>) {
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
        store().edit { prefs -> prefs[shortlistKey] = array.toString() }
    }
}

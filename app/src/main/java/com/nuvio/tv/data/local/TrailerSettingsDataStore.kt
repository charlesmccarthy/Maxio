package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TrailerSettingsDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "trailer_settings"
    }

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    private val enabledKey = booleanPreferencesKey("trailer_enabled")
    private val delaySecondsKey = intPreferencesKey("trailer_delay_seconds")
    private val preferYouTubePlayerKey = booleanPreferencesKey("trailer_prefer_youtube_player")
    private val showDiagnosticsKey = booleanPreferencesKey("trailer_show_diagnostics")

    val settings: Flow<TrailerSettings> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { prefs ->
            TrailerSettings(
                enabled = prefs[enabledKey] ?: true,
                delaySeconds = prefs[delaySecondsKey] ?: 7,
                preferYouTubePlayer = prefs[preferYouTubePlayerKey] ?: false,
                showDiagnostics = prefs[showDiagnosticsKey] ?: true
            )
        }
    }

    suspend fun setEnabled(enabled: Boolean) {
        store().edit { it[enabledKey] = enabled }
    }

    suspend fun setPreferYouTubePlayer(prefer: Boolean) {
        store().edit { it[preferYouTubePlayerKey] = prefer }
    }

    suspend fun setShowDiagnostics(show: Boolean) {
        store().edit { it[showDiagnosticsKey] = show }
    }

    suspend fun setDelaySeconds(seconds: Int) {
        store().edit { it[delaySecondsKey] = seconds }
    }
}

data class TrailerSettings(
    val enabled: Boolean = true,
    val delaySeconds: Int = 7,
    /** Always play trailers in YouTube's embedded player instead of only as a fallback. */
    val preferYouTubePlayer: Boolean = false,
    /** Show on screen what each trailer is doing, to report ones that will not play. */
    val showDiagnostics: Boolean = true
)

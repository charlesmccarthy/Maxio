package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.NextToWatch
import com.nuvio.tv.domain.model.TraktCommentReview
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.domain.model.LibrarySourceMode
import com.nuvio.tv.domain.model.MDBListRatings
import com.nuvio.tv.core.tmdb.TmdbKeywordTag
import com.nuvio.tv.data.repository.DetailInsights
import com.nuvio.tv.ui.screens.stream.StreamPlaybackInfo

/** Everything the details page shows beyond the core metadata; each part fills in on its own. */
data class DetailExtrasUi(
    val keywords: List<TmdbKeywordTag> = emptyList(),
    val backdropGallery: List<String> = emptyList(),
    val budget: Long? = null,
    val revenue: Long? = null,
    val originalLanguage: String? = null,
    val seasonCount: Int? = null,
    val episodeCount: Int? = null,
    val fromLibrary: List<MetaPreview> = emptyList(),
    val fromLibraryPeople: List<String> = emptyList(),
    val collectionWatchedIds: Set<String> = emptySet(),
    val insights: DetailInsights? = null
)

data class MetaDetailsUiState(
    val isLoading: Boolean = true,
    val meta: Meta? = null,
    // Top stream (<=40GB) pre-selected from the prefetched list so the Play button
    // can jump straight into the player (Tier 1 instant play). Null until ready.
    val preselectedPlayback: StreamPlaybackInfo? = null,
    val error: String? = null,
    val selectedSeason: Int = 1,
    val seasons: List<Int> = emptyList(),
    val episodesForSeason: List<Video> = emptyList(),
    val isInLibrary: Boolean = false,
    val isLiked: Boolean = false,
    val nextToWatch: NextToWatch? = null,
    val episodeProgressMap: Map<Pair<Int, Int>, WatchProgress> = emptyMap(),
    val trailerUrl: String? = null,
    val trailerAudioUrl: String? = null,
    val isTrailerPlaying: Boolean = false,
    val isTrailerLoading: Boolean = false,
    val showTrailerControls: Boolean = false,
    val hideLogoDuringTrailer: Boolean = false,
    val trailerButtonEnabled: Boolean = false,
    val trailerInitialSeekMs: Long = 0L,
    val trailerBackgroundMode: Boolean = false,
    val backgroundTrailerUrl: String? = null,
    val backgroundTrailerAudioUrl: String? = null,
    val backgroundTrailerSeekMs: Long = 0L,
    val librarySourceMode: LibrarySourceMode = LibrarySourceMode.LOCAL,
    val libraryListTabs: List<LibraryListTab> = emptyList(),
    val isInWatchlist: Boolean = false,
    val showListPicker: Boolean = false,
    val pickerMembership: Map<String, Boolean> = emptyMap(),
    val pickerPending: Boolean = false,
    val pickerError: String? = null,
    val isMovieWatched: Boolean = false,
    val isMovieWatchedPending: Boolean = false,
    val watchedEpisodes: Set<Pair<Int, Int>> = emptySet(),
    val episodeWatchedPendingKeys: Set<String> = emptySet(),
    val blurUnwatchedEpisodes: Boolean = false,
    val showFullReleaseDate: Boolean = true,
    val moreLikeThis: List<MetaPreview> = emptyList(),
    val collection: List<MetaPreview> = emptyList(),
    val collectionName: String? = null,
    val episodeImdbRatings: Map<Pair<Int, Int>, Double> = emptyMap(),
    val isEpisodeRatingsLoading: Boolean = false,
    val episodeRatingsError: String? = null,
    val mdbListRatings: MDBListRatings? = null,
    val showMdbListImdb: Boolean = false,
    val comments: List<TraktCommentReview> = emptyList(),
    val isCommentsLoading: Boolean = false,
    val commentsError: String? = null,
    val shouldShowCommentsSection: Boolean = false,
    val commentsFromTrakt: Boolean = false,
    val selectedComment: TraktCommentReview? = null,
    val extras: DetailExtrasUi = DetailExtrasUi(),
    val userMessage: String? = null,
    val userMessageIsError: Boolean = false
)

sealed class MetaDetailsEvent {
    data class OnSeasonSelected(val season: Int) : MetaDetailsEvent()
    data class OnEpisodeClick(val video: Video) : MetaDetailsEvent()
    data object OnPlayClick : MetaDetailsEvent()
    data object OnToggleLibrary : MetaDetailsEvent()
    data object OnToggleLiked : MetaDetailsEvent()
    data object OnRetry : MetaDetailsEvent()
    data object OnRetryComments : MetaDetailsEvent()
    data class OnCommentSelected(val review: TraktCommentReview) : MetaDetailsEvent()
    data object OnDismissCommentOverlay : MetaDetailsEvent()
    data object OnBackPress : MetaDetailsEvent()
    data object OnUserInteraction : MetaDetailsEvent()
    data object OnPlayButtonFocused : MetaDetailsEvent()
    data object OnTrailerButtonClick : MetaDetailsEvent()
    data object OnTrailerEnded : MetaDetailsEvent()
    data object OnBackgroundTrailerEnded : MetaDetailsEvent()
    data object OnToggleMovieWatched : MetaDetailsEvent()
    data class OnToggleEpisodeWatched(val video: Video) : MetaDetailsEvent()
    data class OnMarkSeasonWatched(val season: Int) : MetaDetailsEvent()
    data class OnMarkSeasonUnwatched(val season: Int) : MetaDetailsEvent()
    data class OnMarkPreviousEpisodesWatched(val video: Video) : MetaDetailsEvent()
    data object OnLibraryLongPress : MetaDetailsEvent()
    data class OnPickerMembershipToggled(val listKey: String) : MetaDetailsEvent()
    data object OnPickerSave : MetaDetailsEvent()
    data object OnPickerDismiss : MetaDetailsEvent()
    data object OnClearMessage : MetaDetailsEvent()
    data object OnLifecyclePause : MetaDetailsEvent()
}

package com.nuvio.tv.ui.screens.reels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tmdb.titleYearKey
import com.nuvio.tv.data.local.LikedMediaDataStore
import com.nuvio.tv.data.local.ReelsStore
import com.nuvio.tv.data.repository.SimilarTitlesService
import com.nuvio.tv.data.trailer.TrailerPlaybackSource
import com.nuvio.tv.data.trailer.TrailerService
import com.nuvio.tv.data.trailer.YouTubeRateLimitGate
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.ui.components.YOUTUBE_EMBED_PREFIX
import com.nuvio.tv.domain.repository.WatchProgressRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

enum class ReelsFeed { LIBRARY, FOR_YOU, SHORTLIST }

enum class ReelsNotice { LIKED, SHORTLISTED }

data class ReelsUiState(
    val feed: ReelsFeed = ReelsFeed.LIBRARY,
    val items: List<MetaPreview> = emptyList(),
    val index: Int = 0,
    val isLoading: Boolean = true,
    /** The trailer for the current item; null while it is being found or when there is none. */
    val trailer: TrailerPlaybackSource? = null,
    val trailerResolved: Boolean = false,
    val shortlistIds: Set<String> = emptySet(),
    /** What was just done and to which title, shown briefly as confirmation. */
    val notice: Pair<ReelsNotice, String>? = null
) {
    val current: MetaPreview? get() = items.getOrNull(index)
}

/**
 * A feed of trailers to flick through: unwatched titles from the library, titles similar
 * to what the viewer liked, or the shortlist built along the way.
 */
@HiltViewModel
class ReelsViewModel @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val watchProgressRepository: WatchProgressRepository,
    private val likedMediaDataStore: LikedMediaDataStore,
    private val tmdbService: TmdbService,
    private val similarTitlesService: SimilarTitlesService,
    private val trailerService: TrailerService,
    private val reelsStore: ReelsStore
) : ViewModel() {
    private companion object {
        const val TASTE_SEEDS = 12
        const val PICKS_PER_SEED = 12
        const val TRAKT_PICKS_PER_SEED = 8
        const val PREFETCH_AHEAD = 1
    }

    private val _uiState = MutableStateFlow(ReelsUiState())
    val uiState: StateFlow<ReelsUiState> = _uiState.asStateFlow()

    // Resolved trailers by item id; a present key with a null value means "has no trailer".
    private val trailers = HashMap<String, TrailerPlaybackSource?>()
    private var loadJob: Job? = null
    private var trailerJob: Job? = null

    init {
        // Kept live so a shortlist change made on another device shows up here.
        viewModelScope.launch {
            reelsStore.shortlistFlow.collect { saved ->
                _uiState.update { it.copy(shortlistIds = saved.map { entry -> entry.id }.toSet()) }
            }
        }
        selectFeed(ReelsFeed.LIBRARY)
    }

    fun selectFeed(feed: ReelsFeed) {
        loadJob?.cancel()
        trailerJob?.cancel()
        _uiState.update { it.copy(feed = feed, items = emptyList(), index = 0, isLoading = true, trailer = null, trailerResolved = false) }
        loadJob = viewModelScope.launch {
            runCatching { reelsStore.migrateLegacy() }
            val items = when (feed) {
                ReelsFeed.LIBRARY -> loadLibraryFeed()
                ReelsFeed.FOR_YOU -> loadForYouFeed()
                ReelsFeed.SHORTLIST -> reelsStore.shortlist().reversed()
            }
            _uiState.update { it.copy(items = items, index = 0, isLoading = false) }
            resolveCurrent()
        }
    }

    fun next() = move(1)

    fun previous() = move(-1)

    private fun move(delta: Int) {
        val state = _uiState.value
        val target = (state.index + delta).coerceIn(0, (state.items.size - 1).coerceAtLeast(0))
        if (target == state.index) return
        _uiState.update { it.copy(index = target, trailer = null, trailerResolved = false) }
        resolveCurrent()
    }

    /** Hides the current title from every feed from now on and moves to the next one. */
    fun hideCurrent() {
        val state = _uiState.value
        val item = state.current ?: return
        viewModelScope.launch { reelsStore.hide(hideKeys(item)) }
        val remaining = state.items.filterNot { it.id == item.id }
        _uiState.update {
            it.copy(
                items = remaining,
                index = state.index.coerceAtMost((remaining.size - 1).coerceAtLeast(0)),
                trailer = null,
                trailerResolved = false
            )
        }
        resolveCurrent()
    }

    /**
     * "Seen it and liked it": adds the title to the liked list, which is what MovieGoated's
     * recommendations are built from, and takes it out of Reels since it has been watched.
     */
    fun likeCurrent() {
        val state = _uiState.value
        val item = state.current ?: return
        viewModelScope.launch {
            val alreadyLiked = likedMediaDataStore.likedItems.first().any { it.id == item.id }
            if (!alreadyLiked) likedMediaDataStore.toggle(item)
            reelsStore.hide(hideKeys(item))
            val current = _uiState.value
            val remaining = current.items.filterNot { it.id == item.id }
            _uiState.update {
                it.copy(
                    items = remaining,
                    index = current.index.coerceAtMost((remaining.size - 1).coerceAtLeast(0)),
                    trailer = null,
                    trailerResolved = false
                )
            }
            resolveCurrent()
            showNotice(ReelsNotice.LIKED, item.name)
        }
    }

    /**
     * Adds the title to the shortlist and, if it is not there yet, to the library. Pressing
     * again takes it off the shortlist only; the library keeps it.
     */
    fun toggleShortlist() {
        val item = _uiState.value.current ?: return
        viewModelScope.launch {
            val saved = reelsStore.shortlist()
            val adding = saved.none { it.id == item.id }
            reelsStore.saveShortlist(if (adding) saved + item else saved.filterNot { it.id == item.id })
            if (adding) {
                runCatching {
                    if (!libraryRepository.isInLibrary(item.id, item.apiType).first()) {
                        libraryRepository.toggleDefault(item.toLibraryEntryInput())
                    }
                }
                showNotice(ReelsNotice.SHORTLISTED, item.name)
            }
        }
    }

    private suspend fun showNotice(kind: ReelsNotice, title: String) {
        _uiState.update { it.copy(notice = kind to title) }
        delay(3_000L)
        _uiState.update { if (it.notice == kind to title) it.copy(notice = null) else it }
    }

    private fun MetaPreview.toLibraryEntryInput(): LibraryEntryInput = LibraryEntryInput(
        itemId = id,
        itemType = apiType,
        title = name,
        year = releaseInfo?.take(4)?.toIntOrNull(),
        imdbId = imdbId ?: id.takeIf { it.startsWith("tt") },
        tmdbId = id.removePrefix("tmdb:").toIntOrNull(),
        poster = poster,
        posterShape = posterShape,
        background = background,
        logo = logo,
        description = description,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating,
        genres = genres
    )

    private fun hideKeys(item: MetaPreview): List<String> =
        listOfNotNull(item.id, titleYearKey(item.name, item.releaseInfo))

    private fun isHidden(item: MetaPreview, hidden: Set<String>): Boolean =
        hideKeys(item).any { it in hidden }

    private suspend fun loadLibraryFeed(): List<MetaPreview> {
        val library = withTimeoutOrNull(8_000L) { libraryRepository.libraryItems.first() }.orEmpty()
        val watched = withTimeoutOrNull(5_000L) { watchProgressRepository.observeWatchedMovieIds().first() }.orEmpty()
        val hidden = reelsStore.hiddenKeys()
        return library
            .filterNot { it.id in watched || (it.imdbId != null && it.imdbId in watched) }
            .map { it.toMetaPreview() }
            .filterNot { isHidden(it, hidden) }
            .shuffled()
    }

    private suspend fun loadForYouFeed(): List<MetaPreview> {
        val library = withTimeoutOrNull(8_000L) { libraryRepository.libraryItems.first() }.orEmpty()
        val liked = likedMediaDataStore.likedItems.first()
        // With nothing liked yet, the best-rated saved titles stand in as the taste.
        val tastePool = liked.ifEmpty {
            library.sortedByDescending { it.imdbRating ?: 0f }.take(30).map { it.toMetaPreview() }
        }.shuffled().take(TASTE_SEEDS)

        // Each liked title gets its own list of similar titles, matched by id.
        val batches = coroutineScope {
            tastePool.map { item ->
                async {
                    val isTv = item.apiType in listOf("series", "tv")
                    val tmdbId = item.id.removePrefix("tmdb:").toIntOrNull()
                        ?: runCatching { tmdbService.ensureTmdbId(item.id, item.apiType) }.getOrNull()?.toIntOrNull()
                        ?: return@async emptyList()
                    runCatching {
                        similarTitlesService.similarTo(
                            tmdbId = tmdbId,
                            imdbId = item.imdbId ?: item.id.takeIf { it.startsWith("tt") },
                            isTv = isTv,
                            genres = item.genres,
                            maxItems = PICKS_PER_SEED,
                            traktLimit = TRAKT_PICKS_PER_SEED
                        )
                    }.getOrDefault(emptyList())
                }
            }.awaitAll()
        }
        if (batches.all { it.isEmpty() }) return emptyList()

        val hidden = reelsStore.hiddenKeys()
        val known = (library.map { titleYearKey(it.name, it.releaseInfo) } +
            liked.map { titleYearKey(it.name, it.releaseInfo) }).filterNotNull().toSet()

        // Titles suggested by several liked titles come first; after that, round-robin
        // across the lists so no single liked title dominates the top.
        val timesSuggested = batches.flatMap { batch -> batch.map { it.id }.distinct() }
            .groupingBy { it }.eachCount()
        val roundRobin = ArrayList<MetaPreview>()
        val longest = batches.maxOfOrNull { it.size } ?: 0
        for (rank in 0 until longest) {
            batches.forEach { batch -> batch.getOrNull(rank)?.let(roundRobin::add) }
        }
        return roundRobin
            .distinctBy { it.id }
            .sortedByDescending { timesSuggested[it.id] ?: 1 }
            .filterNot { titleYearKey(it.name, it.releaseInfo) in known }
            .filterNot { isHidden(it, hidden) }
    }

    private fun resolveCurrent() {
        trailerJob?.cancel()
        val state = _uiState.value
        val item = state.current ?: return
        trailerJob = viewModelScope.launch {
            val source = resolveTrailer(item)
            _uiState.update {
                if (it.current?.id == item.id) it.copy(trailer = source, trailerResolved = true) else it
            }
            // Find the next trailers while this one plays, so moving on starts quickly.
            for (offset in 1..PREFETCH_AHEAD) {
                _uiState.value.items.getOrNull(_uiState.value.index + offset)?.let { resolveTrailer(it) }
            }
        }
    }

    private suspend fun resolveTrailer(item: MetaPreview): TrailerPlaybackSource? {
        if (trailers.containsKey(item.id)) return trailers[item.id]
        val tmdbId = item.id.removePrefix("tmdb:").toIntOrNull()?.toString()
            ?: runCatching { tmdbService.ensureTmdbId(item.id, item.apiType) }.getOrNull()
        val source = runCatching {
            trailerService.getTrailerPlaybackSource(
                title = item.name,
                year = item.releaseInfo?.take(4),
                tmdbId = tmdbId,
                type = item.apiType
            )
        }.getOrNull()
        // A miss while YouTube is refusing requests is not "no trailer"; ask again later.
        // An embedded-player result is not remembered either, so turning "Prefer YouTube
        // player" off, or YouTube relenting, takes effect on the next visit to the title.
        val isEmbed = source?.videoUrl?.startsWith(YOUTUBE_EMBED_PREFIX) == true
        if (!isEmbed && (source != null || !YouTubeRateLimitGate.isPaused())) {
            trailers[item.id] = source
        }
        return source
    }
}

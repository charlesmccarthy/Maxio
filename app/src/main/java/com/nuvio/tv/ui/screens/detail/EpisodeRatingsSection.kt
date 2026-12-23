package com.nuvio.tv.ui.screens.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.ui.theme.NuvioColors

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun EpisodeRatingsSection(
    episodes: List<Video>,
    ratings: Map<Pair<Int, Int>, Double>,
    isLoading: Boolean,
    error: String?,
    modifier: Modifier = Modifier,
    title: String = "Ratings",
    upFocusRequester: FocusRequester? = null,
    firstItemFocusRequester: FocusRequester? = null
) {
    val seasonNumbers = remember(episodes) {
        episodes
            .mapNotNull { it.season }
            .filter { it > 0 } // Never show specials season (S0)
            .distinct()
            .sorted()
    }
    val seasonSignature = remember(seasonNumbers) { seasonNumbers.joinToString(",") }
    val seasonFocusRequesters = remember(seasonNumbers) {
        seasonNumbers.associateWith { FocusRequester() }
    }
    val defaultSeason = remember(seasonNumbers) {
        seasonNumbers.firstOrNull { it > 0 } ?: seasonNumbers.firstOrNull() ?: 0
    }
    var selectedSeason by rememberSaveable(seasonSignature) {
        mutableIntStateOf(defaultSeason)
    }

    LaunchedEffect(seasonNumbers, defaultSeason) {
        if (selectedSeason !in seasonNumbers) {
            selectedSeason = defaultSeason
        }
    }

    val episodesForSeason = remember(episodes, selectedSeason) {
        episodes
            .filter { it.season == selectedSeason && it.episode != null }
            .sortedBy { it.episode }
    }
    val defaultChipColor = NuvioColors.BackgroundCard
    val defaultChipTextColor = NuvioColors.TextSecondary
    val seasonRatings = remember(episodesForSeason, ratings) {
        episodesForSeason.mapNotNull { episode ->
            val season = episode.season ?: return@mapNotNull null
            val episodeNumber = episode.episode ?: return@mapNotNull null
            val rating = ratings[season to episodeNumber]
            val ratingText = rating?.let { String.format("%.1f", it) } ?: "—"
            val chipColor = rating?.let(::ratingColor) ?: defaultChipColor
            val chipTextColor = rating?.let(::ratingTextColor) ?: defaultChipTextColor
            EpisodeRatingChipUi(
                id = episode.id,
                episodeNumber = episodeNumber,
                ratingText = ratingText,
                chipColor = chipColor,
                chipTextColor = chipTextColor
            )
        }
    }
    val hasTitle = title.isNotBlank()
    val upFocusModifier = if (upFocusRequester != null) {
        Modifier.focusProperties { up = upFocusRequester }
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = if (hasTitle) 14.dp else 6.dp, bottom = 8.dp)
    ) {
        if (hasTitle) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = NuvioColors.TextPrimary,
                modifier = Modifier.padding(horizontal = 48.dp)
            )
        }

        when {
            isLoading -> {
                Text(
                    text = stringResource(R.string.ratings_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 48.dp, vertical = 12.dp)
                )
            }
            error != null -> {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 48.dp, vertical = 12.dp)
                )
            }
            seasonNumbers.isEmpty() -> {
                Text(
                    text = stringResource(R.string.ratings_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 48.dp, vertical = 12.dp)
                )
            }
            else -> {
                val episodesBySeason = remember(episodes, seasonNumbers) {
                    seasonNumbers.associateWith { season ->
                        episodes.filter { it.season == season && it.episode != null }.sortedBy { it.episode }
                    }
                }
                val maxEpisodes = remember(episodesBySeason) {
                    episodesBySeason.values.maxOfOrNull { it.size }?.coerceAtLeast(1) ?: 1
                }
                // One row per season, one cell per episode, coloured by rating, so a show's
                // high and low stretches can be seen at a glance.
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 44.dp, vertical = 6.dp)
                ) {
                    val labelWidth = 40.dp
                    val averageWidth = 64.dp
                    val gap = 3.dp
                    val cellWidth = ((maxWidth - labelWidth - averageWidth - 16.dp - gap * maxEpisodes) / maxEpisodes)
                        .coerceIn(8.dp, 38.dp)
                    val showNumbers = cellWidth >= 26.dp

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        seasonNumbers.forEachIndexed { index, season ->
                            val seasonEpisodes = episodesBySeason[season].orEmpty()
                            val seasonValues = seasonEpisodes.mapNotNull { episode ->
                                episode.episode?.let { ratings[season to it] }
                            }
                            val rowModifier = if (index == 0 && firstItemFocusRequester != null) {
                                Modifier.focusRequester(firstItemFocusRequester).then(upFocusModifier)
                            } else {
                                Modifier.focusRequester(seasonFocusRequesters.getValue(season))
                            }
                            Card(
                                onClick = { },
                                modifier = rowModifier,
                                shape = CardDefaults.shape(shape = RoundedCornerShape(8.dp)),
                                colors = CardDefaults.colors(
                                    containerColor = Color.Transparent,
                                    focusedContainerColor = NuvioColors.FocusBackground
                                ),
                                border = CardDefaults.border(
                                    focusedBorder = Border(
                                        border = BorderStroke(2.dp, NuvioColors.FocusRing),
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                ),
                                scale = CardDefaults.scale(focusedScale = 1f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "S$season",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = NuvioColors.TextSecondary,
                                        modifier = Modifier.width(labelWidth)
                                    )
                                    Row(
                                        modifier = Modifier.width((cellWidth + gap) * maxEpisodes),
                                        horizontalArrangement = Arrangement.spacedBy(gap)
                                    ) {
                                        seasonEpisodes.forEach { episode ->
                                            val rating = episode.episode?.let { ratings[season to it] }
                                            Box(
                                                modifier = Modifier
                                                    .size(width = cellWidth, height = 24.dp)
                                                    .background(
                                                        color = rating?.let(::ratingColor) ?: defaultChipColor,
                                                        shape = RoundedCornerShape(4.dp)
                                                    ),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (showNumbers && rating != null) {
                                                    Text(
                                                        text = String.format("%.1f", rating),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = ratingTextColor(rating),
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    Text(
                                        text = if (seasonValues.isEmpty()) {
                                            "—"
                                        } else {
                                            stringResource(
                                                R.string.ratings_season_average,
                                                String.format("%.1f", seasonValues.average())
                                            )
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = NuvioColors.TextSecondary,
                                        maxLines = 1,
                                        modifier = Modifier
                                            .padding(start = 8.dp)
                                            .width(averageWidth)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun ratingColor(value: Double): androidx.compose.ui.graphics.Color {
    return when {
        value >= 9.0 -> androidx.compose.ui.graphics.Color(0xFF186A3B)
        value >= 8.0 -> androidx.compose.ui.graphics.Color(0xFF28B463)
        value >= 7.5 -> androidx.compose.ui.graphics.Color(0xFFF4D03F)
        value >= 7.0 -> androidx.compose.ui.graphics.Color(0xFFF39C12)
        value >= 6.0 -> androidx.compose.ui.graphics.Color(0xFFE74C3C)
        else -> androidx.compose.ui.graphics.Color(0xFF633974)
    }
}

private fun ratingTextColor(value: Double): Color {
    return when {
        value >= 7.0 && value < 8.0 -> Color(0xFF1D1D1F)
        else -> Color.White
    }
}

private data class EpisodeRatingChipUi(
    val id: String,
    val episodeNumber: Int,
    val ratingText: String,
    val chipColor: Color,
    val chipTextColor: Color
)

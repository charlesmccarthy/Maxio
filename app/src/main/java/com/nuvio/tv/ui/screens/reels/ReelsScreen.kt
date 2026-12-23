package com.nuvio.tv.ui.screens.reels

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.ui.components.TrailerPlayer
import com.nuvio.tv.ui.theme.NuvioColors
import java.util.Locale

// Most trailers open with studio logos; start a little way in.
private const val TRAILER_START_MS = 6_000L

/**
 * Full-screen trailers to flick through. Up and down change the title; the buttons along
 * the bottom act on the one showing.
 */
@Composable
fun ReelsScreen(
    onNavigateToDetail: (itemId: String, itemType: String, addonBaseUrl: String?) -> Unit,
    viewModel: ReelsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val item = uiState.current
    val slide = ReelSlide(item, uiState.index)
    val openFocusRequester = remember { FocusRequester() }

    // Stop the trailer while another screen is on top.
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isResumed = true
                Lifecycle.Event.ON_PAUSE -> isResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(uiState.isLoading, uiState.feed) {
        if (!uiState.isLoading) runCatching { openFocusRequester.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) {
                    // Swallow the matching key-up so it cannot move focus either.
                    return@onPreviewKeyEvent event.key == Key.DirectionUp || event.key == Key.DirectionDown
                }
                when (event.key) {
                    Key.DirectionDown -> {
                        viewModel.next()
                        true
                    }
                    Key.DirectionUp -> {
                        viewModel.previous()
                        true
                    }
                    else -> false
                }
            }
    ) {
        // The artwork slides the way the viewer moved; the trailer fades in over it.
        AnimatedContent(
            targetState = slide,
            transitionSpec = { reelTransition(initialState, targetState) },
            label = "reelBackdrop"
        ) { current ->
            if (current.item != null) {
                AsyncImage(
                    model = current.item.backdropUrl,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(modifier = Modifier.fillMaxSize())
            }
        }

        TrailerPlayer(
            trailerUrl = uiState.trailer?.videoUrl,
            trailerAudioUrl = uiState.trailer?.audioUrl,
            isPlaying = uiState.trailer != null && isResumed,
            onEnded = { viewModel.next() },
            muted = false,
            initialSeekMs = TRAILER_START_MS,
            focusable = false,
            modifier = Modifier.fillMaxSize()
        )

        // Darkens the lower part so the text reads over any frame.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.5f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.92f)
                    )
                )
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 48.dp, end = 48.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when {
                uiState.isLoading -> Text(
                    text = stringResource(R.string.reels_loading),
                    style = MaterialTheme.typography.titleLarge,
                    color = NuvioColors.TextSecondary
                )

                item == null -> Text(
                    text = stringResource(
                        if (uiState.feed == ReelsFeed.SHORTLIST) R.string.reels_empty_shortlist else R.string.reels_empty
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    color = NuvioColors.TextSecondary
                )

                else -> AnimatedContent(
                    targetState = slide,
                    transitionSpec = { reelTransition(initialState, targetState) },
                    label = "reelInfo"
                ) { current ->
                    if (current.item != null) {
                        ReelInfo(
                            item = current.item,
                            position = current.index + 1,
                            total = uiState.items.size,
                            noTrailer = current.item.id == item.id &&
                                uiState.trailerResolved && uiState.trailer == null
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ReelButton(
                    text = stringResource(R.string.reels_open),
                    enabled = item != null,
                    primary = true,
                    modifier = Modifier.focusRequester(openFocusRequester),
                    onClick = { item?.let { onNavigateToDetail(it.id, it.apiType, null) } }
                )
                ReelButton(
                    text = stringResource(
                        if (item != null && item.id in uiState.shortlistIds) {
                            R.string.reels_shortlisted
                        } else {
                            R.string.reels_shortlist_add
                        }
                    ),
                    enabled = item != null,
                    onClick = viewModel::toggleShortlist
                )
                ReelButton(
                    text = stringResource(R.string.reels_liked_it),
                    enabled = item != null,
                    onClick = viewModel::likeCurrent
                )
                ReelButton(
                    text = stringResource(R.string.reels_not_interested),
                    enabled = item != null,
                    onClick = viewModel::hideCurrent
                )

                Spacer(modifier = Modifier.width(28.dp))

                ReelButton(
                    text = stringResource(R.string.reels_feed_library),
                    selected = uiState.feed == ReelsFeed.LIBRARY,
                    onClick = { viewModel.selectFeed(ReelsFeed.LIBRARY) }
                )
                ReelButton(
                    text = stringResource(R.string.reels_feed_for_you),
                    selected = uiState.feed == ReelsFeed.FOR_YOU,
                    onClick = { viewModel.selectFeed(ReelsFeed.FOR_YOU) }
                )
                ReelButton(
                    text = stringResource(R.string.reels_feed_shortlist, uiState.shortlistIds.size),
                    selected = uiState.feed == ReelsFeed.SHORTLIST,
                    onClick = { viewModel.selectFeed(ReelsFeed.SHORTLIST) }
                )
            }

            Text(
                text = uiState.notice?.let { (kind, title) ->
                    stringResource(
                        when (kind) {
                            ReelsNotice.LIKED -> R.string.reels_liked_notice
                            ReelsNotice.SHORTLISTED -> R.string.reels_shortlisted_notice
                        },
                        title
                    )
                } ?: stringResource(R.string.reels_hint),
                style = MaterialTheme.typography.labelMedium,
                color = NuvioColors.TextTertiary
            )
        }
    }
}

private data class ReelSlide(val item: MetaPreview?, val index: Int)

/** Moving on slides the old title up and the new one in from below; going back reverses it. */
private fun reelTransition(from: ReelSlide, to: ReelSlide): ContentTransform {
    if (from.item == null || to.item == null || from.item.id == to.item.id) {
        return fadeIn(tween(250)) togetherWith fadeOut(tween(250))
    }
    val forward = to.index >= from.index
    val spec = tween<IntOffset>(durationMillis = 420)
    return (slideInVertically(spec) { if (forward) it else -it } + fadeIn(tween(300))) togetherWith
        (slideOutVertically(spec) { if (forward) -it else it } + fadeOut(tween(300)))
}

@Composable
private fun ReelInfo(item: MetaPreview, position: Int, total: Int, noTrailer: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = item.name,
            style = MaterialTheme.typography.displaySmall,
            color = NuvioColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            item.imdbRating?.takeIf { it > 0f }?.let { rating ->
                Text(
                    text = "★ " + String.format(Locale.US, "%.1f", rating),
                    style = MaterialTheme.typography.titleMedium,
                    color = Color(0xFFF4B740)
                )
            }
            val facts = listOfNotNull(
                item.releaseInfo?.take(4)?.takeIf { it.isNotBlank() },
                item.genres.take(3).joinToString(" • ").takeIf { it.isNotBlank() }
            ).joinToString("   ")
            if (facts.isNotBlank()) {
                Text(
                    text = facts,
                    style = MaterialTheme.typography.titleMedium,
                    color = NuvioColors.TextSecondary,
                    maxLines = 1
                )
            }
            Text(
                text = stringResource(R.string.reels_position, position, total),
                style = MaterialTheme.typography.labelLarge,
                color = NuvioColors.TextTertiary
            )
            if (noTrailer) {
                Text(
                    text = stringResource(R.string.reels_no_trailer),
                    style = MaterialTheme.typography.labelLarge,
                    color = NuvioColors.TextTertiary
                )
            }
        }
        item.description?.takeIf { it.isNotBlank() }?.let { description ->
            Text(
                text = description,
                style = MaterialTheme.typography.bodyLarge,
                color = NuvioColors.TextPrimary.copy(alpha = 0.9f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(0.7f)
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ReelButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    selected: Boolean = false
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        colors = ButtonDefaults.colors(
            containerColor = when {
                primary -> Color.White
                selected -> Color.White.copy(alpha = 0.28f)
                else -> Color.White.copy(alpha = 0.12f)
            },
            contentColor = if (primary) Color.Black else NuvioColors.TextPrimary,
            focusedContainerColor = NuvioColors.Secondary,
            focusedContentColor = NuvioColors.OnSecondary
        )
    ) {
        Text(text = text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

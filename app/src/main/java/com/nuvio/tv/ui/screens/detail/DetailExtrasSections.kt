package com.nuvio.tv.ui.screens.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.tv.material3.Icon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.tmdb.TmdbKeywordTag
import com.nuvio.tv.data.repository.DetailInsights
import com.nuvio.tv.domain.model.MetaCompany
import com.nuvio.tv.ui.theme.NuvioColors
import java.util.Locale

/** A studio or network shown as a chip; [kind] is the TMDB browse kind it opens. */
data class DetailCompanyChip(val kind: String, val company: MetaCompany)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DetailChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(999.dp)
    Card(
        onClick = onClick,
        modifier = modifier,
        shape = CardDefaults.shape(shape = shape),
        colors = CardDefaults.colors(
            containerColor = NuvioColors.BackgroundCard,
            focusedContainerColor = NuvioColors.FocusBackground
        ),
        border = CardDefaults.border(
            border = Border(border = BorderStroke(1.dp, NuvioColors.Border), shape = shape),
            focusedBorder = Border(border = BorderStroke(2.dp, NuvioColors.FocusRing), shape = shape)
        ),
        scale = CardDefaults.scale(focusedScale = 1.03f)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = NuvioColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}

/** TMDB keywords as chips; picking one opens other titles carrying the same tag. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun VibeTagsSection(
    tags: List<TmdbKeywordTag>,
    restoreTagId: Int? = null,
    restoreFocusToken: Int = 0,
    onRestoreFocusHandled: () -> Unit = {},
    onTagClick: (TmdbKeywordTag) -> Unit
) {
    if (tags.isEmpty()) return

    val focusRequesters = remember(tags) { tags.associate { it.id to FocusRequester() } }

    LaunchedEffect(restoreTagId, restoreFocusToken) {
        if (restoreFocusToken <= 0 || restoreTagId == null) return@LaunchedEffect
        val target = focusRequesters[restoreTagId] ?: return@LaunchedEffect
        repeat(2) { withFrameNanos { } }
        runCatching { target.requestFocus() }
        onRestoreFocusHandled()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.detail_tags_title),
            style = MaterialTheme.typography.titleMedium,
            color = NuvioColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 48.dp)
        )
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .focusRestorer(),
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(tags, key = { it.id }) { tag ->
                DetailChip(
                    text = tag.name,
                    onClick = { onTagClick(tag) },
                    modifier = Modifier.focusRequester(focusRequesters.getValue(tag.id))
                )
            }
        }
    }
}

/** A plain facts line plus the studios and networks as compact chips. */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
fun DetailFactsSection(
    facts: List<Pair<String, String>>,
    companies: List<DetailCompanyChip>,
    restoreCompanyId: Int? = null,
    restoreFocusToken: Int = 0,
    onRestoreFocusHandled: () -> Unit = {},
    onCompanyClick: (DetailCompanyChip) -> Unit
) {
    if (facts.isEmpty() && companies.isEmpty()) return

    val focusRequesters = remember(companies) {
        companies.mapNotNull { chip -> chip.company.tmdbId?.let { it to FocusRequester() } }.toMap()
    }

    LaunchedEffect(restoreCompanyId, restoreFocusToken) {
        if (restoreFocusToken <= 0 || restoreCompanyId == null) return@LaunchedEffect
        val target = focusRequesters[restoreCompanyId] ?: return@LaunchedEffect
        repeat(2) { withFrameNanos { } }
        runCatching { target.requestFocus() }
        onRestoreFocusHandled()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 20.dp, bottom = 24.dp)
    ) {
        Text(
            text = stringResource(R.string.detail_facts_title),
            style = MaterialTheme.typography.titleLarge,
            color = NuvioColors.TextPrimary,
            modifier = Modifier.padding(horizontal = 48.dp)
        )

        if (facts.isNotEmpty()) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 48.dp, end = 48.dp, top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                facts.forEach { (label, value) ->
                    Column {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            color = NuvioColors.TextTertiary
                        )
                        Text(
                            text = value,
                            style = MaterialTheme.typography.titleSmall,
                            color = NuvioColors.TextPrimary
                        )
                    }
                }
            }
        }

        if (companies.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRestorer(),
                contentPadding = PaddingValues(horizontal = 48.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(companies, key = { "${it.kind}|${it.company.tmdbId}|${it.company.name}" }) { chip ->
                    val requester = chip.company.tmdbId?.let { focusRequesters[it] }
                    DetailChip(
                        text = chip.company.name,
                        onClick = { onCompanyClick(chip) },
                        modifier = if (requester != null) Modifier.focusRequester(requester) else Modifier
                    )
                }
            }
        }
    }
}

/** What reviewers liked, disliked and who the title suits, shown above the review cards. */
@Composable
fun ReviewDigestCard(insights: DetailInsights, modifier: Modifier = Modifier) {
    if (!insights.hasDigest) return
    val tiles = listOfNotNull(
        insights.liked?.takeIf { it.isNotBlank() }?.let {
            DigestTile(stringResource(R.string.detail_digest_liked), it, Color(0xFF3DD68C), Icons.Default.ThumbUp)
        },
        insights.disliked?.takeIf { it.isNotBlank() }?.let {
            DigestTile(stringResource(R.string.detail_digest_disliked), it, Color(0xFFF2665E), Icons.Default.ThumbDown)
        },
        insights.bestFor?.takeIf { it.isNotBlank() }?.let {
            DigestTile(stringResource(R.string.detail_digest_best_for), it, Color(0xFF6C8CFF), Icons.Default.Person)
        }
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp)
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        tiles.forEach { tile ->
            val shape = RoundedCornerShape(16.dp)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(shape)
                    .background(Color(0xD914161C))
                    .background(
                        Brush.verticalGradient(listOf(tile.color.copy(alpha = 0.24f), Color.Transparent))
                    )
                    .border(1.dp, tile.color.copy(alpha = 0.35f), shape)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .background(tile.color, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = tile.icon,
                            contentDescription = null,
                            tint = Color(0xFF101114),
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Text(
                        text = tile.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = tile.color
                    )
                }
                Text(
                    text = tile.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioColors.TextPrimary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private data class DigestTile(
    val label: String,
    val text: String,
    val color: Color,
    val icon: ImageVector
)

/** "$45M", "$1.2B", "$850K". */
fun formatMoneyShort(amount: Long): String = when {
    amount >= 1_000_000_000L -> String.format(Locale.US, "$%.1fB", amount / 1_000_000_000.0)
    amount >= 1_000_000L -> String.format(Locale.US, "$%.0fM", amount / 1_000_000.0)
    amount >= 1_000L -> String.format(Locale.US, "$%.0fK", amount / 1_000.0)
    else -> "$$amount"
}

/** "English" for "en"; the code itself when the language is unknown. */
fun languageDisplayName(code: String): String {
    val name = Locale(code).getDisplayLanguage(Locale.ENGLISH)
    return if (name.isBlank() || name.equals(code, ignoreCase = true)) code.uppercase(Locale.US) else name
}

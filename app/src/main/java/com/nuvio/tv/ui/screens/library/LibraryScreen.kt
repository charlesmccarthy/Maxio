package com.nuvio.tv.ui.screens.library

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.focusable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.domain.model.LibrarySourceMode
import com.nuvio.tv.domain.model.TraktListPrivacy
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.GridContentCard
import com.nuvio.tv.ui.components.NetflixStyleRow
import com.nuvio.tv.ui.components.PosterCardDefaults
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioColors
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.formatAddonTypeLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.android.awaitFrame
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R

private const val KEY_REPEAT_THROTTLE_MS = 80L

@Composable
private fun localizedTypeLabel(key: String): String = when (key.lowercase()) {
    LibraryTypeTab.ALL_KEY -> stringResource(R.string.library_type_all)
    "movie" -> stringResource(R.string.type_movie)
    "series" -> stringResource(R.string.type_series)
    else -> formatAddonTypeLabel(key)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel = hiltViewModel(),
    showBuiltInHeader: Boolean = true,
    onNavigateToDetail: (String, String, String?) -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var expandedPicker by remember { mutableStateOf<String?>(null) }
    val primaryFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val rowFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    var pendingPrimaryFocus by remember { mutableStateOf(true) }
    var lastFocusedRowKey by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedRowIndices by rememberSaveable { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var restoreRowFocusNonce by rememberSaveable { mutableStateOf(0) }
    val posterCardStyle = PosterCardDefaults.Style

    val lifecycleOwner = LocalLifecycleOwner.current
    val isGridView = uiState.viewMode == LibraryViewMode.GRID
    // Lazy-list items before the content: header, selectors, filters (+ Trakt actions).
    val contentBaseOffset = 3 + if (uiState.sourceMode == LibrarySourceMode.TRAKT) 1 else 0
    val rowIndicesByKey = remember(contentBaseOffset, uiState.groupedRows) {
        uiState.groupedRows.mapIndexed { index, group -> group.key to (index + contentBaseOffset) }.toMap()
    }
    val gridFocusRequester = remember { FocusRequester() }
    var lastFocusedGridIndex by rememberSaveable { mutableStateOf(-1) }
    var gridColumns by remember { mutableStateOf(0) }
    val hasSavedRowFocusTarget = if (isGridView) {
        lastFocusedGridIndex in uiState.visibleItems.indices
    } else {
        lastFocusedRowKey != null && rowIndicesByKey.containsKey(lastFocusedRowKey)
    }

    // Read through updated state so moving around the grid doesn't re-register the observer
    // (a fresh observer replays ON_RESUME, which would re-trigger the focus restore).
    val latestGridIndex by rememberUpdatedState(lastFocusedGridIndex)
    DisposableEffect(lifecycleOwner, lastFocusedRowKey, uiState.groupedRows, isGridView) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onScreenEntered()
                val hasTarget = if (isGridView) {
                    latestGridIndex >= 0
                } else {
                    !lastFocusedRowKey.isNullOrBlank() && uiState.groupedRows.isNotEmpty()
                }
                if (hasTarget) {
                    restoreRowFocusNonce += 1
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(uiState.isLoading) {
        if (uiState.isLoading) {
            pendingPrimaryFocus = true
        }
    }

    LaunchedEffect(uiState.isLoading, uiState.sourceMode, uiState.listTabs.size, hasSavedRowFocusTarget) {
        if (!uiState.isLoading && pendingPrimaryFocus && !hasSavedRowFocusTarget) {
            var focused = runCatching { primaryFocusRequester.requestFocus() }.isSuccess
            if (!focused) {
                delay(16)
                runCatching { primaryFocusRequester.requestFocus() }
            }
            pendingPrimaryFocus = false
        }
    }

    // Grid view: bring the last focused poster back into view and focus it when returning.
    LaunchedEffect(restoreRowFocusNonce, isGridView, gridColumns, uiState.visibleItems.size) {
        if (!isGridView || gridColumns <= 0) return@LaunchedEffect
        if (!pendingPrimaryFocus && restoreRowFocusNonce == 0) return@LaunchedEffect
        val targetIndex = lastFocusedGridIndex
        if (targetIndex !in uiState.visibleItems.indices) return@LaunchedEffect
        // +1 skips the title-count line that sits above the grid.
        listState.scrollToItem(contentBaseOffset + 1 + targetIndex / gridColumns)
        repeat(2) { awaitFrame() }
        runCatching { gridFocusRequester.requestFocus() }
        pendingPrimaryFocus = false
    }

    LaunchedEffect(restoreRowFocusNonce, rowIndicesByKey, lastFocusedRowKey, isGridView) {
        if (isGridView) return@LaunchedEffect
        val targetKey = lastFocusedRowKey ?: return@LaunchedEffect
        val rowIndex = rowIndicesByKey[targetKey] ?: return@LaunchedEffect
        listState.scrollToItem(rowIndex)
        repeat(2) { awaitFrame() }
        runCatching { rowFocusRequesters.getOrPut(targetKey) { FocusRequester() }.requestFocus() }
        pendingPrimaryFocus = false
    }

    if (uiState.isLoading) {
        val loadingFocusRequester = remember { FocusRequester() }
        LaunchedEffect(uiState.isLoading) {
            loadingFocusRequester.requestFocus()
        }

        Box(
            modifier = Modifier
                .fillMaxSize(),
            contentAlignment = androidx.compose.ui.Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(loadingFocusRequester)
                    .focusable()
            )
            Column(
                horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                LoadingIndicator()
                Text(
                    text = stringResource(R.string.library_syncing),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioColors.TextSecondary
                )
            }
        }
        return
    }

    val lastKeyRepeatTime = remember { longArrayOf(0L) }
    val groupedRows = uiState.groupedRows
    val gridSpacing = 12.dp
    val gridHorizontalPadding = 48.dp

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val columns = remember(maxWidth, posterCardStyle.width) {
        val usable = maxWidth - gridHorizontalPadding * 2 + gridSpacing
        (usable / (posterCardStyle.width + gridSpacing)).toInt().coerceAtLeast(1)
    }
    LaunchedEffect(columns) { gridColumns = columns }
    val gridRows = remember(uiState.visibleItems, columns, isGridView) {
        if (isGridView) uiState.visibleItems.chunked(columns) else emptyList()
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                if (native.action == AndroidKeyEvent.ACTION_DOWN && native.repeatCount > 0) {
                    val now = System.currentTimeMillis()
                    if (now - lastKeyRepeatTime[0] < KEY_REPEAT_THROTTLE_MS) {
                        return@onPreviewKeyEvent true
                    }
                    lastKeyRepeatTime[0] = now
                }
                false
            },
        contentPadding = PaddingValues(top = 24.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        item(key = "header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.library_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = if (showBuiltInHeader) NuvioColors.TextPrimary else Color.Transparent,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.5.sp
                )
                Text(
                    text = if (uiState.sourceMode == LibrarySourceMode.TRAKT) "TRAKT" else stringResource(R.string.library_source_local),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (showBuiltInHeader) NuvioColors.TextTertiary else Color.Transparent,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 2.sp
                )
            }
        }

        item(key = "selectors") {
            Box(modifier = Modifier.padding(horizontal = 48.dp)) {
                LibrarySelectorsRow(
                    sourceMode = uiState.sourceMode,
                    listTabs = uiState.listTabs,
                    typeTabs = uiState.availableTypeTabs,
                    sortOptions = uiState.availableSortOptions,
                    selectedListKey = uiState.selectedListKey,
                    selectedTypeTab = uiState.selectedTypeTab,
                    selectedSortOption = uiState.selectedSortOption,
                    primaryFocusRequester = primaryFocusRequester,
                    expandedPicker = expandedPicker,
                    onExpandedChange = { picker, shouldExpand ->
                        expandedPicker = if (shouldExpand) picker else null
                    },
                    viewMode = uiState.viewMode,
                    onSelectList = { key ->
                        lastFocusedGridIndex = -1
                        viewModel.onSelectListTab(key)
                        expandedPicker = null
                    },
                    onSelectType = { type ->
                        lastFocusedGridIndex = -1
                        viewModel.onSelectTypeTab(type)
                        expandedPicker = null
                    },
                    onSelectSort = { sort ->
                        lastFocusedGridIndex = -1
                        viewModel.onSelectSortOption(sort)
                        expandedPicker = null
                    },
                    onSelectViewMode = { mode ->
                        lastFocusedGridIndex = -1
                        viewModel.onSelectViewMode(mode)
                        expandedPicker = null
                    }
                )
            }
        }

        item(key = "filters") {
            Box(modifier = Modifier.padding(horizontal = 48.dp)) {
                LibraryFiltersRow(
                    genres = uiState.availableGenres,
                    decades = uiState.availableDecades,
                    selectedGenres = uiState.selectedGenres,
                    selectedDecades = uiState.selectedDecades,
                    selectedRatingBands = uiState.selectedRatingBands,
                    expandedPicker = expandedPicker,
                    onExpandedChange = { picker, shouldExpand ->
                        expandedPicker = if (shouldExpand) picker else null
                    },
                    // These menus stay open so several values can be ticked; Back closes them.
                    onToggleGenre = { genre ->
                        lastFocusedGridIndex = -1
                        viewModel.onToggleGenre(genre)
                    },
                    onToggleDecade = { decade ->
                        lastFocusedGridIndex = -1
                        viewModel.onToggleDecade(decade)
                    },
                    onToggleRatingBand = { band ->
                        lastFocusedGridIndex = -1
                        viewModel.onToggleRatingBand(band)
                    }
                )
            }
        }

        if (uiState.sourceMode == LibrarySourceMode.TRAKT) {
            item(key = "actions") {
                Box(modifier = Modifier.padding(horizontal = 48.dp)) {
                    LibraryActionsRow(
                        pending = uiState.pendingOperation,
                        isSyncing = uiState.isSyncing,
                        onManageLists = viewModel::onOpenManageLists,
                        onRefresh = viewModel::onRefresh
                    )
                }
            }
        }

        if (uiState.visibleItems.isEmpty()) {
            item(key = "empty") {
                val selectedTypeLabel = uiState.selectedTypeTab?.let { localizedTypeLabel(it.key) }?.lowercase() ?: stringResource(R.string.library_type_items)
                val title = when (uiState.sourceMode) {
                    LibrarySourceMode.LOCAL -> stringResource(R.string.library_empty_local_title, selectedTypeLabel)
                    LibrarySourceMode.TRAKT -> stringResource(R.string.library_empty_trakt_title, selectedTypeLabel)
                }
                val subtitle = when (uiState.sourceMode) {
                    LibrarySourceMode.LOCAL -> stringResource(R.string.library_empty_local_subtitle)
                    LibrarySourceMode.TRAKT -> stringResource(R.string.library_empty_trakt_subtitle)
                }
                val filtersActive = uiState.selectedGenres.isNotEmpty() ||
                    uiState.selectedDecades.isNotEmpty() ||
                    uiState.selectedRatingBands.isNotEmpty()
                EmptyScreenState(
                    title = if (filtersActive) stringResource(R.string.library_empty_filtered_title) else title,
                    subtitle = if (filtersActive) stringResource(R.string.library_empty_filtered_subtitle) else subtitle,
                    icon = Icons.Default.BookmarkBorder
                )
            }
        }

        if (isGridView && uiState.visibleItems.isNotEmpty()) {
            item(key = "grid_count") {
                Text(
                    text = stringResource(R.string.library_grid_count, uiState.visibleItems.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = NuvioColors.TextTertiary,
                    modifier = Modifier.padding(horizontal = gridHorizontalPadding)
                )
            }
            items(gridRows.size, key = { rowIndex -> "grid_row_$rowIndex" }) { rowIndex ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = gridHorizontalPadding),
                    horizontalArrangement = Arrangement.spacedBy(gridSpacing)
                ) {
                    gridRows[rowIndex].forEachIndexed { columnIndex, entry ->
                        val itemIndex = rowIndex * columns + columnIndex
                        val preview = remember(entry) { entry.toMetaPreview() }
                        GridContentCard(
                            item = preview,
                            posterCardStyle = posterCardStyle,
                            focusRequester = if (itemIndex == lastFocusedGridIndex) gridFocusRequester else null,
                            onFocused = { lastFocusedGridIndex = itemIndex },
                            onClick = {
                                onNavigateToDetail(preview.id, preview.rawType, entry.addonBaseUrl)
                            }
                        )
                    }
                }
            }
        }

        items(if (isGridView) emptyList() else groupedRows, key = { it.key }) { group ->
            NetflixStyleRow(
                title = group.title,
                subtitle = group.subtitle,
                items = group.items.map { it.toMetaPreview() },
                onItemClick = { item ->
                    viewModel.storeActiveTrailer(item)
                    val entry = group.items.firstOrNull { it.id == item.id }
                    onNavigateToDetail(item.id, item.rawType, entry?.addonBaseUrl)
                },
                posterCardStyle = posterCardStyle,
                trailerPreviewUrls = viewModel.trailerPreviewUrls,
                trailerPreviewAudioUrls = viewModel.trailerPreviewAudioUrls,
                logoOverrides = viewModel.logoUrls,
                trailerEnabled = viewModel.trailerEnabled,
                trailerMuted = viewModel.trailerMuted,
                onRequestTrailerPreview = { item -> viewModel.requestTrailerPreview(item) },
                onItemFocus = { item -> viewModel.requestLogo(item) },
                focusRequester = rowFocusRequesters.getOrPut(group.key) { FocusRequester() },
                initialSelectedIndex = selectedRowIndices[group.key] ?: 0,
                onSelectedIndexChange = { selectedIndex ->
                    val currentIndex = selectedRowIndices[group.key]
                    if (currentIndex != selectedIndex) {
                        selectedRowIndices = selectedRowIndices + (group.key to selectedIndex)
                    }
                },
                onRowFocused = {
                    lastFocusedRowKey = group.key
                },
                onTrailerProgressChanged = { itemId, positionMs ->
                    viewModel.onTrailerProgressChanged(itemId, positionMs)
                }
            )
        }

        item(key = "spacer") { Spacer(modifier = Modifier.height(8.dp)) }
    }
    }

    if (uiState.showManageDialog && uiState.sourceMode == LibrarySourceMode.TRAKT) {
        ManageListsDialog(
            tabs = uiState.listTabs,
            selectedKey = uiState.manageSelectedListKey,
            errorMessage = uiState.errorMessage,
            pending = uiState.pendingOperation,
            onSelect = viewModel::onSelectManageList,
            onCreate = viewModel::onStartCreateList,
            onEdit = viewModel::onStartEditList,
            onMoveUp = viewModel::onMoveSelectedListUp,
            onMoveDown = viewModel::onMoveSelectedListDown,
            onDelete = { showDeleteConfirm = true },
            onDismiss = viewModel::onCloseManageLists
        )
    }

    if (showDeleteConfirm) {
        ConfirmDeleteDialog(
            pending = uiState.pendingOperation,
            onConfirm = {
                showDeleteConfirm = false
                viewModel.onDeleteSelectedList()
            },
            onCancel = { showDeleteConfirm = false }
        )
    }

    val listEditor = uiState.listEditorState
    if (listEditor != null && uiState.showManageDialog) {
        ListEditorDialog(
            state = listEditor,
            pending = uiState.pendingOperation,
            onNameChanged = viewModel::onUpdateEditorName,
            onDescriptionChanged = viewModel::onUpdateEditorDescription,
            onPrivacyChanged = viewModel::onUpdateEditorPrivacy,
            onSave = viewModel::onSubmitEditor,
            onCancel = viewModel::onCancelEditor
        )
    }

    val transientMessage = uiState.transientMessage
    if (!transientMessage.isNullOrBlank()) {
        Box(
            modifier = Modifier
                .fillMaxSize(),
            contentAlignment = androidx.compose.ui.Alignment.TopCenter
        ) {
            Text(
                text = transientMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioColors.TextPrimary,
                modifier = Modifier
                    .padding(top = 24.dp)
                    .background(NuvioColors.BackgroundElevated, RoundedCornerShape(10.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LibrarySelectorsRow(
    sourceMode: LibrarySourceMode,
    listTabs: List<LibraryListTab>,
    typeTabs: List<LibraryTypeTab>,
    sortOptions: List<LibrarySortOption>,
    selectedListKey: String?,
    selectedTypeTab: LibraryTypeTab?,
    selectedSortOption: LibrarySortOption,
    primaryFocusRequester: FocusRequester,
    expandedPicker: String?,
    onExpandedChange: (String, Boolean) -> Unit,
    viewMode: LibraryViewMode,
    onSelectList: (String) -> Unit,
    onSelectType: (LibraryTypeTab) -> Unit,
    onSelectSort: (LibrarySortOption) -> Unit,
    onSelectViewMode: (LibraryViewMode) -> Unit
) {
    val selectedListLabel = listTabs.firstOrNull { it.key == selectedListKey }?.title ?: "Select"
    val selectedTypeLabel = selectedTypeTab?.let { localizedTypeLabel(it.key) } ?: stringResource(R.string.library_type_all)
    val selectedSortLabel = stringResource(selectedSortOption.labelResId)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (sourceMode == LibrarySourceMode.TRAKT) {
            LibraryDropdownPicker(
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(primaryFocusRequester),
                title = stringResource(R.string.library_filter_list),
                value = selectedListLabel,
                selectedValue = selectedListKey,
                expanded = expandedPicker == "list",
                options = listTabs.map { LibraryOption(it.title, it.key) },
                onExpandedChange = { onExpandedChange("list", it) },
                onSelect = { onSelectList(it.value) }
            )
        }

        LibraryDropdownPicker(
            modifier = if (sourceMode == LibrarySourceMode.TRAKT) {
                Modifier.weight(1f)
            } else {
                Modifier
                    .weight(1f)
                    .focusRequester(primaryFocusRequester)
            },
            title = stringResource(R.string.library_filter_type),
            value = selectedTypeLabel,
            selectedValue = selectedTypeTab?.key,
            expanded = expandedPicker == "type",
            options = typeTabs.map { LibraryOption(localizedTypeLabel(it.key), it.key) },
            onExpandedChange = { onExpandedChange("type", it) },
            onSelect = { option ->
                typeTabs.firstOrNull { it.key == option.value }?.let(onSelectType)
            }
        )

        if (sortOptions.isNotEmpty()) {
            LibraryDropdownPicker(
                modifier = Modifier
                    .weight(1f),
                title = stringResource(R.string.library_filter_sort),
                value = selectedSortLabel,
                selectedValue = selectedSortOption.key,
                expanded = expandedPicker == "sort",
                options = sortOptions.map { LibraryOption(stringResource(it.labelResId), it.key) },
                onExpandedChange = { onExpandedChange("sort", it) },
                onSelect = { option ->
                    sortOptions.firstOrNull { it.key == option.value }?.let(onSelectSort)
                }
            )
        }

        LibraryDropdownPicker(
            modifier = Modifier.weight(1f),
            title = stringResource(R.string.library_filter_view),
            value = stringResource(viewMode.labelResId),
            selectedValue = viewMode.key,
            expanded = expandedPicker == "view",
            options = LibraryViewMode.entries.map { LibraryOption(stringResource(it.labelResId), it.key) },
            onExpandedChange = { onExpandedChange("view", it) },
            onSelect = { option -> onSelectViewMode(LibraryViewMode.fromKey(option.value)) }
        )
    }
}

@Composable
private fun LibraryFiltersRow(
    genres: List<String>,
    decades: List<Int>,
    selectedGenres: Set<String>,
    selectedDecades: Set<Int>,
    selectedRatingBands: Set<LibraryRatingBand>,
    expandedPicker: String?,
    onExpandedChange: (String, Boolean) -> Unit,
    onToggleGenre: (String?) -> Unit,
    onToggleDecade: (Int?) -> Unit,
    onToggleRatingBand: (LibraryRatingBand?) -> Unit
) {
    val anyLabel = stringResource(R.string.library_filter_any)
    val anyOption = LibraryOption(anyLabel, "")
    val genreOptions = genres.map { LibraryOption(it, it) }
    val ratingOptions = LibraryRatingBand.entries.map { band ->
        val label = when (band) {
            LibraryRatingBand.EIGHT_PLUS -> stringResource(R.string.library_filter_rating_min, "8")
            LibraryRatingBand.UNDER_FIVE -> stringResource(R.string.library_filter_rating_under, "5")
            else -> stringResource(
                R.string.library_filter_rating_range,
                band.min.toInt().toString(),
                "${band.min.toInt()}.9"
            )
        }
        LibraryOption(label, band.key)
    }
    val decadeOptions = decades.map { decade ->
        LibraryOption(stringResource(R.string.library_filter_decade_value, decade), decade.toString())
    }

    @Composable
    fun summary(options: List<LibraryOption>, selected: Set<String>): String {
        val labels = options.filter { it.value in selected }.map { it.label }
        return when {
            labels.isEmpty() -> anyLabel
            labels.size <= 2 -> labels.joinToString(", ")
            else -> stringResource(R.string.library_filter_selected_count, labels.size)
        }
    }

    val selectedRatingKeys = selectedRatingBands.mapTo(mutableSetOf()) { it.key }
    val selectedDecadeKeys = selectedDecades.mapTo(mutableSetOf()) { it.toString() }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        LibraryDropdownPicker(
            modifier = Modifier.weight(1f),
            title = stringResource(R.string.library_filter_genre),
            value = summary(genreOptions, selectedGenres),
            selectedValue = null,
            selectedValues = selectedGenres.ifEmpty { setOf("") },
            expanded = expandedPicker == "genre",
            options = listOf(anyOption) + genreOptions,
            onExpandedChange = { onExpandedChange("genre", it) },
            onSelect = { option -> onToggleGenre(option.value.ifBlank { null }) }
        )

        LibraryDropdownPicker(
            modifier = Modifier.weight(1f),
            title = stringResource(R.string.library_filter_rating),
            value = summary(ratingOptions, selectedRatingKeys),
            selectedValue = null,
            selectedValues = selectedRatingKeys.ifEmpty { setOf("") },
            expanded = expandedPicker == "rating",
            options = listOf(anyOption) + ratingOptions,
            onExpandedChange = { onExpandedChange("rating", it) },
            onSelect = { option -> onToggleRatingBand(LibraryRatingBand.fromKey(option.value)) }
        )

        LibraryDropdownPicker(
            modifier = Modifier.weight(1f),
            title = stringResource(R.string.library_filter_decade),
            value = summary(decadeOptions, selectedDecadeKeys),
            selectedValue = null,
            selectedValues = selectedDecadeKeys.ifEmpty { setOf("") },
            expanded = expandedPicker == "decade",
            options = listOf(anyOption) + decadeOptions,
            onExpandedChange = { onExpandedChange("decade", it) },
            onSelect = { option -> onToggleDecade(option.value.toIntOrNull()) }
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LibraryDropdownPicker(
    modifier: Modifier = Modifier,
    title: String,
    value: String,
    selectedValue: String?,
    selectedValues: Set<String>? = null,
    expanded: Boolean,
    options: List<LibraryOption>,
    onExpandedChange: (Boolean) -> Unit,
    onSelect: (LibraryOption) -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    var anchorSize by remember { mutableStateOf(IntSize.Zero) }
    var focusedOptionValue by remember(expanded) { mutableStateOf<String?>(null) }

    Box(modifier = modifier) {
        Card(
            onClick = { onExpandedChange(!expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { anchorSize = it }
                .onFocusChanged { isFocused = it.isFocused },
            shape = CardDefaults.shape(shape = RoundedCornerShape(14.dp)),
            colors = CardDefaults.colors(
                containerColor = NuvioColors.BackgroundCard,
                focusedContainerColor = NuvioColors.FocusBackground
            ),
            border = CardDefaults.border(
                border = androidx.tv.material3.Border(
                    border = BorderStroke(1.dp, NuvioColors.Border),
                    shape = RoundedCornerShape(14.dp)
                ),
                focusedBorder = androidx.tv.material3.Border(
                    border = BorderStroke(2.dp, NuvioColors.FocusRing),
                    shape = RoundedCornerShape(14.dp)
                )
            ),
            scale = CardDefaults.scale(
                focusedScale = 1.0f,
                pressedScale = 1.0f
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    color = NuvioColors.TextTertiary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = value,
                        style = MaterialTheme.typography.titleMedium,
                        color = NuvioColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = if (expanded) "Collapse $title" else "Expand $title",
                        tint = if (isFocused) NuvioColors.FocusRing else NuvioColors.TextSecondary
                    )
                }
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                focusedOptionValue = null
                onExpandedChange(false)
            },
            modifier = Modifier
                .width(with(LocalDensity.current) { anchorSize.width.toDp() })
                .heightIn(max = 320.dp),
            shape = RoundedCornerShape(14.dp),
            containerColor = NuvioColors.BackgroundCard,
            tonalElevation = 0.dp,
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, NuvioColors.Border)
        ) {
            options.forEach { option ->
                val isSelected = selectedValues?.contains(option.value) ?: (option.value == selectedValue)
                val isOptionFocused = option.value == focusedOptionValue
                val itemTextColor = when {
                    isOptionFocused -> NuvioColors.OnSecondary
                    isSelected -> NuvioColors.TextPrimary
                    else -> NuvioColors.TextPrimary
                }
                val itemBackgroundColor = when {
                    isOptionFocused -> NuvioColors.Secondary
                    isSelected -> NuvioColors.FocusBackground
                    else -> Color.Transparent
                }

                DropdownMenuItem(
                    modifier = Modifier
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                        .background(
                            color = itemBackgroundColor,
                            shape = RoundedCornerShape(10.dp)
                        )
                        .onFocusChanged { state ->
                            val hasFocus = state.isFocused || state.hasFocus
                            focusedOptionValue = when {
                                hasFocus -> option.value
                                focusedOptionValue == option.value -> null
                                else -> focusedOptionValue
                            }
                        },
                    text = {
                        Text(
                            text = option.label,
                            color = itemTextColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    trailingIcon = if (selectedValues != null && isSelected) {
                        {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = itemTextColor
                            )
                        }
                    } else {
                        null
                    },
                    onClick = { onSelect(option) },
                    colors = MenuDefaults.itemColors(
                        textColor = itemTextColor,
                        disabledTextColor = NuvioColors.TextDisabled
                    )
                )
            }
        }
    }
}

private data class LibraryOption(
    val label: String,
    val value: String
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LibraryActionsRow(
    pending: Boolean,
    isSyncing: Boolean,
    onManageLists: () -> Unit,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Button(
            onClick = onManageLists,
            enabled = !pending && !isSyncing,
            colors = ButtonDefaults.colors(
                containerColor = NuvioColors.BackgroundCard,
                contentColor = NuvioColors.TextPrimary
            )
        ) {
            Text(stringResource(R.string.library_manage_lists))
        }
        Button(
            onClick = onRefresh,
            enabled = !pending && !isSyncing,
            colors = ButtonDefaults.colors(
                containerColor = NuvioColors.BackgroundCard,
                contentColor = NuvioColors.TextPrimary
            )
        ) {
            Text(if (isSyncing) "Syncing..." else "Sync")
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ManageListsDialog(
    tabs: List<LibraryListTab>,
    selectedKey: String?,
    errorMessage: String?,
    pending: Boolean,
    onSelect: (String) -> Unit,
    onCreate: () -> Unit,
    onEdit: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val personalTabs = remember(tabs) { tabs.filter { it.type == LibraryListTab.Type.PERSONAL } }
    val firstFocusRequester = remember { FocusRequester() }
    val closeFocusRequester = remember { FocusRequester() }

    LaunchedEffect(personalTabs.size) {
        val target = if (personalTabs.isNotEmpty()) firstFocusRequester else closeFocusRequester
        val focused = runCatching { target.requestFocus() }.isSuccess
        if (!focused) {
            delay(16)
            runCatching { target.requestFocus() }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Box(
            modifier = Modifier
                .width(620.dp)
                .background(NuvioColors.BackgroundElevated, RoundedCornerShape(16.dp))
                .padding(24.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    text = stringResource(R.string.library_manage_trakt_lists),
                    style = MaterialTheme.typography.titleLarge,
                    color = NuvioColors.TextPrimary
                )

                if (errorMessage != null) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFFFB6B6)
                    )
                }

                if (personalTabs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.library_no_lists),
                        style = MaterialTheme.typography.bodyMedium,
                        color = NuvioTheme.extendedColors.textSecondary
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(personalTabs, key = { it.key }) { tab ->
                            val selected = tab.key == selectedKey
                            Button(
                                onClick = { onSelect(tab.key) },
                                enabled = !pending,
                                modifier = if (tab.key == personalTabs.firstOrNull()?.key) {
                                    Modifier
                                        .fillMaxWidth()
                                        .focusRequester(firstFocusRequester)
                                } else {
                                    Modifier.fillMaxWidth()
                                },
                                colors = ButtonDefaults.colors(
                                    containerColor = if (selected) NuvioColors.FocusBackground else NuvioColors.BackgroundCard,
                                    contentColor = NuvioColors.TextPrimary
                                )
                            ) {
                                Text(
                                    text = tab.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onCreate,
                        enabled = !pending,
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioColors.BackgroundCard,
                            contentColor = NuvioColors.TextPrimary
                        )
                    ) { Text(stringResource(R.string.library_list_create)) }
                    Button(
                        onClick = onEdit,
                        enabled = !pending && selectedKey != null,
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioColors.BackgroundCard,
                            contentColor = NuvioColors.TextPrimary
                        )
                    ) { Text(stringResource(R.string.library_list_edit)) }
                    Button(
                        onClick = onMoveUp,
                        enabled = !pending && selectedKey != null,
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioColors.BackgroundCard,
                            contentColor = NuvioColors.TextPrimary
                        )
                    ) { Text(stringResource(R.string.library_list_move_up)) }
                    Button(
                        onClick = onMoveDown,
                        enabled = !pending && selectedKey != null,
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioColors.BackgroundCard,
                            contentColor = NuvioColors.TextPrimary
                        )
                    ) { Text(stringResource(R.string.library_list_move_down)) }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onDelete,
                        enabled = !pending && selectedKey != null,
                        colors = ButtonDefaults.colors(
                            containerColor = Color(0xFF4A2323),
                            contentColor = NuvioColors.TextPrimary
                        )
                    ) { Text(stringResource(R.string.library_list_delete)) }
                    Button(
                        onClick = onDismiss,
                        enabled = !pending,
                        modifier = Modifier.focusRequester(closeFocusRequester),
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioColors.BackgroundCard,
                            contentColor = NuvioColors.TextPrimary
                        )
                    ) { Text(stringResource(R.string.library_list_close)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ListEditorDialog(
    state: LibraryListEditorState,
    pending: Boolean,
    onNameChanged: (String) -> Unit,
    onDescriptionChanged: (String) -> Unit,
    onPrivacyChanged: (TraktListPrivacy) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit
) {
    val nameFocusRequester = remember { FocusRequester() }
    val descriptionFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    var nameEditing by remember { mutableStateOf(false) }
    var descriptionEditing by remember { mutableStateOf(false) }

    fun isSelectKey(keyCode: Int): Boolean {
        return keyCode == AndroidKeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == AndroidKeyEvent.KEYCODE_ENTER ||
            keyCode == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER
    }

    LaunchedEffect(Unit) {
        nameFocusRequester.requestFocus()
    }

    NuvioDialog(
        onDismiss = onCancel,
        title = if (state.mode == LibraryListEditorState.Mode.CREATE) "Create List" else "Edit List",
        width = 560.dp
    ) {
        androidx.compose.material3.OutlinedTextField(
            value = state.name,
            onValueChange = onNameChanged,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(nameFocusRequester)
                .onFocusChanged {
                    if (!it.isFocused) {
                        nameEditing = false
                    }
                }
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    if (native.action == AndroidKeyEvent.ACTION_DOWN && isSelectKey(native.keyCode)) {
                        nameEditing = true
                        descriptionEditing = false
                        keyboardController?.show()
                    }
                    false
                },
            enabled = !pending,
            readOnly = !nameEditing,
            singleLine = true,
            maxLines = 1,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(
                onDone = {
                    nameEditing = false
                    keyboardController?.hide()
                }
            ),
            label = { androidx.compose.material3.Text(stringResource(R.string.library_list_name_label)) },
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                focusedTextColor = NuvioColors.TextPrimary,
                unfocusedTextColor = NuvioColors.TextPrimary,
                focusedContainerColor = NuvioColors.BackgroundCard,
                unfocusedContainerColor = NuvioColors.BackgroundCard,
                focusedBorderColor = NuvioColors.FocusRing,
                unfocusedBorderColor = NuvioColors.Border,
                focusedLabelColor = NuvioColors.TextSecondary,
                unfocusedLabelColor = NuvioColors.TextTertiary,
                cursorColor = NuvioColors.FocusRing
            )
        )

        androidx.compose.material3.OutlinedTextField(
            value = state.description,
            onValueChange = onDescriptionChanged,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(descriptionFocusRequester)
                .onFocusChanged {
                    if (!it.isFocused) {
                        descriptionEditing = false
                    }
                }
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    if (native.action == AndroidKeyEvent.ACTION_DOWN && isSelectKey(native.keyCode)) {
                        descriptionEditing = true
                        nameEditing = false
                        keyboardController?.show()
                    }
                    false
                },
            enabled = !pending,
            readOnly = !descriptionEditing,
            minLines = 3,
            maxLines = 5,
            label = { androidx.compose.material3.Text(stringResource(R.string.library_list_description_label)) },
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                focusedTextColor = NuvioColors.TextPrimary,
                unfocusedTextColor = NuvioColors.TextPrimary,
                focusedContainerColor = NuvioColors.BackgroundCard,
                unfocusedContainerColor = NuvioColors.BackgroundCard,
                focusedBorderColor = NuvioColors.FocusRing,
                unfocusedBorderColor = NuvioColors.Border,
                focusedLabelColor = NuvioColors.TextSecondary,
                unfocusedLabelColor = NuvioColors.TextTertiary,
                cursorColor = NuvioColors.FocusRing
            )
        )

        Text(
            text = stringResource(R.string.library_list_privacy),
            style = MaterialTheme.typography.bodyMedium,
            color = NuvioTheme.extendedColors.textSecondary
        )

        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(TraktListPrivacy.entries.toList(), key = { it.name }) { privacy ->
                val selected = privacy == state.privacy
                Button(
                    onClick = { onPrivacyChanged(privacy) },
                    enabled = !pending,
                    colors = ButtonDefaults.colors(
                        containerColor = if (selected) NuvioColors.FocusBackground else NuvioColors.BackgroundCard,
                        contentColor = NuvioColors.TextPrimary
                    )
                ) {
                    Text(privacy.apiValue.replaceFirstChar { it.uppercase() })
                }
            }
        }

        Button(
            onClick = onSave,
            enabled = !pending,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = NuvioColors.BackgroundCard,
                contentColor = NuvioColors.TextPrimary
            )
        ) {
            Text(if (pending) "Saving..." else "Save")
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConfirmDeleteDialog(
    pending: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    NuvioDialog(
        onDismiss = onCancel,
        title = stringResource(R.string.library_delete_title),
        subtitle = stringResource(R.string.library_delete_subtitle),
        width = 420.dp
    ) {
        Button(
            onClick = onConfirm,
            enabled = !pending,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = Color(0xFF4A2323),
                contentColor = NuvioColors.TextPrimary
            )
        ) {
            Text(stringResource(R.string.library_list_delete))
        }
    }
}

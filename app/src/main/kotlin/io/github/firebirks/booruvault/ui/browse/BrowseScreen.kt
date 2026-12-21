package io.github.firebirks.booruvault.ui.browse

import io.github.firebirks.booruvault.net.TorState
import java.util.UUID
import androidx.compose.material.icons.outlined.BookmarkAdd
import io.github.firebirks.booruvault.vault.TagCollection
import io.github.firebirks.booruvault.vault.TagQuery
import io.github.firebirks.booruvault.ui.vault.CollectionDialog
import androidx.compose.ui.platform.LocalResources
import io.github.firebirks.booruvault.ui.common.problemText
import io.github.firebirks.booruvault.R
import io.github.firebirks.booruvault.net.isPlainHttp
import io.github.firebirks.booruvault.net.withScheme
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.itemsIndexed
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.Gif
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.firebirks.booruvault.booru.MediaKind
import io.github.firebirks.booruvault.booru.Post
import io.github.firebirks.booruvault.booru.Rating
import io.github.firebirks.booruvault.booru.TagCategory
import io.github.firebirks.booruvault.booru.TagSuggestion
import io.github.firebirks.booruvault.ui.common.CenteredProgress
import io.github.firebirks.booruvault.ui.common.ChallengeMode
import io.github.firebirks.booruvault.ui.common.LocalChallenge
import io.github.firebirks.booruvault.ui.common.browserStart
import io.github.firebirks.booruvault.ui.common.LocalContainer
import io.github.firebirks.booruvault.ui.common.MessageState
import io.github.firebirks.booruvault.ui.common.categoryColor
import io.github.firebirks.booruvault.ui.common.containerViewModel
import io.github.firebirks.booruvault.ui.common.labelRes
import io.github.firebirks.booruvault.ui.common.rememberNotificationPermission
import io.github.firebirks.booruvault.ui.settings.TorBlockedState
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.util.blockedByTor
import io.github.firebirks.booruvault.util.formatCount
import io.github.firebirks.booruvault.vault.VaultState
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long a site that asked for a pause is given before the load is tried again by itself, the first time. */
private const val RATE_LIMIT_WAIT_SECONDS = 15

/** How many times in a row a load is tried again by itself after a pause the site asked for. */
private const val RATE_LIMIT_RETRIES = 3

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BrowseScreen(onOpenPost: (Int) -> Unit, onNeedVault: () -> Unit, onOpenContentFilter: () -> Unit, onOpenSources: () -> Unit, onOpenNetwork: () -> Unit) {
    val container = LocalContainer.current
    val vm = containerViewModel { BrowseViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val selection by vm.selection.collectAsStateWithLifecycle()
    val suggestions by vm.suggestions.collectAsStateWithLifecycle()
    val shelf by vm.tagShelf.collectAsStateWithLifecycle()
    val saveStates by vm.saveStates.collectAsStateWithLifecycle()
    val vaultState by container.vault.state.collectAsStateWithLifecycle()
    val torState by container.tor.state.collectAsStateWithLifecycle()
    val snackbar = vm.snackbar
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val askNotifications = rememberNotificationPermission()
    val gridState = rememberLazyStaggeredGridState()
    var searchFocused by remember { mutableStateOf(false) }
    var showBatch by rememberSaveable { mutableStateOf(false) }
    var showWebPage by rememberSaveable { mutableStateOf(false) }
    var saveSearch by rememberSaveable { mutableStateOf(false) }

    // Registered first, so a selection or the keyboard is put away before a search is undone.
    BackHandler(enabled = vm.canGoBack) { vm.back() }
    BackHandler(enabled = selection.isNotEmpty()) { vm.clearSelection() }
    BackHandler(enabled = searchFocused) { focus.clearFocus() }
    // Back first puts the keyboard away; the tags under the field go with it rather than on a second press.
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeWasVisible && !imeVisible) focus.clearFocus()
        imeWasVisible = imeVisible
    }

    // Once per search: coming back from another tab finds the grid where it was left.
    var shownGeneration by rememberSaveable { mutableIntStateOf(-1) }
    LaunchedEffect(state.generation) {
        if (state.generation == shownGeneration) return@LaunchedEffect
        gridState.scrollToItem(state.startIndex, state.startOffset)
        shownGeneration = state.generation
    }
    LaunchedEffect(gridState) {
        snapshotFlow { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
            .collect { (index, offset) -> vm.scrolled(index, offset) }
    }
    LaunchedEffect(vm) {
        vm.scrollTo.collect { index ->
            val visible = gridState.layoutInfo.visibleItemsInfo.map { it.index }
            if (index !in visible) gridState.scrollToItem(index)
        }
    }

    val nearEnd by remember {
        derivedStateOf {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 12
        }
    }
    LaunchedEffect(nearEnd, state.posts.size) { if (nearEnd) vm.loadMore() }

    val challenge = LocalChallenge.current
    fun verify(url: String) = challenge.open(state.source, url) { vm.loadMore(force = true) }

    // A site that asks for a pause gets one, counted down on screen, then the load repeats by
    // itself: a few times, each pause twice the last, then it is left to a tap on Retry.
    var retryIn by remember { mutableIntStateOf(0) }
    // Counted in a row: a load that comes through starts the count over; a visit to another tab does not.
    var autoRetries by rememberSaveable(state.generation) { mutableIntStateOf(0) }
    LaunchedEffect(state.loading, state.error) { if (!state.loading && state.error == null) autoRetries = 0 }
    LaunchedEffect(state.error, state.generation) {
        if (state.error?.code != Problem.Code.RATE_LIMITED || autoRetries >= RATE_LIMIT_RETRIES) {
            retryIn = 0
            return@LaunchedEffect
        }
        retryIn = RATE_LIMIT_WAIT_SECONDS shl autoRetries
        while (retryIn > 0) {
            delay(1000)
            retryIn--
        }
        autoRetries++
        vm.loadMore(force = true)
    }
    val errorText = state.error?.let { problemText(it) + if (retryIn > 0) " " + stringResource(R.string.browse_retry_in, retryIn) else "" }

    val resources = LocalResources.current
    fun queue(action: () -> Int) {
        if (vaultState is VaultState.Missing) {
            scope.launch {
                val result = snackbar.showSnackbar(resources.getString(R.string.browse_need_vault), actionLabel = resources.getString(R.string.browse_create), duration = SnackbarDuration.Long)
                if (result == SnackbarResult.ActionPerformed) onNeedVault()
            }
            return
        }
        askNotifications()
        val added = action()
        val message = when {
            added < 0 -> resources.getString(R.string.browse_batch_started)
            added == 0 -> resources.getString(R.string.browse_already_queued)
            else -> resources.getQuantityString(R.plurals.browse_added, added, added)
        }
        scope.launch { snackbar.showSnackbar(message) }
    }

    Scaffold(
        topBar = {
            if (selection.isNotEmpty()) {
                TopAppBar(
                    title = { Text(pluralStringResource(R.plurals.selected_count, selection.size, selection.size)) },
                    navigationIcon = { IconButton(onClick = vm::clearSelection) { Icon(Icons.Outlined.Close, stringResource(R.string.action_cancel_selection)) } },
                    actions = {
                        IconButton(onClick = vm::selectAll) { Icon(Icons.Outlined.SelectAll, stringResource(R.string.action_select_all)) }
                        IconButton(onClick = { queue(vm::downloadSelected) }) { Icon(Icons.Outlined.Download, stringResource(R.string.action_download_to_vault)) }
                    },
                )
            } else {
                BrowseTopBar(
                    sourceName = state.source?.name ?: stringResource(R.string.browse_no_source),
                    sources = settings.sources.map { it.id to it.name },
                    selectedId = state.source?.id,
                    // A plain page has nothing to search; its address stands where the field would be.
                    pageAddress = state.source?.takeIf { !it.searchable }?.baseUrl,
                    onSelectSource = vm::selectSource,
                    // Login and site preferences without a trip through Settings; the results
                    // reload with the cookies the visit brought back.
                    onOpenSite = state.source?.let { source -> { challenge.open(source, browserStart(source), ChallengeMode.BROWSE) { vm.refresh() } } },
                    input = vm.input,
                    onInput = vm::onInput,
                    onSubmit = {
                        vm.submit()
                        focus.clearFocus()
                    },
                    onClear = { vm.search("") },
                    onFocus = { searchFocused = it },
                    onRefresh = vm::refresh,
                    onDownloadAll = { showBatch = true },
                    onOpenWebPage = { showWebPage = true },
                    onCloseWebPage = if (state.source?.id == BrowseViewModel.WEB_PAGE_SOURCE) vm::closeWebPage else null,
                    onSaveSearch = { saveSearch = true },
                    tor = torState,
                    onOpenNetwork = onOpenNetwork,
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = vm::refresh, modifier = Modifier.fillMaxSize()) {
                when {
                    state.source == null -> MessageState(
                        Icons.Outlined.CloudOff, stringResource(R.string.browse_no_sources_title), stringResource(R.string.browse_no_sources_text),
                        actionLabel = stringResource(R.string.sources_add_title), onAction = onOpenSources,
                    )
                    state.posts.isEmpty() && state.challengeUrl != null -> MessageState(
                        Icons.Outlined.VerifiedUser, stringResource(R.string.browse_check_needed), state.error?.let { problemText(it) },
                        actionLabel = stringResource(R.string.action_verify_in_browser), onAction = { verify(state.challengeUrl!!) },
                    )
                    // Nothing to retry by hand: what is missing is Orbot, or its exit check, and the
                    // load repeats by itself once that is there. With the exit verified, a failure
                    // worded as Tor's is the site's or the circuit's, and gets the usual Retry.
                    state.posts.isEmpty() && state.error?.blockedByTor() == true && torState.blocking -> TorBlockedState()
                    state.posts.isEmpty() && state.error != null -> MessageState(
                        Icons.Outlined.CloudOff, stringResource(R.string.browse_load_failed), errorText,
                        actionLabel = stringResource(R.string.action_retry), onAction = { vm.loadMore(force = true) },
                    )
                    // Results all hidden by the filters, whether the pages are at an end or the
                    // fetch gave up on pages they empty: the filters are a tap away, and a source
                    // without ratings, whose every post is unrated, is told as such.
                    state.posts.isEmpty() && !state.loading && state.error == null && state.hidden > 0 -> MessageState(
                        Icons.Outlined.SearchOff, stringResource(R.string.browse_no_results),
                        pluralStringResource(R.plurals.browse_hidden, state.hidden, state.hidden) +
                            if (state.source?.engine?.unrated == true && Rating.UNKNOWN !in settings.allowedRatings) " " + stringResource(R.string.browse_hidden_unrated, stringResource(R.string.rating_unknown)) else "",
                        actionLabel = stringResource(R.string.settings_page_content), onAction = onOpenContentFilter,
                    )
                    state.posts.isEmpty() && state.endReached -> MessageState(
                        Icons.Outlined.SearchOff, stringResource(R.string.browse_no_results), stringResource(R.string.browse_try_other_tags),
                    )
                    state.posts.isEmpty() -> CenteredProgress()
                    else -> LazyVerticalStaggeredGrid(
                        columns = StaggeredGridCells.Adaptive(settings.gridSize.minCellDp.dp),
                        state = gridState,
                        contentPadding = PaddingValues(6.dp),
                        verticalItemSpacing = 6.dp,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        itemsIndexed(state.posts, key = { _, post -> post.id }) { index, post ->
                            PostCell(
                                post = post,
                                selected = post.id in selection,
                                selecting = selection.isNotEmpty(),
                                saveState = saveStates["${post.sourceId}/${post.id}"] ?: SaveState.NONE,
                                onClick = {
                                    if (selection.isNotEmpty()) vm.toggleSelection(post.id) else onOpenPost(index)
                                },
                                onLongClick = { vm.startSelection(post.id) },
                            )
                        }
                        item(span = StaggeredGridItemSpan.FullLine, key = "footer") {
                            GridFooter(
                                loading = state.loading,
                                error = errorText,
                                endReached = state.endReached,
                                hidden = state.hidden,
                                challenge = state.challengeUrl != null,
                                stalled = state.stalled,
                                onRetry = { state.challengeUrl?.let(::verify) ?: vm.loadMore(force = true) },
                            )
                        }
                    }
                }
            }
            if (searchFocused && (suggestions.isNotEmpty() || shelf.isNotEmpty())) {
                // A tap beside the tags puts the search away instead of opening the post beneath;
                // to a screen reader the scrim is nothing, so the grid behind stays reachable.
                Box(Modifier.fillMaxSize().clearAndSetSemantics {}.clickable(interactionSource = null, indication = null) { focus.clearFocus() })
                Box(Modifier.imePadding()) {
                    if (suggestions.isNotEmpty()) {
                        val favourites = settings.favouriteTags[state.source?.id].orEmpty()
                        SuggestionList(
                            suggestions,
                            isFavourite = { it in favourites },
                            onPick = vm::applySuggestion,
                            onToggleFavourite = vm::toggleFavourite,
                        )
                    } else {
                        TagShelf(shelf, onPick = vm::insertTag, onToggleFavourite = vm::toggleFavourite)
                    }
                }
            }
        }
    }

    if (saveSearch) {
        CollectionDialog(
            initial = null,
            // In the vault's language: the board's metatags and ratings do not all mean there what they mean here.
            prefillQuery = TagQuery.fromSearch(vm.input.text, state.source?.engine),
            onDismiss = { saveSearch = false },
            onSave = { name, query ->
                saveSearch = false
                scope.launch {
                    container.settings.saveCollection(TagCollection(UUID.randomUUID().toString(), name, query))
                    snackbar.showSnackbar(resources.getString(R.string.collection_saved, name))
                }
            },
        )
    }

    if (showWebPage) {
        var address by remember { mutableStateOf("") }
        val plainHttp = isPlainHttp(withScheme(address))
        AlertDialog(
            onDismissRequest = { showWebPage = false },
            icon = { Icon(Icons.Outlined.Language, null) },
            title = { Text(stringResource(R.string.browse_open_web_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.browse_open_web_text))
                    androidx.compose.material3.OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        label = { Text(stringResource(R.string.browse_address)) },
                        singleLine = true,
                        isError = plainHttp,
                        supportingText = if (plainHttp) ({ Text(stringResource(R.string.problem_plain_http)) }) else null,
                        keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri, autoCorrectEnabled = false),
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = address.isNotBlank() && !plainHttp, onClick = {
                    showWebPage = false
                    vm.openWebPage(address)
                }) { Text(stringResource(R.string.action_open)) }
            },
            dismissButton = { TextButton(onClick = { showWebPage = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    if (showBatch) {
        BatchDialog(
            query = state.query,
            sourceName = state.source?.name.orEmpty(),
            initial = settings.batchMax,
            onDismiss = { showBatch = false },
            onConfirm = { max ->
                showBatch = false
                scope.launch { container.settings.setBatchMax(max) }
                queue {
                    vm.downloadAll(max)
                    -1
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowseTopBar(
    sourceName: String,
    sources: List<Pair<String, String>>,
    selectedId: String?,
    pageAddress: String?,
    onSelectSource: (String) -> Unit,
    onOpenSite: (() -> Unit)?,
    input: androidx.compose.ui.text.input.TextFieldValue,
    onInput: (androidx.compose.ui.text.input.TextFieldValue) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit,
    onFocus: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onDownloadAll: () -> Unit,
    onOpenWebPage: () -> Unit,
    /** Non-null while a page opened on the spot is being browsed. */
    onCloseWebPage: (() -> Unit)?,
    onSaveSearch: () -> Unit,
    tor: TorState,
    onOpenNetwork: () -> Unit,
) {
    var sourceMenu by remember { mutableStateOf(false) }
    var overflow by remember { mutableStateOf(false) }
    var confirmSite by remember { mutableStateOf(false) }
    if (confirmSite && onOpenSite != null) {
        AlertDialog(
            onDismissRequest = { confirmSite = false },
            icon = { Icon(Icons.Outlined.Web, null) },
            title = { Text(stringResource(R.string.browse_open_site_title, sourceName)) },
            text = { Text(stringResource(R.string.browser_hint)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSite = false
                    onOpenSite()
                }) { Text(stringResource(R.string.action_open)) }
            },
            dismissButton = { TextButton(onClick = { confirmSite = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
        Column(Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The name takes what the icons leave, and is cut short before any of them is: a
                // long one, a page's host or a large font would otherwise push the browser, the
                // onion and the menu, where a page opened on the spot is closed, off the bar.
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f, fill = false)) {
                        TextButton(onClick = { sourceMenu = true }) {
                            Text(sourceName, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            Icon(Icons.Outlined.ArrowDropDown, contentDescription = stringResource(R.string.browse_change_source))
                        }
                        DropdownMenu(expanded = sourceMenu, onDismissRequest = { sourceMenu = false }) {
                            sources.forEach { (id, name) ->
                                DropdownMenuItem(
                                    text = { Text(name) },
                                    onClick = {
                                        sourceMenu = false
                                        onSelectSource(id)
                                    },
                                    trailingIcon = { if (id == selectedId) Icon(Icons.Outlined.Check, null) },
                                )
                            }
                        }
                    }
                    if (onOpenSite != null) {
                        // A browser window, not the arrow of a link that leaves the app: the site opens inside it,
                        // for its account, its checks and its preferences. Asked first, as it is easy to tap by mistake.
                        IconButton(onClick = { confirmSite = true }) { Icon(Icons.Outlined.Web, stringResource(R.string.source_open_browser)) }
                    }
                }
                // Where the route stands, at a glance; a tap opens its settings.
                TorBadgeButton(tor, onOpenNetwork)
                Box {
                    IconButton(onClick = { overflow = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.action_more)) }
                    DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.browse_download_all)) },
                            leadingIcon = { Icon(Icons.Outlined.DownloadForOffline, null) },
                            onClick = {
                                overflow = false
                                onDownloadAll()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.browse_save_search)) },
                            leadingIcon = { Icon(Icons.Outlined.BookmarkAdd, null) },
                            enabled = input.text.isNotBlank(),
                            onClick = {
                                overflow = false
                                onSaveSearch()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.browse_open_web)) },
                            leadingIcon = { Icon(Icons.Outlined.Language, null) },
                            onClick = {
                                overflow = false
                                onOpenWebPage()
                            },
                        )
                        if (onCloseWebPage != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.browse_close_web)) },
                                leadingIcon = { Icon(Icons.Outlined.Close, null) },
                                onClick = {
                                    overflow = false
                                    onCloseWebPage()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.browse_refresh)) },
                            leadingIcon = { Icon(Icons.Outlined.Refresh, null) },
                            onClick = {
                                overflow = false
                                onRefresh()
                            },
                        )
                    }
                }
            }
            if (pageAddress != null) {
                Text(
                    pageAddress,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                return@Column
            }
            TextField(
                value = input,
                onValueChange = onInput,
                placeholder = { Text(stringResource(R.string.browse_search_hint)) },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = {
                    if (input.text.isNotEmpty()) IconButton(onClick = onClear) { Icon(Icons.Outlined.Close, stringResource(R.string.action_clear)) }
                },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                modifier = Modifier.fillMaxWidth().onFocusChanged { onFocus(it.isFocused) },
            )
        }
    }
}

/** The source's starred and most searched tags, while the search field is focused and quiet. */
@Composable
private fun TagShelf(tags: List<ShelfTag>, onPick: (String) -> Unit, onToggleFavourite: (String) -> Unit) {
    ElevatedCard(Modifier.padding(horizontal = 12.dp).fillMaxWidth().heightIn(max = 320.dp)) {
        LazyColumn {
            item {
                Text(
                    stringResource(R.string.browse_tag_shelf),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp),
                )
            }
            items(tags, key = { it.name }) { tag ->
                TagRow(
                    name = tag.name.replace('_', ' '),
                    favourite = tag.favourite,
                    onPick = { onPick(tag.name) },
                    onToggleFavourite = { onToggleFavourite(tag.name) },
                )
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun SuggestionList(
    suggestions: List<TagSuggestion>,
    isFavourite: (String) -> Boolean,
    onPick: (TagSuggestion) -> Unit,
    onToggleFavourite: (String) -> Unit,
) {
    ElevatedCard(Modifier.padding(horizontal = 12.dp).fillMaxWidth().heightIn(max = 320.dp)) {
        LazyColumn {
            items(suggestions, key = { it.name }) { suggestion ->
                TagRow(
                    name = suggestion.name,
                    favourite = isFavourite(suggestion.name),
                    onPick = { onPick(suggestion) },
                    onToggleFavourite = { onToggleFavourite(suggestion.name) },
                    category = suggestion.category,
                    count = suggestion.count,
                )
                HorizontalDivider()
            }
        }
    }
}

/** A tag offered for the search; its star stands apart at the far end, so a short name is not missed for it. */
@Composable
private fun TagRow(
    name: String,
    favourite: Boolean,
    onPick: () -> Unit,
    onToggleFavourite: () -> Unit,
    category: TagCategory? = null,
    count: Long? = null,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onPick).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (category != null) {
            // The colour says the category to the eye; the name says it to a screen reader.
            val label = stringResource(category.labelRes())
            Box(Modifier.size(8.dp).clip(CircleShape).background(categoryColor(category)).semantics { contentDescription = label })
            Spacer(Modifier.size(12.dp))
        }
        Text(
            name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = category?.takeIf { it != TagCategory.GENERAL }?.let { categoryColor(it) } ?: MaterialTheme.colorScheme.onSurface,
        )
        count?.let {
            Text(formatCount(it), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onToggleFavourite) {
            Icon(
                if (favourite) Icons.Filled.Star else Icons.Outlined.StarOutline,
                stringResource(if (favourite) R.string.tag_unfavourite else R.string.tag_favourite),
                tint = if (favourite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PostCell(
    post: Post,
    selected: Boolean,
    selecting: Boolean,
    saveState: SaveState,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    // One node for a screen reader: what the post is, whether it is in the vault, whether it is
    // selected, and that a long press selects it; the image and badges say nothing of their own.
    val description = listOfNotNull(
        "#${post.id}",
        when (post.kind) {
            MediaKind.VIDEO -> stringResource(R.string.media_video)
            MediaKind.ANIMATED -> stringResource(R.string.media_animation)
            MediaKind.IMAGE -> null
        },
        when (saveState) {
            SaveState.SAVED -> stringResource(R.string.viewer_in_vault)
            SaveState.QUEUED -> stringResource(R.string.viewer_downloading)
            SaveState.NONE -> null
        },
    ).joinToString(", ")
    val open = stringResource(R.string.action_open)
    val select = stringResource(R.string.action_select)
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(post.aspectRatio)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (selecting) this.selected = selected
            }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onClickLabel = if (selecting) null else open, onLongClickLabel = select),
    ) {
        AsyncImage(
            model = post.previewUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (post.kind != MediaKind.IMAGE) {
            Badge(
                icon = if (post.kind == MediaKind.VIDEO) Icons.Outlined.PlayArrow else Icons.Outlined.Gif,
                modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
            )
        }
        when (saveState) {
            SaveState.SAVED -> Badge(Icons.Outlined.Lock, Modifier.align(Alignment.BottomEnd).padding(6.dp))
            SaveState.QUEUED -> Badge(Icons.Outlined.Schedule, Modifier.align(Alignment.BottomEnd).padding(6.dp))
            SaveState.NONE -> Unit
        }
        if (selecting) {
            Box(Modifier.fillMaxSize().background(if (selected) Color.Black.copy(alpha = 0.25f) else Color.Transparent))
            Icon(
                if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.Check,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else Color.White,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(26.dp)
                    .background(if (selected) Color.White else Color.Black.copy(alpha = 0.35f), CircleShape).padding(2.dp),
            )
        }
    }
}

@Composable
private fun Badge(icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier = Modifier) {
    Icon(
        icon, contentDescription = null, tint = Color.White,
        modifier = modifier.size(22.dp).background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp)).padding(3.dp),
    )
}

@Composable
private fun GridFooter(loading: Boolean, error: String?, endReached: Boolean, hidden: Int, challenge: Boolean, stalled: Boolean, onRetry: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        when {
            loading -> CircularProgressIndicator(Modifier.size(28.dp))
            error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onRetry) { Text(stringResource(if (challenge) R.string.action_verify_in_browser else R.string.action_retry)) }
            }
            // The last pages read were all hidden by the filters: reading on is the user's call.
            stalled && !endReached -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    pluralStringResource(R.plurals.browse_end_hidden, hidden, hidden),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onRetry) { Text(stringResource(R.string.action_more)) }
            }
            endReached -> Text(
                stringResource(R.string.browse_end) + if (hidden > 0) " · " + pluralStringResource(R.plurals.browse_end_hidden, hidden, hidden) else "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchDialog(query: String, sourceName: String, initial: Int, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
    val options = listOf(50, 100, 250, 500, 1000)
    var max by remember { mutableIntStateOf(if (initial in options) initial else 100) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Outlined.ManageSearch, null) },
        title = { Text(stringResource(R.string.batch_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.batch_dialog_text, query.ifBlank { stringResource(R.string.batch_all_posts) }, sourceName))
                Text(stringResource(R.string.batch_max), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    options.forEach { n ->
                        FilterChip(selected = max == n, onClick = { max = n }, label = { Text("$n") })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(max) }) { Text(stringResource(R.string.batch_download), fontWeight = FontWeight.SemiBold) } },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

package dev.lumenara.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.*
import dev.lumenara.data.*
import dev.lumenara.design.*
import androidx.compose.ui.draw.alpha
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.Dispatchers
import kotlin.math.roundToInt

@Composable
internal fun Poster(model: LibraryModel, item: Item, modifier: Modifier,
    allowHttp: Boolean? = null, width: Int = 0, height: Int = 0) {
    // Keep the outer paging slot stable, but discard the previous item's resolver and painter.
    Wp05PosterImage(item, { model.repo.poster(item) }) { image ->
        Artwork(model, item.copy(title = item.cleanTitle.ifEmpty { item.title }), image, modifier, contentScale = ContentScale.Crop,
            allowHttp = allowHttp, width = width, height = height)
    }
}

/** Hub shelves keep their text stationary while the 16:9 image receives focus. */
@Composable
internal fun HubShelfTile(
    card: Wp17PosterCard,
    click: () -> Unit,
    focus: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    var restoreFocus by rememberSaveable(card.id) { mutableStateOf(false) }
    val requester = remember { FocusRequester() }
    // Only a saved return starts restoration. Clicking a mounted card must not start it.
    val restoring = remember { restoreFocus }
    if (restoring) LaunchedEffect(Unit) {
        withFrameNanos { }
        requester.requestFocus()
        restoreFocus = false
    }
    FocusCard(
        onClick = { restoreFocus = true; click() },
        modifier = modifier.fillMaxWidth().aspectRatio(16f / 9f)
            .focusRequester(requester)
            .semantics { contentDescription = card.title }
            .onFocusChanged { if (it.isFocused) focus() },
        content = content,
    )
}

/** Reveal captions as well as artwork, once per shelf entry, never on LEFT/RIGHT. */
@Composable
private fun HubShelf(title: String, tag: String, state: LazyListState,
    content: LazyListScope.() -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    if (hasFocus) LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    // LibraryScreen already insets this viewport by the TV safe area. Request the
    // complete, unscaled shelf bounds so every visible tile's caption fits there.
    Column(Modifier.bringIntoViewRequester(requester),
        verticalArrangement = Arrangement.spacedBy(Spacing.cardGap)) {
        Text(title, style = LumenType.caption, color = LumenColors.textSecondary)
        LazyRow(
            Modifier.testTag(tag).onFocusChanged { hasFocus = it.hasFocus }
                .focusRestorer().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            // Include the unchanged focus scale and ring in the revealed shelf.
            contentPadding = PaddingValues(Spacing.unit),
            state = state,
            content = content,
        )
    }
}

@Composable
private fun HubChannelShelf(
    model: LibraryModel,
    rows: List<Item>,
    play: (Item, List<Item>) -> Unit,
    focus: () -> Unit,
    detailsReady: Boolean,
    artworkReady: Boolean,
    visibleDemand: Boolean,
) {
    val imageWidth = with(LocalDensity.current) { 150.dp.roundToPx() }
    val imageHeight = (imageWidth * 9f / 16f).roundToInt()
    val shelf = rememberLazyListState()
    val visibleIds by remember(shelf) {
        derivedStateOf(structuralEqualityPolicy()) { shelf.layoutInfo.visibleItemsInfo.map { it.key }.toSet() }
    }
    val visibleRows = remember(rows, visibleIds) { rows.filter { it.id in visibleIds } }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Home needs only the current programme. The general card store reads and sorts
    // every future slot for each composed channel, which is wasted work on this shelf.
    val programmes = s9HubDetailState(detailsReady && visibleRows.isNotEmpty(), emptyMap<String, Slot>(),
        model, visibleRows, now) { model.repo.liveNow(visibleRows, now) }
    LaunchedEffect(Unit) { wallClockTicks(30_000).collect { now = it } }
    HubShelf("SON KANAL", "channel-shelf-Son kanal", shelf) {
        items(rows, key = { it.id }) { item ->
            // A programme change in one channel must not invalidate every tile in the row.
            val currentState = remember(programmes, item.id) {
                derivedStateOf(structuralEqualityPolicy()) { programmes.value[item.id] }
            }
            val current = currentState.value
            val demanded = visibleDemand && item.id in visibleIds
            val latestPlay by rememberUpdatedState(play)
            val latestRows by rememberUpdatedState(rows)
            val latestFocus by rememberUpdatedState(focus)
            val click = remember(item) { { latestPlay(item, latestRows) } }
            val onFocus = remember { { latestFocus() } }
            val artwork: @Composable BoxScope.() -> Unit = remember(model, item, demanded, artworkReady, imageWidth, imageHeight) {
                { HubArtwork(model, item, demanded, artworkReady, imageWidth, imageHeight, channel = true) }
            }
            Column(Modifier.width(150.dp), verticalArrangement = Arrangement.spacedBy(Spacing.unit)) {
                HubShelfTile(Wp17PosterCard.from(item), click, onFocus,
                    Modifier.testTag("live-channel-${item.id}"), artwork)
                Text(item.title, Modifier.testTag("hub-title-${item.id}"),
                    style = LumenType.label, color = LumenColors.textPrimary,
                    minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(current?.title.orEmpty(), Modifier.testTag("hub-caption-${item.id}"), style = LumenType.meta,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box(Modifier.fillMaxWidth().height(3.dp)) {
                    if (current != null) ProgressLine(
                        (now - current.start).toFloat() / (current.end - current.start).coerceAtLeast(1),
                    )
                }
            }
        }
    }
}

@Composable
private fun HubResumeShelf(model: LibraryModel, rows: List<Item>, open: (Item) -> Unit, focus: () -> Unit,
    detailsReady: Boolean, artworkReady: Boolean, visibleDemand: Boolean) {
    val imageWidth = with(LocalDensity.current) { 180.dp.roundToPx() }
    val imageHeight = (imageWidth * 9f / 16f).roundToInt()
    val shelf = rememberLazyListState()
    val visibleIds by remember(shelf) {
        derivedStateOf(structuralEqualityPolicy()) { shelf.layoutInfo.visibleItemsInfo.map { it.key }.toSet() }
    }
    HubShelf("KALDIĞIN YERDEN DEVAM ET", "shelf-Kaldığın yerden devam et", shelf) {
        items(rows, key = { it.id }) { item ->
            val demanded = detailsReady && item.id in visibleIds
            val continuing by s9HubDetailState<S36HubContinuation?>(demanded && item.kind == "SERIES",
                null, model, item.id) { model.repo.s36HubContinuation(item.id) }
            val observedMark by s9HubDetailState<Mark?>(demanded && item.kind != "SERIES",
                null, model, item.id) { model.repo.library.observeMark(item.id) }
            val duration = continuing?.duration ?: observedMark?.duration ?: 0L
            val position = continuing?.position ?: observedMark?.position ?: 0L
            val artworkDemanded = visibleDemand && item.id in visibleIds
            val caption = remember(continuing, position, duration) {
                val remaining = if (duration > 0) {
                    "${((duration - position).coerceAtLeast(0) + 59_999) / 60_000} dk kaldı"
                } else null
                listOfNotNull(continuing?.let { "S${it.season} · B${it.episode}" }, remaining)
                    .joinToString(" · ").ifBlank { "İzlemeye devam et" }
            }
            val latestOpen by rememberUpdatedState(open)
            val latestFocus by rememberUpdatedState(focus)
            val click = remember(item) { { latestOpen(item) } }
            val onFocus = remember { { latestFocus() } }
            val artwork: @Composable BoxScope.() -> Unit = remember(model, item, artworkDemanded, position, duration, artworkReady, imageWidth, imageHeight) {
                {
                    HubArtwork(model, item, artworkDemanded, artworkReady, imageWidth, imageHeight)
                    if (duration > 0) ProgressLine(
                        position.toFloat() / duration,
                        Modifier.align(Alignment.BottomStart),
                    )
                }
            }
            Column(Modifier.width(180.dp), verticalArrangement = Arrangement.spacedBy(Spacing.unit)) {
                HubShelfTile(Wp17PosterCard.from(item), click, onFocus, content = artwork)
                Text(item.title, Modifier.testTag("hub-title-${item.id}"),
                    style = LumenType.label, color = LumenColors.textPrimary,
                    minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(caption, Modifier.testTag("hub-caption-${item.id}"), style = LumenType.meta,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Address resolution, loader initialization and Coil loading are all pending artwork. */
@Composable
private fun HubArtwork(model: LibraryModel, item: Item, visibleDemand: Boolean, artworkReady: Boolean,
    width: Int, height: Int, channel: Boolean = false) {
    // Resolve/read inside this restart scope, not the lazy item containing title/caption/focus.
    // Undemanded tiles need neither a producer nor its no-op coroutine on first composition.
    val image = if (visibleDemand) s5HubImage(model, item,
        if (channel) S36ArtworkSurface.CHANNEL else S36ArtworkSurface.RESUME, true) else null
    val showImage = artworkReady && image?.address != null
    key(item.id) {
        val pendingModifier = if (!showImage) Modifier.wp05HubImageDraw(image, image != null && image.address == null)
            else Modifier
        if (channel) {
            if (showImage) Wp05HubChannelArtwork(item, checkNotNull(image?.address), width, height)
            else ChannelLogo(model, item, null, Modifier.fillMaxSize().then(pendingModifier),
                allowHttp = LocalS5ArtworkPermissions.current?.get(item.source) == true,
                decodeSize = (width * .7f).roundToInt())
        } else Box(Modifier.fillMaxSize().then(pendingModifier).background(LumenColors.surface2),
            contentAlignment = Alignment.BottomStart) {
            Text(item.title, Modifier.padding(Spacing.cardGap), style = LumenType.label,
                color = LumenColors.textPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
            LumenIcon(if (item.kind == "SERIES") LumenIcon.Series else LumenIcon.Film,
                contentDescription = null, modifier = Modifier.align(Alignment.TopEnd).padding(Spacing.cardGap),
                tint = LumenColors.textPrimary.copy(alpha = .4f))
            if (showImage) Artwork(model, item, image?.address, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop, role = checkNotNull(image).role, width = width, height = height, showFallback = false)
        }
    }
}

@Composable
private fun HubNavigationCard(
    model: LibraryModel, name: String, caption: String, icon: LumenIcon,
    modifier: Modifier, compact: Boolean, loading: Boolean, update: Boolean,
    artworkItem: Item?, artworkReady: Boolean, click: () -> Unit,
) {
    val (demand, demandModifier) = rememberS5ArtworkDemand(!compact)
    val backdrop = if (!compact && demand.visible)
        s5HubImage(model, artworkItem, S36ArtworkSurface.NAVIGATION, true) else null
    val pendingImage = !compact && (backdrop == null || (backdrop?.address != null && !artworkReady))
    val trackedModifier = if (!compact && (pendingImage || backdrop?.address == null))
        modifier.wp05HubImageDraw(artworkItem?.id, !pendingImage) else modifier
    FocusCard(click, trackedModifier.then(demandModifier), focusedScale = Motion.hubFocusScale) {
        if (!compact && backdrop?.address != null && artworkReady) {
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(Radii.card))) {
                Artwork(model, artworkItem, backdrop?.address, Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(.6f),
                    contentScale = ContentScale.Crop, role = "backdrop",
                    width = (demand.size.width * .6f).roundToInt(), height = demand.size.height)
                Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(
                    LumenColors.surface2, LumenColors.surface2.copy(alpha = .65f),
                ))))
            }
        }
        if (compact) Row(Modifier.fillMaxSize().padding(horizontal = Spacing.cardGap),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            LumenIcon(icon, null)
            Text(name, style = LumenType.cardTitle, color = LumenColors.textPrimary)
            if (update) {
                Spacer(Modifier.weight(1f))
                Box(Modifier.size(6.dp).background(LumenColors.accent, RoundedCornerShape(3.dp)))
            }
        } else Column(Modifier.fillMaxSize().padding(Spacing.unit)) {
            LumenIcon(icon, null, size = 24.dp)
            Spacer(Modifier.weight(1f))
            Text(name, style = LumenType.cardTitle, color = LumenColors.textPrimary)
            Spacer(Modifier.height(Spacing.iconText))
            if (loading) Box(Modifier.width(72.dp).height(18.dp)
                .background(LumenColors.surface3, RoundedCornerShape(4.dp)).testTag("list-loading"))
            else Text(caption, style = LumenType.meta)
        }
    }
}

@Composable
internal fun Home(
    model: LibraryModel,
    source: String,
    open: (Item) -> Unit,
    play: (Item, List<Item>) -> Unit,
    lastCard: String = LibraryRoute.Live.id,
    sourceSelector: @Composable () -> Unit = {},
    navigate: (String) -> Unit,
) {
    val composeReported = remember {
        Perf.mark("startup_hub_compose")
        booleanArrayOf(false)
    }
    SideEffect {
        if (!composeReported[0]) {
            composeReported[0] = true
            Perf.since("startup_hub_compose", "startup_hub_compose_ready")
        }
    }
    LaunchedEffect(model, source) { model.selectHubSource(source) }
    val recentState by model.hubRecentUi.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    val resumeState by model.hubResumeUi.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    val recentResult = recentState.readyOrNull()?.takeIf { it.source == source }?.rows
    val resumeResult = resumeState.readyOrNull()?.takeIf { it.source == source }?.rows
    val recent = recentResult.orEmpty()
    val resume = resumeResult.orEmpty()
    val rowsReady = recentResult != null && resumeResult != null
    var shellDrawn by remember(source) { mutableStateOf(false) }
    var rowsDrawn by remember(source) { mutableStateOf(false) }
    var localDrawn by remember(source) { mutableStateOf(false) }
    val firstDrawn by model.firstDrawn.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    val artworkReady by (LocalContext.current.applicationContext as LumenaraApp)
        .hubArtworkReady.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    val totals by model.hubTotalsUi.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    val scopedTotals = totals.readyOrNull()?.takeIf { it.first == source }?.second
    val counts = remember(scopedTotals) { scopedTotals?.let { S36HubCounts.from(it) } }
    val hubError = recentState is ScreenUiState.Error || resumeState is ScreenUiState.Error || totals is ScreenUiState.Error
    LaunchedEffect(hubError) { if (hubError) model.onFirstDraw() }
    // Capture whether shelves were part of this composition, before draw mutates the state.
    val shelvesComposed = shellDrawn
    val shellReported = remember { booleanArrayOf(false) }
    val hubDraw = remember(source) { Wp05HubDraw() }
    val publishShellDraw = rememberDeferredUiCallback<Unit>(source) { shellDrawn = true }
    val publishRowsDraw = rememberDeferredUiCallback<Unit>(model, source) {
        rowsDrawn = true
        model.onFirstDraw()
    }
    val publishLocalDraw = rememberDeferredUiCallback<Unit>(source) { localDrawn = true }
    // Source filtering keeps the same focus nodes; no new focus event is guaranteed.
    var hasHubFocus by remember { mutableStateOf(false) }
    val update by model.update.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    var focused by rememberSaveable { mutableStateOf(lastCard) }
    val entry = remember { FocusRequester() }
    val list = rememberLazyListState()
    val visibleShelves by remember(list) {
        derivedStateOf(structuralEqualityPolicy()) { list.layoutInfo.visibleItemsInfo.map { it.key }.toSet() }
    }
    val cards = LibraryRoute.hub
    // Keep one requester on the entry target. DPAD focus/history updates must not move it.
    val target = remember {
        LibraryRoute.fromSaved(focused).takeIf { it in cards }
            ?: LibraryRoute.fromSaved(lastCard).takeIf { it in cards } ?: LibraryRoute.Live
    }
    val returnShelf = remember { focused.takeIf { it == "recent" || it == "resume" } }
    val entryModifier = s36HubEntryFocus(entry, returnShelf == null, hasHubFocus)
    var restored by remember { mutableStateOf(returnShelf == null) }
    LaunchedEffect(recentResult?.isEmpty(), resumeResult?.isEmpty(), shelvesComposed, hubError) {
        S1HubFocus.effect(kotlinx.coroutines.currentCoroutineContext())
        // A warm snapshot can restore the tile before the resumed query removes its shelf.
        val lostShelf = when (focused) {
            "recent" -> recentState is ScreenUiState.Error || recentResult?.isEmpty() == true
            "resume" -> resumeState is ScreenUiState.Error || resumeResult?.isEmpty() == true
            else -> false
        }
        if (restored && lostShelf) {
            list.scrollToItemAfterLayout(0)
            S1HubFocus.requestSuspend { entry.requestFocusAfterLayout() }
            focused = target.id
        }
        if (!restored) {
            if (returnShelf != null && !shelvesComposed) return@LaunchedEffect
            if (returnShelf != null && !hubError && (recentResult == null || resumeResult == null)) return@LaunchedEffect
            when {
                returnShelf == "recent" && recent.isNotEmpty() -> list.scrollToItemAfterLayout(3)
                returnShelf == "resume" && resume.isNotEmpty() -> list.scrollToItemAfterLayout(if (recent.isEmpty()) 3 else 4)
                else -> {
                    if (list.firstVisibleItemIndex != 0) list.scrollToItemAfterLayout(0)
                    S1HubFocus.requestSuspend { entry.requestFocusAfterLayout() }
                }
            }
            restored = true
        }
    }
    S5HubArtworkScope(model, hubDraw) {
        LazyColumn(Modifier.fillMaxSize().testTag("hub").reportScrollPosition(list)
            .onFocusChanged { S1HubFocus.changed(it.hasFocus); hasHubFocus = it.hasFocus }.focusRestorer().focusGroup()
            .onGloballyPositioned { hubDraw.viewport = it.boundsInWindow() }.drawWithContent {
            drawContent()
            if (!shellReported[0]) {
                shellReported[0] = true
                Perf.hubDraw("startup_hub_shell_first_draw")
            }
            // Observe the populated draw itself. Waiting for two Choreographer callbacks
            // overstates drawing by whole delayed frames when Main is busy composing rows.
            if (!shellDrawn) publishShellDraw(Unit)
            if (rowsReady && shelvesComposed && !rowsDrawn) {
                // Legacy name remains the shelf gate; it is never full-Hub acceptance.
                Perf.hubDraw("startup_hub_first_draw")
                Perf.hubDraw("startup_hub_shelves_draw")
                publishRowsDraw(Unit)
            }
            hubDraw.onDraw(rowsReady && shelvesComposed, scopedTotals != null, hasHubFocus, Perf::hubDraw)
            // A rendered read error must not starve details in the other successful shelf.
            // It remains an error for the unchanged Hub acceptance checks above.
            val historySettled = (recentResult != null || recentState is ScreenUiState.Error) &&
                (resumeResult != null || resumeState is ScreenUiState.Error)
            if (shelvesComposed && historySettled && (scopedTotals != null || totals is ScreenUiState.Error) &&
                hasHubFocus && !localDrawn) {
                publishLocalDraw(Unit)
            }
        }, state = list,
            contentPadding = PaddingValues(bottom = Spacing.shelfGap),
            verticalArrangement = Arrangement.spacedBy(Spacing.cardGap)) {
            item {
                Row(Modifier.fillMaxWidth().height(45.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    LumenaraLogo(showName = true)
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.widthIn(max = 480.dp)) { sourceSelector() }
                }
            }
            items(2) { row ->
                Row(Modifier.padding(bottom = if (row == 1) Spacing.cardGap else 0.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    repeat(3) { column ->
                        val index = row * 3 + column
                        val route = cards[index]
                        val name = stringResource(route.labelRes)
                        val caption = counts?.caption(index).orEmpty()
                        // Measure the grid slot independently of the card's focus transform.
                        Box(Modifier.weight(1f).height(if (row == 0) 100.dp else 40.dp)
                            .testTag("hub-slot-${route.legacyName}")) {
                            HubNavigationCard(model, name, caption,
                                listOf(LumenIcon.Tv, LumenIcon.Film, LumenIcon.Series, LumenIcon.Bookmark, LumenIcon.Search, LumenIcon.Settings)[index],
                                Modifier.fillMaxSize()
                                    .testTag("hub-${route.legacyName}").semantics {
                                        contentDescription = name
                                        if (route == LibraryRoute.Settings && update != null) stateDescription = "Güncelleme hazır"
                                    }.then(if (route == target) entryModifier else Modifier)
                                    .onFocusChanged { if (it.isFocused) focused = route.id },
                                update = route == LibraryRoute.Settings && update != null,
                                compact = row == 1,
                                loading = index < 3 && counts == null && totals !is ScreenUiState.Error,
                                artworkReady = firstDrawn && artworkReady,
                                artworkItem = when (index) {
                                    0 -> recent.firstOrNull()
                                    1 -> resume.firstOrNull { it.kind == "MOVIE" }
                                    2 -> resume.firstOrNull { it.kind == "SERIES" }
                                    else -> null
                                },
                            ) { navigate(route.id) }
                        }
                    }
                }
            }
            if (recentResult == null && recentState !is ScreenUiState.Error) item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    repeat(4) {
                        Box(Modifier.width(150.dp).aspectRatio(16f / 9f)
                            .background(LumenColors.surface2, RoundedCornerShape(Radii.card)).testTag("list-loading"))
                    }
                }
            }
            if (resumeResult == null && resumeState !is ScreenUiState.Error) item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    repeat(4) {
                        Box(Modifier.width(180.dp).aspectRatio(16f / 9f)
                            .background(LumenColors.surface2, RoundedCornerShape(Radii.card)).testTag("list-loading"))
                    }
                }
            }
            if (shelvesComposed && recent.isNotEmpty()) item(key = "recent-live") {
                HubChannelShelf(model, LiveChannelGroup(recent, Q7LiveScope.list(source, shelf = "hub_recent")), play, { focused = "recent" },
                    localDrawn && "recent-live" in visibleShelves, firstDrawn && artworkReady,
                    "recent-live" in visibleShelves)
            }
            if (shelvesComposed && resume.isNotEmpty()) item(key = "resume") {
                Box(Modifier.padding(top = if (recent.isNotEmpty()) Spacing.cardGap else 0.dp)) {
                    HubResumeShelf(model, resume, open, { focused = "resume" },
                        localDrawn && "resume" in visibleShelves, firstDrawn && artworkReady,
                        "resume" in visibleShelves)
                }
            }
            if (hubError) item { Wp17ScreenError(model::retryHub, requestFocus = false) }
            if (counts?.empty == true) item {
                Text("İçerik eklemek için Ayarlar bölümünden IPTV Kaynakları’nı açın.",
                    style = LumenType.body, color = LumenColors.textSecondary)
            }
        }
    }
}

@Composable
internal fun Browse(
    model: LibraryModel,
    section: String,
    source: String,
    open: (Item) -> Unit,
    play: (Item, List<Item>) -> Unit,
    returnToChannel: String? = null,
    onChannelFocusRestored: () -> Unit = {},
) {
    val route = LibraryRoute.fromSaved(section)
    val title = stringResource(route.labelRes)
    val kind = route.kind
    if (kind == "LIVE") {
        LiveScreen(model, source, open, play, returnToChannel, onChannelFocusRestored)
        return
    }
    if (route == LibraryRoute.Search) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, fontSize = 28.sp)
            Box(Modifier.weight(1f)) { SearchScreen(model, source, open, play) }
        }
        return
    }
    var selectedCategory by rememberSaveable(source, route.id) { mutableStateOf<String?>(null) }
    var categoryTitle by rememberSaveable(source, route.id) { mutableStateOf("") }
    val category = selectedCategory?.removePrefix("provider:").takeIf {
        selectedCategory?.startsWith("provider:") == true
    }.orEmpty()
    val shelf = if (route == LibraryRoute.Watchlist) selectedCategory.orEmpty() else ""
    var retry by remember(source, route.id) { mutableIntStateOf(0) }
    val groupsState by remember(model, kind, source, retry) {
        model.repo.categoryCounts(kind, source).wp17ScreenStates("categories")
    }.collectAsStateWithLifecycle(ScreenUiState.Loading, context = Dispatchers.Main.immediate)
    val favoriteState by remember(model, source, retry) {
        model.repo.shelfCount(source, "", "favorite").wp17ScreenStates("favorites")
    }.collectAsStateWithLifecycle(ScreenUiState.Loading, context = Dispatchers.Main.immediate)
    val listedState by remember(model, source, retry) {
        model.repo.shelfCount(source, "", "list").wp17ScreenStates("watchlist")
    }.collectAsStateWithLifecycle(ScreenUiState.Loading, context = Dispatchers.Main.immediate)
    val groups = groupsState.readyOrNull()
    val favoriteCount = favoriteState.readyOrNull()
    val listedCount = listedState.readyOrNull()
    val cardPages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    BackHandler(selectedCategory != null) { selectedCategory = null }
    if (selectedCategory == null) {
        val failed = if (route == LibraryRoute.Watchlist)
            favoriteState is ScreenUiState.Error || listedState is ScreenUiState.Error
        else groupsState is ScreenUiState.Error
        if (failed) {
            Wp17ScreenError(retry = { retry++ })
            return
        }
        val entries = if (route == LibraryRoute.Watchlist) {
            if (favoriteCount == null || listedCount == null) null
            else listOf(CategoryEntry("favorite", "Favoriler", favoriteCount ?: 0),
                CategoryEntry("list", "İzleme listem", listedCount ?: 0))
        } else groups?.let {
            listOf(CategoryEntry("all", "Tümü", it.sumOf { group -> group.count }))
                .filter { entry -> entry.count > 0 } + providerCategories(it)
        }
        cardPages.SaveableStateProvider("categories") {
            CategoryGrid(title, entries) { selectedCategory = it.id; categoryTitle = it.name }
        }
        return
    }
    cardPages.SaveableStateProvider("content-$selectedCategory") {
        PosterGridContent(model, title, source, kind, category, shelf, categoryTitle, open, play)
    }
}

private const val POSTER_GRID_COLUMNS = 8
private const val POSTER_PAGE_SIZE = POSTER_GRID_COLUMNS * 10

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PosterGridContent(model: LibraryModel, section: String, source: String, kind: String,
    category: String, shelf: String, categoryTitle: String, open: (Item) -> Unit,
    play: (Item, List<Item>) -> Unit) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    var year by rememberSaveable { mutableStateOf("") }
    var genre by rememberSaveable { mutableStateOf("") }
    var language by rememberSaveable { mutableStateOf("") }
    var rating by rememberSaveable { mutableIntStateOf(0) }
    val filterButton = remember { FocusRequester() }
    var restoreFilterFocus by remember { mutableStateOf(false) }
    val closeFilters: () -> Unit = {
        restoreFilterFocus = true
        advanced = false
    }
    LaunchedEffect(advanced) {
        if (!advanced && restoreFilterFocus) {
            filterButton.requestFocusAfterLayout()
            restoreFilterFocus = false
        }
    }
    val lastPoster = rememberSaveable(source, category, shelf) { mutableStateOf<String?>(null) }
    val restoreOnce = remember { booleanArrayOf(true) }
    val restoreId = remember(source, kind, category, shelf, year, genre, language, rating) {
        lastPoster.value.takeIf { restoreOnce[0] }.also { restoreOnce[0] = false }
    }
    var returnTarget by rememberSaveable(source, kind, category, shelf, year, genre, language, rating,
        stateSaver = Wp17GridReturn.Saver) { mutableStateOf<Wp17GridReturn?>(null) }
    val returnViewport = remember(source, kind, category, shelf, year, genre, language, rating) {
        returnTarget?.takeIf { it.itemId == restoreId }
    }
    val paged = rememberCatalogPages(model, source, kind, category, shelf = shelf,
        year = year, genre = genre, language = language, minRating = rating.toDouble(),
        pageSize = POSTER_PAGE_SIZE, columns = POSTER_GRID_COLUMNS, returnId = restoreId)
    val loading = !paged.firstPageLoaded
    val count = paged.count
    val sources by model.sources.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
    val httpSources = remember(sources) { sources.orEmpty().filter { it.allowHttp }.map { it.id }.toSet() }
    val density = LocalDensity.current
    var gridWidth by remember { mutableIntStateOf(0) }
    val posterWidth = with(density) { if (gridWidth == 0) 0 else ((gridWidth - (POSTER_GRID_COLUMNS - 1) * Spacing.cardGap.roundToPx()) / POSTER_GRID_COLUMNS).coerceAtLeast(1) }
    val posterHeight = (posterWidth * 1.5f).toInt()
    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val keepReturnViewport = remember(source, kind, category, shelf, year, genre, language, rating) {
        mutableStateOf(restoreId != null)
    }
    val platformScroll = LocalBringIntoViewSpec.current
    val returnScroll = remember(platformScroll, keepReturnViewport) {
        object : BringIntoViewSpec by platformScroll {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                if (keepReturnViewport.value) 0f
                else platformScroll.calculateScrollDistance(offset, size, containerSize)
        }
    }
    val gridFocus = rememberGridFocus(grid, span = { if (paged.isLiveSlot(it)) 2 else 1 }, column = paged::columnOf)
    val posterFocus = remember { FocusRequester() }
    var positioned by remember(paged) { mutableStateOf(false) }
    var requestPending by remember(paged) { mutableStateOf(true) }
    val posterTarget = paged.anchor ?: 0
    LaunchedEffect(paged, loading, posterTarget) {
        if (!positioned && !loading && paged[posterTarget] != null) {
            // Loading placeholders can clamp LazyGridState before the anchor page arrives.
            // Restore the explicit viewport only after the real slots have been laid out.
            snapshotFlow { grid.layoutInfo }.first { it.totalItemsCount > posterTarget }
            if (returnViewport != null) {
                val (first, offset) = returnViewport.viewport(checkNotNull(paged[posterTarget]).id, posterTarget)
                grid.scrollToItemAfterLayout(first, offset)
            } else if (grid.layoutInfo.visibleItemsInfo.none { it.index == posterTarget }) {
                grid.scrollToItemAfterLayout(posterTarget)
            }
            positioned = true
        }
    }
    LaunchedEffect(paged, positioned) {
        if (positioned) snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .filterNotNull().collect { paged.visible(it) }
    }
    PrefetchArtwork(model, grid, emptyList(), columns = POSTER_GRID_COLUMNS, channelSpan = 2, paged = paged)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { wallClockTicks(30_000).collect { now = it } }
    BackHandler(advanced) { closeFilters() }
    LaunchedEffect(paged, count, loading, advanced) {
        if (!loading && count == 0 && kind in listOf("MOVIE", "SERIES") && !advanced) filterButton.requestFocusAfterLayout()
    }
    val emptyFocus = remember { FocusRequester() }
    LaunchedEffect(paged, count, loading) { if (!loading && count == 0 && kind.isEmpty()) emptyFocus.requestFocusAfterLayout() }
    val panelFocus = remember { FocusRequester() }
    // Keep the filter layer over the content instead of consuming another Column slot.
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().focusProperties {
            if (advanced) canFocus = false
        }.focusGroup(), verticalArrangement = Arrangement.spacedBy(Spacing.titleGap)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(section, style = LumenType.headline, color = LumenColors.textPrimary)
                Text(if (paged.countLoaded) "$count ${if (kind == "SERIES") "dizi" else "film"}" else "",
                    Modifier.weight(1f), style = LumenType.meta)
                if (kind == "MOVIE" || kind == "SERIES") {
                    val count = listOf(year, genre, language).count { it.isNotEmpty() } +
                        if (rating > 0) 1 else 0
                    LumenButton(onClick = { advanced = true }, style = LumenButtonStyle.Secondary,
                        modifier = Modifier.testTag("filter-button")
                            .focusRequester(filterButton)) {
                        LumenIcon(LumenIcon.Filter, null)
                        Text(if (count == 0) "Filtrele" else "Filtrele ($count)")
                    }
                }
            }
            CompositionLocalProvider(LocalBringIntoViewSpec provides returnScroll) {
                androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(POSTER_GRID_COLUMNS),
                    state = grid,
                    modifier = Modifier.weight(1f).onSizeChangedAfterLayout { gridWidth = it.width }.testTag("poster-grid").reportScrollPosition(grid).then(gridFocus.modifier)
                        .semantics { pagingWindow = pagingDescription(paged) }.focusRestorer().focusGroup()
                        .categoryFirstDraw(!loading && (count == 0 || positioned && paged[posterTarget] != null)),
                    // TV safe area plus the title/year below the focusable poster.
                    contentPadding = PaddingValues(top = 8.dp, bottom = 64.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    if (loading) loadingCards(224.dp)
                    if (!loading && count == 0) item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                        Column {
                            Text("Eşleşen içerik yok.", color = LumenColors.textSecondary)
                            if (kind.isEmpty()) {
                                val back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                                Button(onClick = { back?.onBackPressed() }, modifier = Modifier.focusRequester(emptyFocus)) { Text("Geri") }
                            }
                        }
                    }
                    items(count, key = { it }, contentType = { if (paged.isLiveSlot(it)) "live" else "poster" }, span = { index ->
                        // The skinny type index remains valid after a page's Item rows are evicted.
                        androidx.compose.foundation.lazy.grid.GridItemSpan(if (paged.isLiveSlot(index)) 2 else 1)
                    }) { index ->
                        val entry = paged[index]
                        if (entry != null && index == posterTarget && positioned && requestPending && !advanced) LaunchedEffect(Unit) {
                            withFrameNanos { }
                            posterFocus.requestFocus()
                            requestPending = false
                        }
                        val cardModifier = Modifier.fillMaxWidth()
                            .then(gridFocus.item(index))
                            .then(if (index == posterTarget) Modifier.focusRequester(posterFocus) else Modifier)
                            .onFocusChanged {
                                if (it.hasFocus) {
                                    paged.focused(index)
                                    if (!requestPending) keepReturnViewport.value = false
                                }
                            }
                        fun saveViewport(item: Item) {
                            returnTarget = Wp17GridReturn(item.id, index, grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
                        }
                        val showDetails: (Item) -> Unit = { saveViewport(it); open(it) }
                        if (paged.isLiveSlot(index)) ChannelCard(model, entry, now,
                            { entry?.let { saveViewport(it); play(it, LiveChannelGroup(paged.loaded().filter { it.kind == "LIVE" }, Q7LiveScope.list(source, category, shelf = shelf))) } }, { lastPoster.value = it.id },
                            modifier = cardModifier.testTag("poster-slot-$index"), operations = { entry?.let(showDetails) })
                        else GridPoster(model, entry, showDetails, { lastPoster.value = it.id },
                            modifier = cardModifier.testTag("poster-slot-$index"),
                            artworkHttp = entry?.source in httpSources, artworkWidth = posterWidth, artworkHeight = posterHeight)
                    }
                }
            }
        }
        if (advanced) {
            LaunchedEffect(advanced) { panelFocus.requestFocusAfterLayout() }
            Box(Modifier.fillMaxSize().focusGroup()) {
                Box(Modifier.fillMaxSize().background(LumenColors.dim))
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                    Panel(
                        Modifier.width(400.dp).fillMaxHeight().testTag("filter-panel")) {
                        LazyColumn(Modifier.fillMaxSize().testTag("filter-fields")
                            .focusRequester(panelFocus).focusGroup()
                            .padding(horizontal = 28.dp, vertical = 27.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            item { Text("İçerik filtreleri", fontSize = 24.sp) }
                            item { Field("Yıl", year, { year = it.take(4) }) }
                            item { Field("Tür", genre, { genre = it }) }
                            item { Field("Dil", language, { language = it }) }
                            item { Button(onClick = { rating = (rating + 1) % 10 }) { Text("Puan ≥ $rating") } }
                            item { Button(onClick = closeFilters) { Text("Sonuçları göster") } }
                        }
                    }
                }
            }
        }
    }
}

/** Resolve item actions/artwork outside the scalar card presentation boundary. */
@Composable
private fun GridPoster(model: LibraryModel, item: Item?, open: (Item) -> Unit,
    focus: (Item) -> Unit, modifier: Modifier, artworkHttp: Boolean,
    artworkWidth: Int, artworkHeight: Int) {
    val card = item?.let { Wp17PosterCard.from(it) }
    val currentItem by rememberUpdatedState(item)
    val currentOpen by rememberUpdatedState(open)
    val observeFocus by rememberUpdatedState(rememberCardFocus(item, focus))
    val currentFocus by rememberUpdatedState(focus)
    val click = remember { { currentItem?.let { currentFocus(it); currentOpen(it) }; Unit } }
    val focused = remember { { value: Boolean -> observeFocus(value) } }
    // remember compares keys structurally: equal Room emissions keep this renderer identity.
    val artwork: @Composable () -> Unit = remember(model, item, artworkHttp, artworkWidth, artworkHeight) {
        {
            if (item == null) LoadingCard(Modifier.fillMaxWidth().aspectRatio(2f / 3f))
            else Poster(model, item, Modifier.fillMaxWidth().aspectRatio(2f / 3f),
                allowHttp = artworkHttp, width = artworkWidth, height = artworkHeight)
        }
    }
    Wp17PosterTile(card, click, focused, modifier, artwork)
}

/** Grid captions reserve their space so a focus change never moves the next row. */
@Composable
internal fun Wp17PosterTile(card: Wp17PosterCard?, click: () -> Unit,
    focus: (Boolean) -> Unit, modifier: Modifier = Modifier, artwork: @Composable () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val loading = stringResource(R.string.screen_loading)
    Column(modifier) {
        FocusCard(onClick = click, modifier = Modifier.fillMaxWidth()
            .semantics { contentDescription = card?.title ?: loading }
            .onFocusChanged { focused = it.isFocused; focus(it.isFocused) }) {
            artwork()
        }
        Column(Modifier.padding(top = Spacing.unit).alpha(if (focused) 1f else 0f)) {
            Text(card?.caption.orEmpty(), style = LumenType.cardTitle, color = LumenColors.textPrimary,
                minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(card?.year.orEmpty(), style = LumenType.meta, minLines = 1, maxLines = 1)
        }
    }
}

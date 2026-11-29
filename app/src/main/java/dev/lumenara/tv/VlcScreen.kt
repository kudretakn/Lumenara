package dev.lumenara.tv

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.*
import dev.lumenara.data.Item
import dev.lumenara.data.wp14SeriesCatalog
import dev.lumenara.data.Wp14SeriesCatalog
import dev.lumenara.design.*
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.lumenara.catalog.*
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.*

/** Only copied values cross from native playback into composition. */
private data class VlcUiState(
    val position: Long = 0,
    val duration: Long = 0,
    val seekable: Boolean = false,
    val audioTrack: Int = -1,
    val textTrack: Int = -1,
)

@Composable
internal fun VlcScreen(
    model: LibraryModel,
    item: Item,
    initial: Long,
    exo: (Long) -> Unit,
    back: () -> Unit,
    group: List<Item>,
    subtitle: androidx.media3.common.MediaItem.SubtitleConfiguration?,
    attachSubtitle: (androidx.media3.common.MediaItem.SubtitleConfiguration?) -> Unit,
    select: (Item, List<Item>) -> Unit,
    zap: (Int) -> Unit,
    liveUrls: LiveUrlCache,
    livePlaying: () -> Unit,
    unsupportedLive: (() -> Unit)? = null,
    next: () -> Unit,
    sleepTimer: dev.lumenara.catalog.SleepTimer,
    sleepTimerVersion: Int,
    onSleepTimerChanged: () -> Unit,
    episodeEnded: () -> Unit,
    delayMs: Long,
    delayReady: Boolean,
    changeSubtitleDelay: (Long) -> Unit,
    ownership: PlaybackOwnership? = null,
    seriesCatalog: Wp14SeriesCatalog? = null,
) {
    val sleepCountdown = sleepTimerVersion.let { sleepTimer.showCountdown() }
    val life by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState(context = Dispatchers.Main.immediate)
    var panel by remember { mutableStateOf(false) }
    LaunchedEffect(sleepCountdown) { if (sleepCountdown) panel = false }
    val routeSession = remember { dev.lumenara.player.api.PlaybackSession() }
    val session = ownership ?: remember(item.id) { PlaybackOwnership(item.id, initial, routeSession) }
    val fullscreen = rememberFullscreenState(item)
    val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
    val episodeCatalog = seriesCatalog ?: rememberWp14SeriesCatalog(if (item.kind == "EPISODE") group else emptyList())
    val currentEpisodeCatalog by rememberUpdatedState(episodeCatalog)
    fun move(delta: Int) {
        if (item.kind == "LIVE") { zap(delta); return }
        scope.launch {
            val rows = if (item.kind == "EPISODE") (episodeCatalog ?: wp14SeriesCatalog(group)).items else group
            val target = rows.indexOfFirst { it.id == item.id }.takeIf { it >= 0 }?.let { rows.getOrNull(it + delta) }
            target?.let { select(it, rows) }
        }
    }
    if (!life.isAtLeast(Lifecycle.State.STARTED)) return
    val numbers = if (item.kind == "LIVE") rememberLiveNumberControl(model, item.source, item.id, select) else null
    val retry = rememberLiveRetry(item.id, ownership = session)
    val context = LocalContext.current
    val composeView = LocalView.current
    val focus = remember { FocusRequester() }
    // View inflation belongs to AndroidView on Main, never pausable/prefetched composition.
    // Playback waits for publication, so null -> view cannot cancel an already-open input.
    val controller = remember(context, model) { Wp18VlcPlayback(context, model) }
    fun handoff(action: () -> Unit) {
        scope.launch {
            controller.awaitHandoff(session)
            action()
        }
    }
    BackHandler { if (panel) panel = false else if (!fullscreen.dismiss()) handoff(back) }
    val outputGeneration by session.outputGeneration.collectAsState()
    var layout by remember(context, outputGeneration) { mutableStateOf<VLCVideoLayout?>(null) }
    val publishLayout = rememberDeferredUiCallback<VLCVideoLayout>(context, outputGeneration) { layout = it }
    val player by controller::player
    val activeMediaId by controller::activeMediaId
    val currentItemId by rememberUpdatedState(item.id)
    var playerUi by remember(item.id, player) { mutableStateOf(VlcUiState()) }
    fun refreshPlayerUi(p: MediaPlayer) {
        requireMainThread()
        if (p !== player || p.isReleased || activeMediaId != item.id) return
        playerUi = VlcUiState(p.time, p.length, p.isSeekable, p.audioTrack, p.spuTrack)
    }
    val refreshCurrentUi by rememberUpdatedState<(MediaPlayer) -> Unit> { refreshPlayerUi(it) }
    val currentLivePlaying by rememberUpdatedState(livePlaying)
    val uiVisible = panel || !fullscreen.guide && !fullscreen.finished && !sleepCountdown && fullscreen.bannerVisible
    LaunchedEffect(player, item.id, uiVisible) {
        val p = player ?: return@LaunchedEffect
        withContext(Dispatchers.Main.immediate) {
            if (uiVisible) wallClockTicks(500).collect { refreshCurrentUi(p) }
        }
    }
    val currentUiVisible by rememberUpdatedState(uiVisible)
    val trackRevision by controller::trackRevision
    var receivedSubtitleDelayUs by remember(item.id, player) { mutableLongStateOf(0L) }
    var frameRate by remember(item.id, retry.generation) { mutableStateOf<Float?>(null) }
    val message by controller::message
    var subtitleNotice by remember(item.id) { mutableStateOf("") }
    val subtitleSearch = rememberSubtitleSearchState(model, item, status = { subtitleNotice = it }) {
        attachSubtitle(it)
        panel = false
    }
    var preferenceKey by remember(item.id) { mutableStateOf("") }
    var audioTracks by remember(item.id) { mutableStateOf(emptyList<MediaPlayer.TrackDescription>()) }
    var textTracks by remember(item.id) { mutableStateOf(emptyList<MediaPlayer.TrackDescription>()) }
    var languages by remember(item.id) { mutableStateOf(emptyMap<Int, String>()) }
    LaunchedEffect(item.id) {
        withContext(Dispatchers.Main.immediate) ui@{
            preferenceKey = model.repo.preferenceKey(item)
        }
    }
    val nativePlaying by controller::nativePlaying
    val inputHasPlayed by controller::inputHasPlayed
    val playbackFocus by controller::playbackFocus
    DisposableEffect(layout) {
        val surface = layout
        onDispose {
            surface?.let(controller::suspendOutput)
        }
    }
    val mediaGeneration by controller::mediaGeneration
    val currentSubtitle by rememberUpdatedState(subtitle)
    var activeSubtitle by remember(player, mediaGeneration, subtitle?.uri) { mutableStateOf(false) }
    var attached by remember(player, mediaGeneration, subtitle?.uri) { mutableStateOf<android.net.Uri?>(null) }
    // Resolution belongs to the subtitle, not the asynchronous player lifetime.
    // Keep a copied content URI alive across input/player recreation.
    var slaveUri by remember(subtitle?.uri, subtitle?.mimeType) { mutableStateOf<android.net.Uri?>(null) }
    var slaveAttempts by remember(player, mediaGeneration, subtitle?.uri) { mutableIntStateOf(0) }
    var tracksBeforeSlave by remember(player, mediaGeneration, subtitle?.uri) { mutableStateOf(emptySet<Int>()) }
    var slaveTrack by remember(player, mediaGeneration, subtitle?.uri) { mutableStateOf<Int?>(null) }
    var awaitingSlaveSelection by remember(player, mediaGeneration, subtitle?.uri) { mutableStateOf(false) }
    var slaveAddedAt by remember(player, mediaGeneration, subtitle?.uri) { mutableLongStateOf(0) }
    // Capture the same player used as the effect key. A coroutine must not read
    // a newly published player while still holding the previous input's state.
    val subtitlePlayer = player.takeIf { activeMediaId == item.id }
    val inputGeneration = mediaGeneration
    // One engine writer: changing the shared delay restarts this effect immediately.
    LaunchedEffect(subtitlePlayer, inputGeneration, delayMs, delayReady, nativePlaying, trackRevision) {
        val p = subtitlePlayer ?: return@LaunchedEffect
        if (!delayReady) return@LaunchedEffect
        withContext(Dispatchers.Main.immediate) {
            requireMainThread()
            if (p !== player || p.isReleased || inputGeneration != mediaGeneration) return@withContext
            val requestedUs = delayMs * 1000
            if (p.spuDelay != requestedUs) p.setSpuDelay(requestedUs)
            receivedSubtitleDelayUs = p.spuDelay
        }
    }
    LaunchedEffect(subtitlePlayer, subtitle?.uri) {
        withContext(Dispatchers.Main.immediate) {
            if (subtitle == null) subtitlePlayer?.takeIf { it === player }?.let { if (it.spuTrack != -1) it.setSpuTrack(-1) }
        }
    }
    LaunchedEffect(context, subtitle?.uri, subtitle?.mimeType) {
        withContext(Dispatchers.Main.immediate) ui@{
            val configuration = subtitle ?: run {
                android.util.Log.d("LumenaraVlc", "subtitle resolve skipped: no subtitle")
                return@ui
            }
            android.util.Log.d("LumenaraVlc", "subtitle resolve start scheme=${configuration.uri.scheme}")
            var cached: java.io.File? = null
            try {
                slaveUri = if (configuration.uri.scheme == "content") withContext(Dispatchers.IO) {
                    val extension = when (configuration.mimeType) {
                        androidx.media3.common.MimeTypes.TEXT_SSA -> ".ass"
                        androidx.media3.common.MimeTypes.TEXT_VTT -> ".vtt"
                        else -> ".srt"
                    }
                    val file = java.io.File.createTempFile("vlc-subtitle-", extension, context.cacheDir)
                    cached = file
                    context.contentResolver.openInputStream(configuration.uri).use { input ->
                        requireNotNull(input) { "Subtitle content unavailable" }
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                    android.net.Uri.fromFile(file)
                } else configuration.uri
                android.util.Log.d("LumenaraVlc", "subtitle resolve ready scheme=${slaveUri?.scheme}")
                awaitCancellation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.d("LumenaraVlc", "subtitle resolve failed scheme=${configuration.uri.scheme} cause=${e.javaClass.simpleName}")
            } finally {
                android.util.Log.d("LumenaraVlc", "subtitle resolve disposed cached=${cached != null}")
                cached?.delete()
            }
        }
    }
    fun refreshSlave(p: MediaPlayer) {
        requireMainThread()
        if (p !== player) return
        val tracks = p.spuTracks?.toList().orEmpty()
        textTracks = tracks
        // addSlave belongs to the current input, not the MediaPlayer. An input
        // can lose its slave without replacing the Java player or subtitle URI.
        if (slaveTrack != null && tracks.none { it.id == slaveTrack }) {
            android.util.Log.d("LumenaraVlc", "subtitle track lost id=$slaveTrack; reattach")
            attached = null
            slaveTrack = null
            tracksBeforeSlave = emptySet()
            slaveAttempts = 0
            awaitingSlaveSelection = false
        }
        if (attached != null) {
            if (slaveTrack == null) {
                slaveTrack = tracks.lastOrNull { it.id >= 0 && it.id !in tracksBeforeSlave }?.id
            }
            slaveTrack?.let { id ->
                if (awaitingSlaveSelection && p.spuTrack != id) {
                    val selected = p.setSpuTrack(id)
                    android.util.Log.d("LumenaraVlc", "subtitle select id=$id result=$selected")
                }
                if (p.spuTrack == id) awaitingSlaveSelection = false
            }
        }
        val selected = p.spuTrack
        activeSubtitle = attached != null && slaveTrack != null && selected == slaveTrack
        android.util.Log.d("LumenaraVlc", "subtitle spuCount=${tracks.count { it.id >= 0 }} selected=$selected")
    }
    val refreshCurrentSlave by rememberUpdatedState<(MediaPlayer) -> Unit> { refreshSlave(it) }
    val resolvedSlaveUri = slaveUri
    LaunchedEffect(subtitlePlayer, inputGeneration, subtitle?.uri, resolvedSlaveUri, nativePlaying, activeSubtitle) {
        val p = subtitlePlayer
        val uri = resolvedSlaveUri
        android.util.Log.d("LumenaraVlc", "subtitle attach effect player=${p != null} generation=$mediaGeneration subtitle=${subtitle != null} resolved=${uri != null} eventPlaying=$nativePlaying")
        if (p == null || uri == null || !nativePlaying || activeSubtitle) return@LaunchedEffect
        var decision = ""
        // The playback effect owns playbackMutex until disposal. Never acquire
        // it here: attachment must run while that input is still playing.
        withContext(Dispatchers.Main.immediate) {
            wallClockTicks(250).takeWhile {
                !activeSubtitle && (if (attached == null) slaveAttempts < 3
                else slaveTrack == null || awaitingSlaveSelection)
            }.collect { now ->
                if (p !== player || inputGeneration != mediaGeneration) return@collect
                // A successful addSlave only queues the request; confirm an actual ES.
                if (attached != null && (slaveTrack == null || awaitingSlaveSelection) && now - slaveAddedAt >= 2000) {
                    android.util.Log.d("LumenaraVlc", "subtitle attach timed out waiting for track attempt=$slaveAttempts")
                    attached = null
                    slaveTrack = null
                    awaitingSlaveSelection = false
                }
                // Playing can precede effect startup or be followed by Opening.
                // Query this input instead of relying on the last delivered event.
                val playing = p.isPlaying
                val nextDecision = when {
                    !playing -> "waiting for native playback (eventPlaying=$nativePlaying)"
                    attached != null -> "attached track=$slaveTrack active=$activeSubtitle"
                    slaveAttempts >= 3 -> "attempts exhausted"
                    else -> "adding slave"
                }
                if (decision != nextDecision) {
                    decision = nextDecision
                    android.util.Log.d("LumenaraVlc", "subtitle attach decision=$decision generation=$mediaGeneration")
                }
                if (playing && attached == null && slaveAttempts < 3) {
                    tracksBeforeSlave = p.spuTracks?.map { it.id }?.toSet().orEmpty()
                    slaveAttempts++
                    val added = p.addSlave(org.videolan.libvlc.interfaces.IMedia.Slave.Type.Subtitle, uri, true)
                    android.util.Log.d("LumenaraVlc", "addSlave result=$added scheme=${uri.scheme} attempt=$slaveAttempts")
                    if (added) {
                        slaveAddedAt = now
                        attached = subtitle?.uri
                        awaitingSlaveSelection = true
                    }
                    refreshCurrentSlave(p)
                }
            }
        }
    }
    val trackSignatures = remember(subtitlePlayer, inputGeneration) { arrayOf("", "") }
    LaunchedEffect(subtitlePlayer, inputGeneration, subtitle?.uri, trackRevision) {
        withContext(Dispatchers.Main.immediate) ui@{
            val p = subtitlePlayer ?: return@ui
            val key = model.repo.preferenceKey(item)
            withContext(Dispatchers.Main.immediate) {
                requireMainThread()
                if (p !== player || inputGeneration != mediaGeneration) return@withContext
                frameRate = p.currentVideoTrack?.takeIf { it.frameRateNum > 0 && it.frameRateDen > 0 }
                    ?.let { it.frameRateNum.toFloat() / it.frameRateDen }
                val audio = p.audioTracks?.toList().orEmpty()
                val text = p.spuTracks?.toList().orEmpty()
                val currentAudio = audio.joinToString { "${it.id}:${it.name}" }
                val currentText = text.joinToString { "${it.id}:${it.name}" }
                val audioChanged = currentAudio != trackSignatures[0]
                if (audioChanged || currentText != trackSignatures[1] || frameRate == null) {
                    audioTracks = audio
                    textTracks = text
                    val media = p.media
                    try {
                        languages = (0 until (media?.trackCount ?: 0)).mapNotNull { index ->
                            media?.getTrack(index)?.let { track -> track.id to track.language.orEmpty() }
                        }.toMap()
                    } finally { media?.release() }
                    val savedAudio = model.prefs.playbackChoice("audio", key)
                    val savedText = model.prefs.playbackChoice("text", key)
                    ensureActive()
                    if (p !== player || p.isReleased || inputGeneration != mediaGeneration) return@withContext
                    trackSignatures[0] = currentAudio
                    trackSignatures[1] = currentText
                    val chosenAudio = audio.filter { trackPreferenceRank(savedAudio, languages[it.id], it.id.toString()) < 2 }
                        .minByOrNull { trackPreferenceRank(savedAudio, languages[it.id], it.id.toString()) }
                        ?: audio.firstOrNull { isTurkish(languages[it.id]) || it.name.contains("Turkish", true) || it.name.contains("Türkçe", true) }
                        ?: audio.firstOrNull { it.id >= 0 }
                    // A subtitle ES change must not reapply the audio default.
                    if (audioChanged) chosenAudio?.let { if (p.audioTrack != it.id) p.setAudioTrack(it.id) }
                    val dubbed = productionName(item.title, item.year).version == AudioVersion.DUBBED ||
                        chosenAudio?.let { isTurkish(languages[it.id]) || it.name.contains("Turkish", true) || it.name.contains("Türkçe", true) } == true
                    // An explicitly attached subtitle takes precedence over automatic language defaults.
                    if (currentSubtitle == null) {
                        if (subtitlesDisabled(savedText, turkishAudio = dubbed, dubbed = false)) {
                            if (p.spuTrack != -1) p.setSpuTrack(-1)
                        } else {
                            val chosenText = text.filter { trackPreferenceRank(savedText, languages[it.id], it.id.toString()) < 2 }
                                .minByOrNull { trackPreferenceRank(savedText, languages[it.id], it.id.toString()) }
                                ?: text.firstOrNull { isTurkish(languages[it.id]) || it.name.contains("Türkçe", true) || it.name.contains("Turkish", true) }
                            val id = chosenText?.id ?: -1
                            if (p.spuTrack != id) p.setSpuTrack(id)
                        }
                    }
                }
                activeSubtitle = attached != null && slaveTrack != null && p.spuTrack == slaveTrack
                if (currentUiVisible) refreshCurrentUi(p)
            }
        }
    }
    LaunchedEffect(subtitleSearch.open, layout, panel, fullscreen.guide, fullscreen.finished, player, retry.generation, retry.reconnecting, sleepCountdown) {
        withContext(Dispatchers.Main.immediate) {
            requireMainThread()
            if (layout != null && !subtitleSearch.open && !panel && !fullscreen.guide && !fullscreen.finished && !sleepCountdown) {
                withFrameNanos { }
                if (!composeView.hasFocus()) composeView.requestFocus()
                val initialGranted = focus.requestFocus()
                android.util.Log.d("LumenaraFocus", "VLC trigger=layout/panel/fullscreen/retry initialGranted=$initialGranted viewHasFocus=${composeView.hasFocus()}")
                // Reclaim Compose focus after native reattachment and reconnect badge removal.
                withFrameNanos { }
                requireMainThread()
                if (!composeView.hasFocus()) composeView.requestFocus()
                val granted = focus.requestFocus()
                android.util.Log.d("LumenaraFocus", "VLC trigger=reattach/retry granted=$granted viewHasFocus=${composeView.hasFocus()}")
            }
        }
    }
    SideEffect {
        controller.currentItemId = { currentItemId }
        controller.currentUiVisible = { currentUiVisible }
        controller.currentLivePlaying = { currentLivePlaying() }
        controller.showPanel = { panel = true }
        controller.markFinished = { fullscreen.finished = currentEpisodeCatalog?.neighbor(item.id, 1) != null }
        controller.episodeEnded = episodeEnded
        controller.refreshCurrentSlave = { refreshCurrentSlave(it) }
        controller.refreshCurrentUi = { refreshCurrentUi(it) }
    }
    LaunchedEffect(controller) {
        try { awaitCancellation() } finally { controller.release() }
    }
    LaunchedEffect(controller, layout, outputGeneration, item.id, item.encryptedUrl, retry.generation) {
        val surface = layout ?: return@LaunchedEffect
        controller.run(item, session, retry, surface, outputGeneration, liveUrls,
            unsupportedLive?.let { fallback -> { handoff(fallback) } })
    }
    Box(
        Modifier.fillMaxSize()
            .background(androidx.compose.ui.graphics.Color.Black)
            .focusRequester(focus)
            .testTag("vlc-player")
            .semantics {
                this[SubtitleEngineDelayUs] = receivedSubtitleDelayUs
                contentDescription = "Tam ekran oynatıcı"
                if (activeSubtitle) stateDescription = "İndirilen altyazı etkin"
            }
            .onPreviewKeyEvent {
                if (subtitleSearch.open || sleepCountdown) return@onPreviewKeyEvent false
                val key = it.nativeKeyEvent
                val code = key.keyCode
                if (!panel && fullscreen.key(key, item.kind == "LIVE", ::move, { panel = true },
                        { delta -> player?.let { p -> p.setTime((p.time + delta).coerceAtLeast(0)) } }, { event -> numbers?.key(event) == true })) true
                else if (code in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                    if (key.action == KeyEvent.ACTION_UP && player != null) {
                        if (code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                            code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && playbackFocus?.wantsPlay != true)
                            playbackFocus?.play() else playbackFocus?.pause()
                    }
                    true
                } else false
            }
            .focusable()
    ) {
        key(outputGeneration) {
            AndroidView(
                factory = { viewContext ->
                    requireMainThread()
                    VLCVideoLayout(viewContext).apply {
                        // VLC adds native SurfaceViews after attachViews; keep remote focus in Compose.
                        descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        isFocusable = false
                        isFocusableInTouchMode = false
                    }.also(publishLayout)
                },
                update = {
                    requireMainThread()
                    it.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    it.isFocusable = false
                    it.isFocusableInTouchMode = false
                },
                onRelease = { controller.suspendOutput(it) },
                modifier = Modifier.fillMaxSize().focusProperties { canFocus = false },
            )
        }
        if (!panel && !sleepCountdown) FullscreenOverlay(model, item, group, fullscreen, select, { panel = true },
            playerUi.position, playerUi.duration,
            if (item.kind == "EPISODE" && episodeCatalog?.neighbor(item.id, 1) != null) next else null,
            episodeCatalog = episodeCatalog)
        FrameRateMatch(model, item.kind, frameRate, layout)
        Reconnecting(retry)
        numbers?.let { NumberEntry(it) }
        SubtitleNotice(subtitleNotice) { subtitleNotice = "" }
        SleepTimerCard(sleepTimer, sleepTimerVersion, onSleepTimerChanged) {
            sleepTimer.cancel()
            onSleepTimerChanged()
        }
        val optionsState = rememberLazyListState()
        LaunchedEffect(panel) { if (!panel) optionsState.requestScrollToItem(0) }
        if (panel && !subtitleSearch.open) {
            val first = remember { FocusRequester() }
            var audioExpanded by remember { mutableStateOf(false) }
            var textExpanded by remember { mutableStateOf(false) }
            val audioFocus = remember { FocusRequester() }
            val textFocus = remember { FocusRequester() }
            BackHandler(audioExpanded || textExpanded) {
                if (textExpanded) { textExpanded = false; textFocus.requestFocus() }
                else { audioExpanded = false; audioFocus.requestFocus() }
            }
            LaunchedEffect(Unit) {
                withFrameNanos { }
                if (!subtitleSearch.restore) first.requestFocus()
            }
            LazyColumn(
                state = optionsState,
                modifier = Modifier.align(Alignment.CenterEnd).width(400.dp).fillMaxHeight().background(LumenColors.surface1).testTag("player-options").padding(horizontal = Spacing.titleGap, vertical = Spacing.screenVertical)
                    .focusProperties { onExit = { cancelFocusChange() } }.focusGroup(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item {
                    Text("Seçenekler", style = LumenType.title)
                    Text(playbackDisplayTitle(item), style = LumenType.cardTitle, maxLines = 2)
                    if (message.isNotEmpty()) Text(message, color = LumenColors.accent)
                }
                item { PlaybackSection("OYNATICI") }
                item { SleepTimerChoices(sleepTimer, item.kind == "EPISODE", onSleepTimerChanged) }
                item {
                    PlayerOption(modifier = Modifier.focusRequester(first), onClick = { panel = false }) {
                        Text("Yayına dön")
                    }
                }
                if (message.isNotEmpty()) item {
                    PlayerOption(onClick = { controller.message = ""; panel = false; retry.manual() }) { Text("Yeniden dene") }
                }
                item {
                    PlayerOption(onClick = {
                        val time = player?.takeIf { activeMediaId == item.id && inputHasPlayed }?.time?.takeIf { it >= 0 }
                        val position = time ?: session.startPosition(-1)
                        handoff { exo(position) }
                    }) { Text("Motor: VLC/Media3") }
                }
                item { VersionChoice(model, item) { version ->
                    scope.launch {
                        val snapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                            player?.takeIf { activeMediaId == item.id && inputHasPlayed }
                                ?.let { p ->
                                    session.captureCurrent(p.time, p.length)
                                }
                        }
                        if (snapshot != null)
                            model.repo.updateMark(item.id) { it.copy(position = snapshot.position, duration = snapshot.duration) }
                        val rows = if (version.kind == "EPISODE") wp14SeriesCatalog(model.repo.episodeSnapshot(version.parent)).items else group
                        select(version, rows)
                    }
                } }
                item { PlaybackSection("ALTYAZI") }
                item { SubtitleSearch(subtitleSearch) }
                item { Subtitles { configuration -> scope.launch {
                    model.prefs.set("text_$preferenceKey", if (configuration == null) "off" else "tr")
                    attachSubtitle(configuration)
                } } }
                player?.let { p ->
                    if (item.introStartMs >= 0)
                        item {
                            IntroSkip(item, playerUi.position, playerUi.duration) {
                                if (p !== player) return@IntroSkip
                                p.setTime(item.introEndMs)
                                panel = false
                            }
                        }
                    item { PlaybackSection("GÖRÜNTÜ") }
                    item {
                        PlayerOption(onClick = { if (playbackFocus?.wantsPlay == true) playbackFocus?.pause() else playbackFocus?.play() }) {
                            Text("Duraklat / devam")
                        }
                    }
                    if (playerUi.seekable)
                        item {
                            Column {
                                PlayerOption(onClick = { if (p === player) p.setTime((p.time - 10000).coerceAtLeast(0)) }) {
                                    Text("−10 sn")
                                }
                                PlayerOption(onClick = { if (p === player) p.setTime(p.time + 10000) }) { Text("+10 sn") }
                            }
                        }
                    item { PlaybackSection("SES") }
                    item {
                        PlayerOption(onClick = { audioExpanded = !audioExpanded },
                            modifier = Modifier.focusRequester(audioFocus), icon = LumenIcon.Audio) {
                            Text("Ses", Modifier.weight(1f))
                            Text(audioTracks.firstOrNull { it.id == playerUi.audioTrack }?.name.orEmpty(),
                                style = LumenType.meta, maxLines = 1, modifier = Modifier.weight(1f))
                        }
                    }
                    if (audioExpanded) items(audioTracks) { track ->
                        PlayerOption(onClick = {
                            if (p !== player) return@PlayerOption
                            p.setAudioTrack(track.id)
                            refreshCurrentUi(p)
                            audioExpanded = false
                            audioFocus.requestFocus()
                            scope.launch { model.prefs.set("audio_$preferenceKey", trackChoice(languages[track.id], track.id.toString())) }
                        }) {
                            Text("Ses · ${languageName(languages[track.id])} · ${track.name}")
                        }
                    }
                    item { PlaybackSection("ALTYAZI") }
                    item {
                        PlayerOption(onClick = { textExpanded = !textExpanded },
                            modifier = Modifier.focusRequester(textFocus), icon = LumenIcon.Subtitles) {
                            Text("Altyazı", Modifier.weight(1f))
                            Text(textTracks.firstOrNull { it.id == playerUi.textTrack }?.name ?: "Kapalı",
                                style = LumenType.meta, maxLines = 1, modifier = Modifier.weight(1f))
                        }
                    }
                    if (textExpanded) items(textTracks) { track ->
                        PlayerOption(onClick = {
                            if (p !== player) return@PlayerOption
                            p.setSpuTrack(track.id)
                            refreshCurrentUi(p)
                            textExpanded = false
                            textFocus.requestFocus()
                            scope.launch { model.prefs.set("text_$preferenceKey", if (track.id < 0) "off" else trackChoice(languages[track.id], track.id.toString())) }
                        }) {
                            Text(if (track.id < 0) "Altyazıyı kapat" else "Altyazı · ${languageName(languages[track.id])} · ${track.name}")
                        }
                    }
                    item {
                        SubtitleDelayControls(delayMs, delayReady, changeSubtitleDelay)
                    }
                }
            }
        }
        SubtitleResults(subtitleSearch, panel, focus)
    }
}

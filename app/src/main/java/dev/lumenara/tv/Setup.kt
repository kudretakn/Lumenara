package dev.lumenara.tv

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.*
import androidx.tv.material3.*
import dev.lumenara.data.*
import dev.lumenara.design.*
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers

@Composable
internal fun Field(
    label: String,
    value: String,
    change: (String) -> Unit,
    secret: Boolean = false,
    tag: String = "setup-field",
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    keyboardType: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
    onDone: (() -> Unit)? = null,
) {
    var focus by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    Column(Modifier.fillMaxWidth().background(LumenColors.surface3, RoundedCornerShape(Radii.button))
        .border(2.dp, if (focus) LumenColors.focus else androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(Radii.button))
        .padding(horizontal = Spacing.cardGap, vertical = Spacing.unit)) {
        Text(label, color = LumenColors.textSecondary, style = LumenType.caption)
        BasicTextField(
            value = value,
            onValueChange = change,
            modifier = modifier.fillMaxWidth().heightIn(min = 28.dp)
                .onFocusChanged { focus = it.isFocused }
                .testTag(tag).semantics { contentDescription = label },
            textStyle = LumenType.body.copy(color = LumenColors.textPrimary),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(LumenColors.focus),
            singleLine = true,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrectEnabled = false,
                imeAction = if (onDone == null) ImeAction.Next else ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); onDone?.invoke() }),
            visualTransformation = if (secret && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        )
        if (secret) LumenButton(enabled = enabled, style = LumenButtonStyle.Secondary,
            onClick = { visible = !visible }, modifier = Modifier.testTag("setup-password-visibility")) {
            Text(if (visible) "Şifreyi gizle" else "Şifreyi göster")
        }
    }
}

@Composable
internal fun Setup(model: LibraryModel, sources: List<Source>, openRestore: () -> Unit, openHome: () -> Unit) {
    val context = LocalContext.current
    DisposableEffect(model) {
        model.setupPlayback.enterSetup()
        onDispose { model.setupPlayback.leaveSetup() }
    }
    var confirmedSpec by remember { mutableStateOf<SourceSpec?>(null) }
    var confirmedAccount by remember { mutableStateOf<XtreamAccount?>(null) }
    var method by rememberSaveable { mutableStateOf<String?>(null) }
    var needsCredentials by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<String?>(null) }
    val busy by model.busy.collectAsState(context = Dispatchers.Main.immediate)
    val notice by model.notice.collectAsState(context = Dispatchers.Main.immediate)
    val stage by model.importProgress.stage.collectAsState(context = Dispatchers.Main.immediate)
    val probedAccount by model.importProgress.account.collectAsState(context = Dispatchers.Main.immediate)
    val currentSpec = SourceSpec(address.trim(), true,
        if (method != "Dosya" && needsCredentials) user.trim() else "",
        if (method != "Dosya" && needsCredentials) pass else "")
    val confirming = confirmedSpec == currentSpec && confirmedAccount != null
    val accountDisplay = if (confirming) confirmedAccount else probedAccount
    val first = remember { FocusRequester() }
    val addressFocus = remember { FocusRequester() }
    val submitFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    val editFocus = remember { FocusRequester() }
    val parsed = remember(address) { runCatching { SourceAddress.parse(address) }.getOrNull() }
    val credentialsVisible = method != "Dosya" && needsCredentials
    val valid = address.isNotBlank() && (method == "Dosya" || parsed != null) &&
        (!credentialsVisible || user.isNotBlank() && pass.isNotEmpty())
    val formState = rememberLazyListState()
    val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
    fun editAddress() {
        model.notice.value = ""
        scope.launch {
            formState.animateScrollToItem(0)
            withFrameNanos { }
            if (method == "Dosya") first.requestFocus() else addressFocus.requestFocus()
        }
    }
    fun focusSubmit() {
        if (valid) scope.launch {
            formState.animateScrollToItem((if (credentialsVisible) 5 else 3) + if (accountDisplay != null) 1 else 0)
            withFrameNanos { }
            submitFocus.requestFocus()
        }
    }
    LaunchedEffect(address) {
        parsed?.let {
            if (it.user.isNotEmpty()) user = it.user
            if (it.password.isNotEmpty()) pass = it.password
        }
    }
    LaunchedEffect(method) {
        formState.scrollToItem(0)
        withFrameNanos { }
        if (method == null || method == "Dosya") first.requestFocus() else addressFocus.requestFocus()
    }
    LaunchedEffect(notice) {
        if (notice in listOf(SourceError.CREDENTIALS_REQUIRED.text, SourceError.CREDENTIALS.text)) needsCredentials = true
    }
    LaunchedEffect(busy, notice, credentialsVisible, confirming) {
        if (confirming && !busy && notice.isEmpty()) {
            focusSubmit()
        } else if (notice == "İşlem iptal edildi." && !busy && method != null) {
            focusSubmit()
        } else if (busy || notice.isNotEmpty() && method != null) {
            val count = if (method == null) 4 else 5 +
                if (credentialsVisible) 2 else if (method != "Dosya") 1 else 0
            val accountRows = if (accountDisplay != null) 1 else 0
            formState.animateScrollToItem(count + accountRows)
            withFrameNanos { }
            if (busy) cancelFocus.requestFocus()
            else if (notice !in listOf("Kaynak eklendi.", "Kaynak güncellendi.", "İşlem iptal edildi.")) editFocus.requestFocus()
        }
    }
    BackHandler(busy || method != null) {
        if (busy) model.cancelJob() else { method = null; model.notice.value = "" }
    }
    fun choose(type: String) {
        editing = null
        method = type
        address = ""
        name = ""
        user = ""
        pass = ""
        needsCredentials = false
        model.notice.value = ""
        model.importProgress.reset()
        confirmedSpec = null
        confirmedAccount = null
    }
    fun submit() {
        if (!valid || busy) return
        if (method != "Dosya" && context.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork == null) {
            model.notice.value = SourceError.OFFLINE.text
            return
        }
        val spec = SourceSpec(address.trim(), true,
            if (credentialsVisible) user.trim() else "", if (credentialsVisible) pass else "")
        val id = editing
        val sourceName = name
        val confirmed = confirming
        if (confirmed) { confirmedSpec = null; confirmedAccount = null }
        model.job("") {
            model.setupPlayback.stopAndAwait()
            if (!confirmed) {
                val account = model.repo.probeSourceAccount(spec, model.importProgress)
                if (account != null) {
                    confirmedSpec = spec
                    confirmedAccount = account
                    return@job
                }
            }
            if (id == null) model.repo.add(sourceName, spec, model.importProgress)
            else model.repo.editSource(id, sourceName, spec, model.importProgress)
            editing = null
            pass = ""
            address = ""
            name = ""
            model.notice.value = if (id == null) "Kaynak eklendi." else "Kaynak güncellendi."
            openHome()
        }
    }
    val file =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                    .onSuccess { address = uri.toString() }
                    .onFailure {
                        model.notice.value =
                            "Kalıcı dosya erişimi alınamadı. Başka bir belge sağlayıcısı seçin."
                    }
            }
        }
    Row(Modifier.fillMaxSize().testTag("setup-screen"), horizontalArrangement = Arrangement.spacedBy(Spacing.titleGap)) {
        LazyColumn(
            modifier = Modifier.weight(if (method == null) .56f else .66f).testTag("source-setup"),
            state = formState,
            verticalArrangement = Arrangement.spacedBy(Spacing.cardGap),
            contentPadding = PaddingValues(bottom = Spacing.titleGap),
        ) {
            if (method == null) {
                item { Text("Hoş geldiniz", style = LumenType.display, color = LumenColors.textPrimary) }
                item { Text("Sağlayıcınızın adresini girin; kanallar, filmler ve diziler tek yerde.", style = LumenType.body, color = LumenColors.textSecondary) }
                item {
                    LumenButton(enabled = !busy, onClick = { choose("Adres") },
                        modifier = Modifier.focusRequester(first).testTag("setup-add-m3u")) {
                        Text(stringResource(R.string.setup_add_source))
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.unit)) {
                        LumenButton(enabled = !busy, onClick = { choose("Dosya") }, style = LumenButtonStyle.Secondary) { Text("Dosyadan") }
                        LumenButton(enabled = !busy, onClick = openRestore,
                            style = LumenButtonStyle.Secondary, modifier = Modifier.testTag("setup-restore")) { Text("Yedekten geri yükle") }
                    }
                }
            } else {
                item {
                    Text(if (editing == null) "Kaynak ekle" else "Kaynağı düzenle", style = LumenType.title)
                    Text(stringResource(R.string.setup_address_help), style = LumenType.meta, color = LumenColors.textSecondary)
                }
                item {
                    if (method == "Dosya") LumenButton(enabled = !busy, style = LumenButtonStyle.Secondary,
                        modifier = Modifier.focusRequester(first), onClick = {
                            runCatching { file.launch(arrayOf("*/*")) }.onFailure {
                                model.notice.value = "Bu TV’de belge seçici bulunamadı."
                            }
                        }) { Text(if (address.isEmpty()) "M3U dosyası seç" else "Dosyayı değiştir") }
                    else Field(stringResource(R.string.setup_address), address, {
                        address = it; needsCredentials = false; model.notice.value = ""; model.importProgress.reset()
                    }, tag = "setup-address", modifier = Modifier.focusRequester(addressFocus), enabled = !busy,
                        keyboardType = KeyboardType.Uri, onDone = ::focusSubmit)
                }
                if (credentialsVisible) {
                    item { Field("Kullanıcı adı", user, { user = it; confirmedSpec = null; model.importProgress.reset() }, tag = "setup-user", enabled = !busy) }
                    item { Field("Şifre", pass, { pass = it; confirmedSpec = null; model.importProgress.reset() }, secret = true, tag = "setup-password",
                        enabled = !busy, onDone = ::focusSubmit) }
                }
                item { Field(stringResource(R.string.setup_optional_name), name, { name = it }, tag = "setup-name",
                    enabled = !busy, onDone = ::focusSubmit) }
                if (accountDisplay != null) item {
                    Text(accountDisplay.summary(), style = LumenType.meta, color = LumenColors.textSecondary,
                        modifier = Modifier.testTag("setup-account"))
                    accountDisplay.details()?.let { Text(it, style = LumenType.meta, color = LumenColors.textSecondary) }
                    if (confirming) Text("Hesap bilgilerini kontrol edip kaydetmeyi onaylayın.", style = LumenType.meta)
                }
                item {
                    LumenButton(modifier = Modifier.focusRequester(submitFocus).testTag("setup-submit"),
                        enabled = !busy && valid, onClick = ::submit) {
                        Text(if (confirming) "Onayla ve kaydet" else stringResource(R.string.setup_test_save))
                    }
                }
                if (!credentialsVisible && method != "Dosya") item {
                    LumenButton(enabled = !busy, style = LumenButtonStyle.Secondary,
                        onClick = { needsCredentials = true }) { Text("Hesap bilgisi ekle") }
                }
                item {
                    LumenButton(enabled = !busy, onClick = { method = null; model.notice.value = "" },
                        style = LumenButtonStyle.Secondary) { Text("Geri") }
                }
            }
            if (busy) item {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.unit)) {
                    LumenIcon(LumenIcon.Clock, null, tint = LumenColors.textSecondary)
                    Text(stage.ifEmpty { "İşlem sürüyor…" }, style = LumenType.meta)
                }
                LumenButton(style = LumenButtonStyle.Secondary, onClick = model::cancelJob,
                    modifier = Modifier.focusRequester(cancelFocus).testTag("setup-cancel")) { Text("İptal et") }
            }
            if (notice.isNotEmpty()) item {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.unit)) {
                    val success = notice in listOf("Kaynak eklendi.", "Kaynak güncellendi.")
                    LumenIcon(if (success) LumenIcon.Check else LumenIcon.Info, null,
                        tint = if (success) LumenColors.success else LumenColors.error)
                    Text(notice, style = LumenType.meta, modifier = Modifier.testTag("setup-notice"))
                }
                if (!busy && method != null && notice !in listOf("Kaynak eklendi.", "Kaynak güncellendi.", "İşlem iptal edildi.")) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.unit)) {
                        LumenButton(enabled = valid, onClick = ::submit,
                            modifier = Modifier.testTag("setup-retry")) { Text(stringResource(R.string.screen_retry)) }
                        LumenButton(onClick = ::editAddress, style = LumenButtonStyle.Secondary,
                            modifier = Modifier.focusRequester(editFocus).testTag("setup-edit")) { Text("Düzenle") }
                    }
                }
            }
            items(sources, key = { it.id }) { source ->
                var guideInput by remember { mutableStateOf(false) }
                val limit by
                    remember(source.id) { model.prefs.connections(source.id) }.collectAsState(1, context = Dispatchers.Main.immediate)
                val configuredLimit by
                    remember(source.id) { model.prefs.text("limit_${source.id}", "1") }
                        .collectAsState("1", context = Dispatchers.Main.immediate)
                val savedAccount by remember(source.id) { model.prefs.text("account_${source.id}") }
                    .collectAsState("", context = Dispatchers.Main.immediate)
                val account = remember(savedAccount) { XtreamAccount.decode(savedAccount) }
                val sync by
                    remember(source.id) { model.prefs.text("sync_${source.id}") }.collectAsState("", context = Dispatchers.Main.immediate)
                val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
                var guideAddress by remember { mutableStateOf("") }
                Column {
                    Text(source.name, style = LumenType.cardTitle)
                    account?.let { Text(it.summary(), style = LumenType.meta, color = LumenColors.textSecondary,
                        modifier = Modifier.testTag("source-account-${source.id}"))
                        it.details()?.let { details -> Text(details, style = LumenType.meta, color = LumenColors.textSecondary) }
                    }
                    if (sync.isNotEmpty()) Text(sync, color = LumenColors.accent)
                    Text(
                        "${source.count} içerik · ${DateFormat.getDateTimeInstance().format(Date(source.refreshed))}",
                        color = LumenColors.textSecondary,
                    )
                    LumenButton(
                            style = LumenButtonStyle.Secondary,
                        onClick = {
                            scope.launch {
                                model.prefs.set(
                                    "limit_${source.id}",
                                    ((configuredLimit.toIntOrNull() ?: 1) % 4 + 1).toString(),
                                )
                            }
                        }
                    ) {
                        Text("Bağlantı sınırı · $configuredLimit (kullanılabilir $limit)")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LumenButton(style = LumenButtonStyle.Secondary, enabled = !busy,
                            modifier = Modifier.testTag("source-edit-${source.id}"), onClick = {
                                model.job("") {
                                    val spec = model.repo.sourceSpec(source.id)
                                    confirmedSpec = null
                                    confirmedAccount = null
                                    editing = source.id
                                    method = if (spec.address.startsWith("content://")) "Dosya" else "Adres"
                                    needsCredentials = spec.user.isNotEmpty()
                                    name = source.name
                                    address = spec.address
                                    user = spec.user
                                    pass = spec.password
                                }
                            }) { Text("Düzenle") }
                        LumenButton(
                            style = LumenButtonStyle.Secondary,
                            enabled = !busy,
                            onClick = {
                                model.job("Liste yenilendi.") {
                                    model.setupPlayback.stopAndAwait()
                                    model.repo.refresh(source.id, model.importProgress)
                                    model.repo.refreshGuides(source.id, model.importProgress)
                                }
                            },
                        ) {
                            Text("Yenile")
                        }
                        LumenButton(enabled = !busy, onClick = { guideInput = !guideInput }) {
                            Text("EPG ekle")
                        }
                        LumenButton(
                            style = LumenButtonStyle.Secondary,
                            enabled = !busy,
                            onClick = {
                                if (pendingDelete == source.id)
                                    model.job("Kaynak silindi.") {
                                        model.repo.remove(source.id)
                                        pendingDelete = ""
                                    }
                                else pendingDelete = source.id
                            },
                        ) {
                            Text(if (pendingDelete == source.id) "Silmeyi onayla" else "Sil")
                        }
                        if (pendingDelete == source.id)
                            LumenButton(onClick = { pendingDelete = "" }) { Text("Vazgeç") }
                    }
                    if (guideInput) {
                        Field(
                            "XMLTV adresi (Xtream rehberi için boş bırakın)",
                            guideAddress,
                            { guideAddress = it },
                        )
                        LumenButton(
                            style = LumenButtonStyle.Secondary,
                            enabled = !busy,
                            onClick = {
                                model.job("Rehber güncellendi.") {
                                    model.repo.addGuide(source.id, guideAddress.trim())
                                    guideInput = false
                                    guideAddress = ""
                                }
                            },
                        ) {
                            Text("Rehberi al")
                        }
                    }
                }
            }
        }
        Panel(Modifier.weight(if (method == null) .44f else .34f).fillMaxHeight()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing.titleGap),
                verticalArrangement = Arrangement.spacedBy(Spacing.cardGap), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Telefonla ekle", style = LumenType.title)
                Text("Telefonunuzla okutun, adresi oradan yapıştırın.", style = LumenType.meta, textAlign = TextAlign.Center)
                PairPanel(enabled = !busy) { paired ->
                    editing = null
                    method = "Adres"
                    name = paired.name
                    address = paired.spec.address
                    user = paired.spec.user
                    pass = paired.spec.password
                    needsCredentials = user.isNotEmpty() || pass.isNotEmpty()
                    model.notice.value = ""
                    editAddress()
                }
            }
        }
    }
}

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package org.iz.navigation.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.iz.navigation.data.*
import org.iz.navigation.integration.*
import org.iz.navigation.integration.osm.OsmAuthManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.iz.navigation.power.PostJourneyAnalysis
import org.iz.navigation.power.AnalysisPhase
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> if (baseContext !== this) baseContext.findActivity() else null
    else -> null
}

@Composable
internal fun OsmSearchDialog(
    onDismiss: () -> Unit,
    onSelect: (SelectedOsmPlace) -> Unit,
    initialQuery: String = "",
    searchPlaces: (suspend (String) -> List<SelectedOsmPlace>)? = null,
    searchWithDiagnostics: SearchWithDiagnostics? = null,
) {
    val scope = rememberCoroutineScope()
    val controller = rememberPhonePlaceSearch(scope, initialQuery, searchPlaces, searchWithDiagnostics)
    val searchState by controller.state.collectAsStateWithLifecycle()
    val results = searchState.results
    val busy = searchState.busy
    val searched = searchState.searched
    val error = searchState.error
    val generalSearch = searchState.diagnostic?.takeIf { it.isGeneralSearch }
    val submission = searchState.submissionId
    val selectResult: (SelectedOsmPlace) -> Unit = {
        if (controller.canSelect(submission, it)) onSelect(it)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(decorFitsSystemWindows = false),
    ) {
        // A full-height host makes IME insets independent of the changing result content.
        // Only the surface wraps its contents; its body receives the space left by title/footer.
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(vertical = 12.dp)
            .testTag("osm-search-viewport")
            .pointerInput(onDismiss) { detectTapGestures { onDismiss() } },
            contentAlignment = Alignment.Center) {
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("osm-search-surface")
                    .semantics { paneTitle = "Yer ara" }
                    .pointerInput(Unit) { detectTapGestures { /* Absorb taps on blank surface space. */ } },
                shape = AlertDialogDefaults.shape,
                color = AlertDialogDefaults.containerColor,
                tonalElevation = AlertDialogDefaults.TonalElevation,
            ) {
                Column(Modifier.padding(24.dp)) {
                    Text("Nereye?", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
                        color = AlertDialogDefaults.titleContentColor)
                    Spacer(Modifier.height(16.dp))
                    CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).testTag("osm-search-content"),
                                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                CommonPlaceQuery(searchState.query, busy, controller::edit,
                                    controller::submit, "osm-search")
                                generalSearch?.let { GeneralPlaceSearchNotice(it, "osm-search") }
                                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("osm-search-progress"))
                                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("osm-search-error")) }
                                if (searched && results.isEmpty() && !busy && error == null) Text(
                                    if (generalSearch != null) "Genel arama sonucu bulunamadı." else "Yer bulunamadı. Haritadan bir nokta seçebilirsin.",
                                    modifier = Modifier.testTag("osm-search-empty"),
                                )
                                searchState.diagnostic?.let {
                                    SearchDiagnosticDetails(it, searchState.submissionId, "osm-search")
                                }
                                LazyColumn(Modifier.heightIn(max = 320.dp).testTag("osm-search-results"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (searchState.earlierLocalResults.isNotEmpty()) {
                                        item { EarlierLocalPlaceSearchHeading() }
                                        items(searchState.earlierLocalResults) { CommonPlaceResult(it, selectResult) }
                                    }
                                    if (generalSearch != null && results.isNotEmpty()) item { GeneralPlaceSearchHeading() }
                                    items(results) { CommonPlaceResult(it, selectResult) }
                                }
                                Text("Arama Nominatim üzerinden yapılır. Sonuçlar © OpenStreetMap katkıcıları.", style = MaterialTheme.typography.bodySmall,
                                    color = Muted, modifier = Modifier.testTag("osm-search-attribution"))
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                            Text("Kapat")
                        }
                    }
                }
            }
        }
    }

}

internal fun ContributionKind.label(): String = when (this) {
    ContributionKind.MISSING_PLACE -> "Eksik yer"
    ContributionKind.WRONG_DETAILS -> "Yanlış ad veya konum"
    ContributionKind.CLOSED_PLACE -> "Kapanmış yer"
    ContributionKind.OTHER -> "Diğer harita hatası"
}

internal fun ContributionStatus.label(): String = when (this) {
    ContributionStatus.DRAFT -> "Taslak"
    ContributionStatus.SENDING -> "Gönderiliyor"
    ContributionStatus.SENT -> "Gönderildi"
    ContributionStatus.FAILED -> "Gönderilemedi"
    ContributionStatus.UNKNOWN -> "Sonuç kontrol edilmeli"
}

@Composable
internal fun ContributionLocationPicker(initial: SelectedOsmPlace?, placeId: String?, onDismiss: () -> Unit, onChoose: (ContributionDraft) -> Unit) {
    var coordinate by remember { mutableStateOf(initial?.let { GeoCoordinate(it.latitude, it.longitude) }) }
    var selection by remember { mutableStateOf(initial) }
    var showHelp by remember { mutableStateOf(false) }
    FullscreenMapDialog(
        title = "Gözleminin konumunu seç",
        onDismiss = onDismiss,
        actions = { TextButton(onClick = { showHelp = true }) { Text("Yardım") } },
        bottomBar = {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(selection?.name ?: coordinate?.let { String.format(Locale.ROOT, "%.6f, %.6f", it.latitude, it.longitude) }
                    ?: "Henüz bir nokta seçilmedi.", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                Button(enabled = coordinate != null, modifier = Modifier.fillMaxWidth(), onClick = {
                    val pin = coordinate ?: return@Button
                    onChoose(ContributionDraft(placeId = placeId, latitude = pin.latitude, longitude = pin.longitude,
                        observedAt = System.currentTimeMillis(), kind = if (selection?.osmRef == null) ContributionKind.MISSING_PLACE else ContributionKind.WRONG_DETAILS,
                        text = "", osmType = selection?.osmRef?.type, osmId = selection?.osmRef?.id))
                }) { Text("Bu konum için gözlem yaz") }
            }
        },
    ) { mapModifier ->
        val marker = remember(coordinate, selection) {
            coordinate?.let { Place(name = selection?.name ?: "Bildirim konumu", latitude = it.latitude, longitude = it.longitude) }
        }
        DiaryMap(emptyList(), listOfNotNull(marker), mapModifier,
            onMapLongClick = { coordinate = it; selection = null },
            onOsmPlaceClick = { selection = it; coordinate = GeoCoordinate(it.latitude, it.longitude) },
            focusCurrentLocation = initial == null,
            expandable = false)
    }
    if (showHelp) AlertDialog(
        onDismissRequest = { showHelp = false },
        title = { Text("Gözleminin konumunu seç") },
        text = { Text("Bir mekâna dokun veya noktayı belirlemek için haritaya uzun bas. Kişisel günlük bilgileri bildirime eklenmez.") },
        confirmButton = { TextButton(onClick = { showHelp = false }) { Text("Tamam") } },
    )
}

@Composable
private fun OsmPopup(onDismiss: () -> Unit, busy: Boolean = false, fullScreen: Boolean = false,
    content: @Composable ColumnScope.() -> Unit) {
    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = !busy, dismissOnClickOutside = !busy),
    ) {
        Surface(
            modifier = if (fullScreen) Modifier.fillMaxSize().systemBarsPadding().imePadding()
                else Modifier.padding(16.dp).widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
        }
    }
}

@Composable
internal fun ContributionEditor(initial: ContributionDraft, connected: Boolean, busy: Boolean,
    onDismiss: () -> Unit, onSave: (ContributionDraft) -> Unit, onPublish: (ContributionDraft) -> Unit, onLogin: (ContributionDraft) -> Unit,
    authError: String? = null, liveBaseline: () -> ContributionDraft = { initial },
    liveBusy: () -> Boolean = { busy }) {
    var text by rememberSaveable(initial.id) { mutableStateOf(initial.text) }
    var kind by rememberSaveable(initial.id) { mutableStateOf(initial.kind) }
    var preview by remember(initial.id) { mutableStateOf(false) }
    var reviewed by remember(initial.id) { mutableStateOf(false) }
    var previewAccount by remember(initial.id) { mutableStateOf<org.iz.navigation.integration.osm.OsmCredentials?>(null) }
    val draft = initial.copy(text = text.trim(), kind = kind)
    val valid = draft.text.isNotBlank() && draft.text.length <= 2000
    val context = LocalContext.current
    val auth = remember(context) { OsmAuthManager.get(context) }
    val account by auth.communitySessionSource.sessions.collectAsStateWithLifecycle()
    val authState by auth.state.collectAsStateWithLifecycle()
    LaunchedEffect(account) { preview = false; reviewed = false }
    val exit = OsmDraftExitOwner("osm-contribution/" + initial.id,
        accountKey = { auth.communitySessionSource.sessions.value?.let { it.userId.toString() + ":" + it.generation } },
        working = { listOf(text.trim(), kind) },
        baseline = { liveBaseline().let { listOf(it.text, it.kind) } },
        busy = { liveBusy() || auth.state.value.busy },
        discard = { liveBaseline().let { text = it.text; kind = it.kind } })
    OsmPopup(onDismiss = { if (preview) preview = false else exit(onDismiss) }, busy = busy, fullScreen = true) {
            OsmEditorHeading(if (preview) "OSM gönderim önizlemesi" else "Harita notu ve konum seçimi", !busy) {
                if (preview) preview = false else exit(onDismiss)
            }
            authError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("Bağlı hesap", style = MaterialTheme.typography.labelLarge)
            Text(authState.user?.displayName ?: if (connected) "OSM hesabı bağlı" else "Hesap bağlanmadı")
            if (preview) {
                Text(kind.label(), style = MaterialTheme.typography.titleMedium)
                Text(draft.text)
                DiaryMap(emptyList(), listOf(Place(name = "Harita notu", latitude = draft.latitude, longitude = draft.longitude)),
                    Modifier.fillMaxWidth().height(160.dp).testTag("osm-note-preview-map"), expandable = false)
                Text("Konum: ${draft.latitude}, ${draft.longitude}")
                Text("Bu metin ve konum OSM hesabınla yayımlanacak. Harita gönüllüleri bildirimi inceleyebilir. Özel günlük notların ve fotoğrafların gönderilmez.", color = Muted)
                CorrectionConfirmationRow("Herkese açık metni, konumu ve OSM hesabımı kontrol ettim.",
                    "osm-note-reviewed", reviewed, !busy) { reviewed = it }
                if (connected) Button(onClick = {
                    if (reviewed && auth.currentCredentials() === previewAccount) { reviewed = false; onPublish(draft) }
                    else { preview = false; reviewed = false }
                }, enabled = valid && reviewed && !busy && !authState.busy, modifier = Modifier.fillMaxWidth()) { Text("OSM’ye gönder") }
                else Button(onClick = { onLogin(draft) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("OSM hesabını bağla") }
                TextButton(onClick = { preview = false }, enabled = !busy) { Text("Düzenlemeye dön") }
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ContributionKind.entries.forEach { option -> FilterChip(kind == option, { kind = option }, { Text(option.label()) }, enabled = !busy) }
                }
                OutlinedTextField(text, { text = it }, label = { Text("Yerinde ne gözlemledin?") }, supportingText = { Text("${text.length}/2000 · Doğrulanabilir harita bilgisi yaz.") },
                    isError = text.length > 2000, minLines = 4, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("osm-observation"))
                Text("Konum: ${draft.latitude}, ${draft.longitude}", style = MaterialTheme.typography.bodySmall)
                Text("Gözlem: ${SimpleDateFormat("d MMM yyyy HH:mm", Locale.forLanguageTag("tr-TR")).format(Date(initial.observedAt))}", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { previewAccount = auth.currentCredentials(); reviewed = false; preview = true },
                    enabled = valid && !busy, modifier = Modifier.fillMaxWidth()) { Text("Gönderimi önizle") }
                OutlinedButton(onClick = { onSave(draft) }, enabled = text.length <= 2000 && !busy, modifier = Modifier.fillMaxWidth()) { Text("Taslağı sakla") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (preview) TextButton(onClick = { exit(onDismiss) }, enabled = !busy) { Text("Kapat") }
    }
}

@Composable
internal fun ContributionsScreen(drafts: List<ContributionDraft>, busy: Boolean, onNew: () -> Unit,
    onEdit: (ContributionDraft) -> Unit, onCheck: (ContributionDraft) -> Unit, onDelete: (ContributionDraft) -> Unit) {
    val context = LocalContext.current
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Text("Harita notları", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium); Text("Yerel taslaklarını ve OSM’ye gönderdiğin notları yönet.", color = Muted) }
        item { Button(onClick = onNew, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Yeni not") } }
        if (drafts.isEmpty()) item { Text("Henüz bir bildirim yok. Eksik veya yanlış bir yeri gözlemleyerek başlayabilirsin.") }
        items(drafts.sortedByDescending { it.observedAt }, key = { it.id }) { draft ->
            OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(draft.kind.label(), style = MaterialTheme.typography.titleMedium)
                Text(draft.status.label() + (draft.remoteStatus?.let { " · ${when (it) { "closed" -> "Çözüldü"; "hidden" -> "Gizlendi"; "open" -> "Açık"; else -> it }}" } ?: ""), color = Forest)
                Text(draft.text.ifBlank { "Açıklama bekleyen taslak" })
                Text("${draft.latitude}, ${draft.longitude}", style = MaterialTheme.typography.bodySmall)
                draft.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (draft.status == ContributionStatus.UNKNOWN) Text("Tekrar göndermeden önce OSM’de sonucu kontrol et. Bağlantı kesildiği için yayın durumu kesinleşmedi.", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (draft.status in listOf(ContributionStatus.DRAFT, ContributionStatus.FAILED)) TextButton(onClick = { onEdit(draft) }, enabled = !busy) { Text("Düzenle") }
                    if (draft.status in listOf(ContributionStatus.UNKNOWN, ContributionStatus.SENT)) TextButton(onClick = { onCheck(draft) }, enabled = !busy) { Text("Durumu kontrol et") }
                    draft.remoteNoteId?.let { id -> TextButton(onClick = { MediaShare.openUrl(context, "https://www.openstreetmap.org/note/$id") }) { Text("OSM’de aç") } }
                    TextButton(onClick = { onDelete(draft) }, enabled = !busy && draft.status != ContributionStatus.SENDING) { Text("Listemden sil") }
                }
            } }
        }
    }
}

@Composable
internal fun OsmSettingsPanel(onContributions: () -> Unit, onMessage: (String) -> Unit, onAccount: (() -> Unit)? = null) {
    val context = LocalContext.current
    val auth = remember { OsmAuthManager.get(context) }
    val state by auth.state.collectAsStateWithLifecycle()
    var showServices by remember { mutableStateOf(false) }
    var showClient by remember { mutableStateOf(false) }
    var clientId by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("OSM ve harita servisleri", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        Text("Harita, Nominatim araması ve OSM katkıları. İnternet olmadan yolculuk kaydı sürer.", color = Muted)
        Text(state.user?.let { "Bağlı hesap: ${it.displayName}" } ?: "Haritayı hesapsız kullanabilirsin. Bildirim göndermek için hesabını bağla.")
        if (onAccount != null) TextButton(onClick = onAccount, enabled = !state.busy,
            modifier = Modifier.heightIn(min = 48.dp).testTag("osm-settings-account")) { Text("Bağlı hesabı yönet") }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (onAccount == null && state.user == null) OutlinedButton(enabled = !state.busy, onClick = {
            runCatching { auth.startLogin(context.findActivity() ?: error("Giriş ekranı açılamadı.")) }.onFailure { onMessage(it.message ?: "Giriş başlatılamadı.") }
        }) { Text("OSM hesabını bağla") }
        else if (onAccount == null) TextButton(onClick = { auth.disconnect() }, enabled = !state.busy) { Text("Hesap bağlantısını kes") }
        if (!state.clientIdConfigured) Text("OSM uygulama kimliği henüz tanımlanmadı. Harita ve yerel taslaklar kullanılabilir.", color = Muted, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onContributions) { Text("Katkılarım") }
        HorizontalDivider()
        Text("Bağlantı ayarları", style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = { showServices = true }) { Text("Harita, arama ve Overpass adresleri") }
        TextButton(onClick = { showClient = true }) { Text("OSM uygulama kimliği") }
        TextButton(onClick = { MediaShare.openUrl(context, "https://www.openstreetmap.org/copyright") }) { Text("© OpenStreetMap katkıcıları · Lisans") }
    }
    if (showClient) {
        val closeClient = OsmDraftExitOwner("osm-client-settings", { null }, { listOf(clientId) },
            { listOf("") }, { auth.state.value.busy }, { clientId = "" })
        AlertDialog(onDismissRequest = { closeClient { showClient = false } }, title = { Text("OSM uygulama bağlantısı") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Uygulama için kaydedilen public OAuth istemci kimliğini gir. Bu alan hesap şifren değildir.")
            OutlinedTextField(clientId, { clientId = it }, label = { Text("Client ID") }, singleLine = true)
            Text("Dönüş adresi: org.iz.navigation:/oauth2redirect\nİzinler: read_prefs, write_notes\nConfidential seçeneği kapalı olmalı.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { MediaShare.openUrl(context, "https://www.openstreetmap.org/oauth2/applications/new") }) { Text("OSM uygulama kaydını aç") }
        }
    }, confirmButton = { TextButton(enabled = clientId.isNotBlank(), onClick = {
        runCatching { auth.setClientId(clientId.trim()); showClient = false }.onFailure { onMessage(it.message ?: "Kimlik kaydedilemedi.") }
    }) { Text("Kaydet") } }, dismissButton = { TextButton(onClick = { showClient = false }) { Text("Vazgeç") } })
    }
    if (showServices) OsmServiceEditor(onDismiss = { showServices = false }, onSaved = { showServices = false; onMessage("Harita servisleri güncellendi.") })
}

@Composable
private fun OsmServiceEditor(onDismiss: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { OsmServiceSettings(context) }
    val saved = remember { settings.read() }
    var tiles by rememberSaveable { mutableStateOf(saved.tileUrl) }
    var search by rememberSaveable { mutableStateOf(saved.nominatim) }
    var nearby by rememberSaveable { mutableStateOf(saved.overpass) }
    var error by remember { mutableStateOf<String?>(null) }
    val exit = OsmDraftExitOwner("osm-service-settings", { null },
        { listOf(tiles, search, nearby) }, { listOf(saved.tileUrl, saved.nominatim, saved.overpass) },
        { false }, { tiles = saved.tileUrl; search = saved.nominatim; nearby = saved.overpass })
    OsmPopup(onDismiss = { exit(onDismiss) }, fullScreen = true) {
        OsmEditorHeading("OSM ve harita servisleri", true) { exit(onDismiss) }
        Text("Harita, arama ve Overpass adresleri", style = MaterialTheme.typography.titleMedium)
        Text("Arama ve harita sorguları aşağıdaki servisleri kullanır.")
        OutlinedTextField(tiles, { tiles = it }, label = { Text("Harita adresi · {z}/{x}/{y}") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(search, { search = it }, label = { Text("Nominatim arama adresi") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(nearby, { nearby = it }, label = { Text("Overpass sorgu adresi") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        Text("Bu servislere arama metni veya seçilen harita alanı gönderilir. OSM hesap bilgileri gönderilmez.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            val defaults = OsmServiceEndpoints()
            tiles = defaults.tileUrl
            search = defaults.nominatim
            nearby = defaults.overpass
        }, modifier = Modifier.fillMaxWidth().testTag("osm-service-defaults")) { Text("Varsayılanlara dön") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = {
            runCatching { settings.save(OsmServiceEndpoints(tileUrl = tiles.trim(), nominatim = search.trim(), overpass = nearby.trim())) }
                .onSuccess { onSaved() }.onFailure { error = it.message ?: "Geçerli HTTPS adresleri gir." }
        }, modifier = Modifier.fillMaxWidth().testTag("osm-service-save")) { Text("Kaydet") }
        TextButton(onClick = { exit(onDismiss) }) { Text("Vazgeç") }
    }
}

private data class GpxExportSource(val request: Any, val segments: List<List<TrackPoint>>, val count: Int, val error: String? = null)
private data class GpxExportPreview(val request: Any, val start: Int, val end: Int, val render: RecordedTrailRender)

@Composable
internal fun GpxExportSheet(journey: Journey, points: List<TrackPoint>, onDismiss: () -> Unit, onExport: (String) -> Unit) {
    val application = LocalContext.current.applicationContext
    val service = remember(application) { PostJourneyAnalysis.get(application) }
    val analysis by service.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val request = remember(journey, points) { Any() }
    var start by remember(journey.id) { mutableIntStateOf(0) }
    var end by remember(journey.id) { mutableIntStateOf(0) }
    var includeTimestamps by remember(journey.id) { mutableStateOf(false) }
    var exporting by remember(journey.id) { mutableStateOf(false) }
    var exportError by remember(journey.id) { mutableStateOf<String?>(null) }
    // Validation/segmentation is necessary only for this explicit export, never a live subscription.
    val loaded by produceState<GpxExportSource?>(null, request) {
        value = withContext(Dispatchers.IO) {
            try {
                val segments = gpxSegments(journey, points)
                GpxExportSource(request, segments, segments.sumOf { it.size })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { GpxExportSource(request, emptyList(), 0, error.message ?: "Dışa aktarılabilir rota bulunamadı.") }
        }
    }
    val source = loaded?.takeIf { it.request === request }
    val allowed = service.canProcessNow()
    val requestedStart = start
    val requestedEnd = end
    val preview by produceState<GpxExportPreview?>(null, source, requestedStart, requestedEnd, allowed, analysis.phase) {
        value = null
        if (source == null || source.error != null || !allowed) return@produceState
        value = withContext(Dispatchers.IO) {
            val coroutine = currentCoroutineContext()
            fun permitted(): Boolean { coroutine.ensureActive(); return service.canProcessNow() }
            if (!permitted()) return@withContext null
            val paths = mutableListOf<List<GeoCoordinate>>()
            val features = mutableListOf<JSONObject>()
            var index = 0
            for (segment in source.segments) {
                val path = mutableListOf<GeoCoordinate>()
                val coordinates = JSONArray()
                for (point in segment) {
                    if (index % 256 == 0 && !permitted()) return@withContext null
                    if (index++ in requestedStart until source.count - requestedEnd) {
                        path.add(GeoCoordinate(point.latitude, point.longitude))
                        coordinates.put(JSONArray().put(point.longitude).put(point.latitude))
                    }
                }
                if (path.isNotEmpty()) {
                    paths.add(path)
                    features.add(JSONObject().put("type", "Feature").put("properties", JSONObject().put("color", "#3989C9"))
                        .put("geometry", JSONObject().put("type", if (path.size == 1) "Point" else "LineString")
                            .put("coordinates", if (path.size == 1) coordinates.getJSONArray(0) else coordinates)))
                }
            }
            val json = featureCollection(features)
            if (!permitted()) return@withContext null
            GpxExportPreview(request, requestedStart, requestedEnd, RecordedTrailRender(RecordedSpeedTrail(paths = paths), json, setOf(journey.id)))
        }
    }
    val render = preview?.takeIf { it.request === request && it.start == start && it.end == end && allowed }?.render
    val count = source?.count ?: 0
    val selectedCount = (count - start - end).coerceAtLeast(0)
    val segmentCount = remember(source, start, end) {
        var offset = 0
        source?.segments?.count { segment ->
            val first = offset
            offset += segment.size
            first < count - end && offset > start
        } ?: 0
    }
    val waitingLabel = if (analysis.phase == AnalysisPhase.READY) "Önizleme hazırlanıyor… GPX dosyasını kaydedebilirsin."
        else "Önizleme bekliyor; GPX dosyasını kaydedebilirsin.\n${analysis.label}"
    OsmPopup(onDismiss = onDismiss) {
        Text("Rotayı GPX olarak dışa aktar", style = MaterialTheme.typography.headlineSmall)
        Text("Başlangıcı ve bitişi kısaltabilirsin. Notlar ve fotoğraflar dosyaya eklenmez. Dosya otomatik yayımlanmaz.", color = Muted)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Kayıt tarih ve saatlerini ekle", modifier = Modifier.weight(1f))
            Checkbox(checked = includeTimestamps, onCheckedChange = { includeTimestamps = it }, enabled = !exporting,
                modifier = Modifier.testTag("gpx_include_timestamps").semantics { contentDescription = "Kayıt tarih ve saatlerini ekle" })
        }
        Text(if (includeTimestamps) "Dosyada konumlar, varsa rakım ve kayıt tarih/saatleri bulunacak."
            else "Dosyada konumlar ve varsa rakım bulunacak; tarih ve saatler eklenmeyecek.", style = MaterialTheme.typography.bodySmall)
        if (source == null) Text("Konum kayıtları hazırlanıyor…")
        if (count >= 2) {
            Box(Modifier.fillMaxWidth().height(230.dp)) {
                GpxPreviewMap(render, journey.id, analysis, Modifier.fillMaxSize())
                if (render == null) Surface(Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) { Text(waitingLabel, Modifier.padding(18.dp)) }
                }
            }
            Text("Başlangıçtan çıkarılan: $start konum")
            Slider(start.toFloat(), { start = it.toInt().coerceIn(0, count - end - 2) }, valueRange = 0f..(count - end - 2).coerceAtLeast(1).toFloat(), enabled = !exporting && count - end > 2)
            Text("Bitişten çıkarılan: $end konum")
            Slider(end.toFloat(), { end = it.toInt().coerceIn(0, count - start - 2) }, valueRange = 0f..(count - start - 2).coerceAtLeast(1).toFloat(), enabled = !exporting && count - start > 2)
            Text("$selectedCount konum · $segmentCount rota bölümü", style = MaterialTheme.typography.bodySmall)
        }
        (exportError ?: source?.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(enabled = source != null && source.error == null && selectedCount >= 2 && !exporting, onClick = {
            val exportStart = start; val exportEnd = end; val timestamps = includeTimestamps
            exporting = true; exportError = null
            scope.launch {
                try {
                    val xml = withContext(Dispatchers.IO) { buildGpx(journey, points, exportStart, exportEnd, timestamps) }
                    onExport(xml)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { exportError = error.message ?: "GPX dosyası hazırlanamadı." }
                finally { exporting = false }
            }
        }, modifier = Modifier.fillMaxWidth()) { Text(if (exporting) "GPX hazırlanıyor…" else "GPX dosyasını kaydet") }
        TextButton(onClick = onDismiss) { Text("Kapat") }
    }
}

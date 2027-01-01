package eu.kanade.tachiyomi.translation

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.core.metro.metroGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowBack
import mihon.icons.materialsymbols.rounded.Info
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihon.icons.materialsymbols.rounded.Search
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import mihon.icons.sy.materialsymbols.SYMaterialSymbols
import mihon.icons.sy.materialsymbols.rounded.QrCodeScanner
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.components.BaseSliderItem
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import tachiyomi.presentation.core.util.secondaryItemAlpha
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

/**
 * Settings screen for the translation connector.
 *
 * Lives in `:translation` and only uses presentation-core components, so the app keeps a single
 * hook (the entry in the Connections screen). "Test connection" calls `GET /v1/info`; the last
 * successful response is cached in prefs and populates languages and context depth. Until
 * a server has answered, those rows show a "connect to load" placeholder instead of hard-coded
 * lists.
 */
object SettingsTranslationScreen : Screen {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val preferences = rememberTranslationPreferences()
        val scope = rememberCoroutineScope()
        val client = remember { SumiClient() }
        var cachedInfo by remember { mutableStateOf(SumiInfoCache.decode(preferences.infoCache.get())) }
        var testState by remember { mutableStateOf<ConnectionTestState>(ConnectionTestState.Idle) }
        val showAdvanced by preferences.showAdvanced.collectAsState()
        val context = LocalContext.current
        // bumped when a scan or a test changes the fields, so the text fields reload them
        var pairRevision by remember { mutableIntStateOf(0) }

        // Tries the endpoints in order and keeps the first that answers (a pairing code lists every
        // LAN address of the PC); a typed endpoint is a list of one.
        fun test(endpoints: List<String>) {
            testState = ConnectionTestState.Testing
            scope.launch {
                var last: SumiInfoResult.Failure? = null
                for (endpoint in endpoints) {
                    when (val result = client.info(endpoint = endpoint, token = preferences.token.get())) {
                        is SumiInfoResult.Success -> {
                            if (endpoint != preferences.endpoint.get()) {
                                preferences.endpoint.set(endpoint)
                                pairRevision++
                            }
                            preferences.infoCache.set(SumiInfoCache.encode(result.info))
                            cachedInfo = result.info
                            testState = ConnectionTestState.Success(result.info, result.latencyMs)
                            return@launch
                        }
                        is SumiInfoResult.Failure -> {
                            last = result
                            // a wrong token fails the same way on every address
                            if (result.code == "unauthorized") break
                        }
                    }
                }
                last?.let { testState = ConnectionTestState.Failure(it.code, it.message) }
            }
        }

        val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
            val text = result.contents ?: return@rememberLauncherForActivityResult
            when (val parsed = SumiPairing.parse(text)) {
                is SumiPairing.Parsed.Ok -> {
                    preferences.endpoint.set(parsed.pairing.urls.first())
                    preferences.token.set(parsed.pairing.token)
                    pairRevision++
                    test(parsed.pairing.urls)
                }
                SumiPairing.Parsed.NewerVersion -> context.toast(SYMR.strings.translation_scan_newer)
                SumiPairing.Parsed.Invalid -> context.toast(SYMR.strings.translation_scan_invalid)
            }
        }
        val scanPrompt = stringResource(SYMR.strings.translation_scan_prompt)
        val scan: () -> Unit = {
            scanLauncher.launch(
                ScanOptions().apply {
                    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    setOrientationLocked(false)
                    setBeepEnabled(false)
                    setPrompt(scanPrompt)
                },
            )
        }
        // SourceManager is exposed to Injekt by a // Sumi --> hook in MetroInjektRegistrar.
        val sourceGroups by produceState(emptyList<AutoTranslateSourceGroup>()) {
            value = autoTranslateSourceGroups(Injekt.get<SourceManager>().getVisibleSources())
        }

        val formatEntries = TranslationPreferences.CompressionFormat.entries.map {
            it to stringResource(it.titleRes)
        }

        Scaffold(
            topBar = { scrollBehavior ->
                TopAppBar(
                    title = { Text(text = stringResource(SYMR.strings.translation_title)) },
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(
                                imageVector = MaterialSymbols.AutoMirroredRounded.ArrowBack,
                                contentDescription = stringResource(MR.strings.action_bar_up_description),
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(0.dp),
                    ),
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            ScrollbarLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = rememberLazyListState(),
                contentPadding = contentPadding,
            ) {
                // Connection
                item { GroupHeader(stringResource(SYMR.strings.translation_connection)) }
                item {
                    SwitchPreferenceRow(
                        preference = preferences.enabled,
                        title = stringResource(SYMR.strings.translation_enable_translation),
                        subtitle = stringResource(SYMR.strings.translation_enable_translation_summary),
                    )
                }
                item { QuickGuide() }
                item {
                    TextPreferenceField(
                        preference = preferences.endpoint,
                        title = stringResource(SYMR.strings.translation_endpoint),
                        supportingText = stringResource(SYMR.strings.translation_endpoint_summary),
                        keyboardType = KeyboardType.Uri,
                        revision = pairRevision,
                        action = {
                            IconButton(onClick = scan) {
                                Icon(
                                    imageVector = SYMaterialSymbols.Rounded.QrCodeScanner,
                                    contentDescription = stringResource(SYMR.strings.translation_scan_qr),
                                )
                            }
                        },
                    )
                }
                item {
                    TextPreferenceField(
                        preference = preferences.token,
                        title = stringResource(SYMR.strings.token),
                        supportingText = stringResource(SYMR.strings.translation_token_summary),
                        keyboardType = KeyboardType.Password,
                        isPassword = true,
                        revision = pairRevision,
                    )
                }
                item {
                    ConnectionTestSection(
                        state = testState,
                        onTest = { test(listOf(preferences.endpoint.get())) },
                    )
                }
                item {
                    SwitchPreferenceRow(
                        preference = preferences.showAdvanced,
                        title = stringResource(SYMR.strings.translation_advanced),
                        subtitle = stringResource(SYMR.strings.translation_advanced_summary),
                    )
                }
                if (showAdvanced) item { ServerCard(cachedInfo) }
                item { GroupSpacer() }

                // Translation
                item { GroupHeader(stringResource(SYMR.strings.translation_section)) }
                val info = cachedInfo
                if (info == null) {
                    item {
                        // Placeholder until /v1/info provides the languages.
                        PreferenceRow(
                            title = stringResource(SYMR.strings.translation_target_language),
                            subtitle = stringResource(SYMR.strings.translation_connect_to_load_languages),
                        )
                    }
                } else {
                    item {
                        ListPreferenceRow(
                            preference = preferences.targetLanguage,
                            title = stringResource(SYMR.strings.translation_target_language),
                            entries = languageEntries(info),
                        )
                    }
                    if (info.supportsInstructions) {
                        item { InstructionsRow(preferences) }
                    }
                    if (showAdvanced && info.supportsPageImage) {
                        item {
                            SwitchPreferenceRow(
                                preference = preferences.sendPageImage,
                                title = stringResource(SYMR.strings.translation_send_page_image),
                                subtitle = stringResource(SYMR.strings.translation_send_page_image_summary),
                                advanced = true,
                            )
                        }
                    }
                }
                item { GroupSpacer() }

                // Compression: one format + quality shared by upload and download
                if (showAdvanced) {
                    item { GroupHeader(stringResource(SYMR.strings.translation_compression)) }
                    item {
                        ListPreferenceRow(
                            preference = preferences.compressionFormat,
                            title = stringResource(SYMR.strings.translation_compression_format),
                            entries = formatEntries,
                            advanced = true,
                        )
                    }
                    item {
                        SliderPreferenceRow(
                            preference = preferences.compressionQuality,
                            title = stringResource(SYMR.strings.translation_compression_quality),
                            valueRange = 60..100,
                            advanced = true,
                        )
                    }
                    item { InfoNote(stringResource(SYMR.strings.translation_compression_summary)) }
                    item { GroupSpacer() }
                }

                // Reader
                item { GroupHeader(stringResource(SYMR.strings.translation_reader)) }
                if (showAdvanced) {
                    item {
                        SwitchPreferenceRow(
                            preference = preferences.stream,
                            title = stringResource(SYMR.strings.translation_stream),
                            subtitle = stringResource(SYMR.strings.translation_stream_summary),
                            advanced = true,
                        )
                    }
                    item {
                        SliderPreferenceRow(
                            preference = preferences.prefetchPages,
                            title = stringResource(SYMR.strings.translation_prefetch_pages),
                            valueRange = 0..10,
                            advanced = true,
                        )
                    }
                    item {
                        SwitchPreferenceRow(
                            preference = preferences.prefetchNextChapter,
                            title = stringResource(SYMR.strings.translation_prefetch_next_chapter),
                            subtitle = stringResource(SYMR.strings.translation_prefetch_next_chapter_summary),
                            advanced = true,
                        )
                    }
                    item {
                        SwitchPreferenceRow(
                            preference = preferences.debugBoxes,
                            title = stringResource(SYMR.strings.translation_debug_boxes),
                            subtitle = stringResource(SYMR.strings.translation_debug_boxes_summary),
                            advanced = true,
                        )
                    }
                    item {
                        ListPreferenceRow(
                            preference = preferences.markPosition,
                            title = stringResource(SYMR.strings.translation_mark_position),
                            entries = TranslationPreferences.MarkPosition.entries.map { it to stringResource(it.titleRes) },
                            advanced = true,
                        )
                    }
                }
                item {
                    SwitchPreferenceRow(
                        preference = preferences.showReaderButton,
                        title = stringResource(SYMR.strings.translation_show_reader_button),
                        subtitle = stringResource(SYMR.strings.translation_show_reader_button_summary),
                    )
                }
                item {
                    MultiSelectPreferenceRow(
                        preference = preferences.autoTranslateTriggers,
                        title = stringResource(SYMR.strings.translation_auto_translate),
                        entries = listOf(
                            AutoTranslateTrigger.READING.key to stringResource(SYMR.strings.translation_auto_translate_reading),
                            AutoTranslateTrigger.DOWNLOAD.key to stringResource(SYMR.strings.translation_auto_translate_download),
                        ),
                        emptyText = stringResource(SYMR.strings.translation_auto_translate_off),
                    )
                }
                item {
                    SourcePickerRow(
                        preference = preferences.autoTranslateSources,
                        title = stringResource(SYMR.strings.translation_auto_translate_sources),
                        groups = sourceGroups,
                        emptyText = stringResource(SYMR.strings.translation_auto_translate_no_sources),
                    )
                }
                item { InfoNote(stringResource(SYMR.strings.translation_auto_translate_sources_summary)) }
                item {
                    ListPreferenceRow(
                        preference = preferences.afterTranslating,
                        title = stringResource(SYMR.strings.translation_after_translating),
                        entries = TranslationPreferences.AfterTranslating.entries.map { it to stringResource(it.titleRes) },
                    )
                }
                item { InfoNote(stringResource(SYMR.strings.translation_after_translating_summary)) }
                if (showAdvanced) {
                    item {
                        ListPreferenceRow(
                            preference = preferences.contextDepth,
                            title = stringResource(SYMR.strings.translation_context_depth),
                            entries = contextDepthEntries(
                                info = cachedInfo,
                                defaultTag = stringResource(SYMR.strings.translation_default),
                            ),
                            dialogNote = stringResource(SYMR.strings.translation_context_depth_summary),
                            advanced = true,
                        )
                    }
                    item { InfoNote(stringResource(SYMR.strings.translation_context_depth_summary)) }
                }
                item { GroupSpacer() }

                // Storage
                item { GroupHeader(stringResource(SYMR.strings.translation_storage)) }
                if (showAdvanced) {
                    item {
                        SliderPreferenceRow(
                            preference = preferences.cacheSizeMb,
                            title = stringResource(SYMR.strings.translation_cache_size),
                            valueRange = 50..2000 step 50,
                            advanced = true,
                        )
                    }
                }
                item { ClearCacheRow() }
                item { InfoNote(stringResource(SYMR.strings.translation_cache_summary)) }
                item { GroupSpacer() }
            }
        }
    }
}

/** "Clear translation cache" with the online cache's current size. */
@Composable
private fun ClearCacheRow() {
    val context = LocalContext.current
    val storage = remember { context.metroGraph<TranslationGraph>().translationStorage }
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val used by produceState("-", version) {
        value = withContext(Dispatchers.IO) { Formatter.formatFileSize(context, storage.cache.onlineSize()) }
    }
    PreferenceRow(
        title = stringResource(SYMR.strings.translation_clear_cache),
        subtitle = stringResource(MR.strings.used_cache, used),
        onClick = {
            scope.launch {
                val n = withContext(Dispatchers.IO) { storage.cache.clearOnline() }
                context.toast(context.stringResource(MR.strings.cache_deleted, n))
                version++
            }
        },
    )
}

/**
 * TranslationPreferences is a thin wrapper over the shared PreferenceStore; handed out through
 * Injekt's PreferenceStore binding so `:translation` does not need to touch the app graph.
 */
@Composable
private fun rememberTranslationPreferences(): TranslationPreferences {
    val preferenceStore = remember { Injekt.get<PreferenceStore>() }
    return remember(preferenceStore) { TranslationPreferences(preferenceStore) }
}

private sealed interface ConnectionTestState {
    data object Idle : ConnectionTestState
    data object Testing : ConnectionTestState
    data class Success(val info: SumiInfo, val latencyMs: Long) : ConnectionTestState
    data class Failure(val code: String, val message: String) : ConnectionTestState
}

@Composable
private fun ConnectionTestSection(
    state: ConnectionTestState,
    onTest: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HorizontalPadding, vertical = VerticalPadding),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = onTest,
            enabled = state !is ConnectionTestState.Testing,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(
                    if (state is ConnectionTestState.Testing) {
                        SYMR.strings.translation_testing_connection
                    } else {
                        SYMR.strings.translation_test_connection
                    },
                ),
            )
        }
        when (state) {
            ConnectionTestState.Idle, ConnectionTestState.Testing -> Unit
            is ConnectionTestState.Success -> {
                Text(
                    text = stringResource(SYMR.strings.translation_connection_ok),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "${state.info.server} · ${state.info.device} · ${state.latencyMs} ms",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.secondaryItemAlpha(),
                )
            }
            is ConnectionTestState.Failure -> if (state.code == "unauthorized") {
                Text(
                    text = stringResource(SYMR.strings.translation_token_rejected),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = stringResource(SYMR.strings.translation_token_rejected_hint),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.secondaryItemAlpha(),
                )
            } else {
                Text(
                    text = stringResource(SYMR.strings.translation_connection_failed),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = state.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.secondaryItemAlpha(),
                )
            }
        }
    }
}

/** Read-only summary of the connected server from the cached `/v1/info`; nothing here is a setting. */
@Composable
private fun ServerCard(info: SumiInfo?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HorizontalPadding, vertical = 8.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(HorizontalPadding),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text = stringResource(SYMR.strings.translation_server_card), style = MaterialTheme.typography.titleMedium)
        if (info == null) {
            Text(
                text = stringResource(SYMR.strings.translation_server_card_empty),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.secondaryItemAlpha(),
            )
            return@Column
        }
        CardLine(stringResource(SYMR.strings.translation_server_version), info.server)
        CardLine(stringResource(SYMR.strings.translation_server_api), "v" + info.protocol)
        CardLine(stringResource(SYMR.strings.translation_server_device), info.device)
        info.tier?.let { CardLine(stringResource(SYMR.strings.translation_server_tier), it) }
        val models = info.activeModels()
        if (models.isNotEmpty()) {
            CardLine(stringResource(SYMR.strings.translation_server_models), models.joinToString("\n") { (s, m) -> "$s: $m" })
        }
        if (info.translators.isNotEmpty()) {
            CardLine(
                stringResource(SYMR.strings.translation_server_translators),
                info.translators.entries.joinToString("\n") { (l, t) -> "$l: $t" },
            )
        }
        Text(
            text = stringResource(SYMR.strings.translation_server_card_note),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp).secondaryItemAlpha(),
        )
    }
}

@Composable
private fun CardLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(96.dp).secondaryItemAlpha(),
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

private fun languageEntries(info: SumiInfo): List<Pair<String, String>> =
    buildList {
        addAll(info.languages.target)
        if (info.defaults.targetLang.isNotBlank()) add(info.defaults.targetLang)
    }
        .distinct()
        .map { it to it }

/** Depths 0..max_depth (0..[FALLBACK_MAX_DEPTH] before a server answered); the app default is tagged. */
private fun contextDepthEntries(
    info: SumiInfo?,
    defaultTag: String,
): List<Pair<String, String>> {
    val maxDepth = info?.context?.maxDepth?.coerceAtLeast(0) ?: FALLBACK_MAX_DEPTH
    return (0..maxDepth).map { depth ->
        val label = if (depth == ContextDepth.DEFAULT) "$depth ($defaultTag)" else depth.toString()
        depth.toString() to label
    }
}

/** Depths offered before `/v1/info` answered (the job clamps to the server's max_depth anyway). */
private const val FALLBACK_MAX_DEPTH = 8

/** What this is, what to install on the PC, how to pair, and a link to the full guide (D45). */
@Composable
private fun QuickGuide() {
    val uriHandler = LocalUriHandler.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HorizontalPadding, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text = stringResource(SYMR.strings.translation_guide_title), style = MaterialTheme.typography.titleMedium)
        Text(text = stringResource(SYMR.strings.translation_guide_intro), style = MaterialTheme.typography.bodyMedium)
        listOf(
            SYMR.strings.translation_guide_step_install,
            SYMR.strings.translation_guide_step_network,
            SYMR.strings.translation_guide_step_pair,
        ).forEach { Text(text = stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        TextButton(onClick = { uriHandler.openUri(SUMI_GUIDE_URL) }) {
            Text(text = stringResource(SYMR.strings.translation_guide_link))
        }
    }
}

/** The tag on rows shown only with Advanced settings on; any new expert row passes `advanced = true`. */
@Composable
private fun AdvancedTag() {
    Text(
        text = stringResource(SYMR.strings.translation_advanced_tag),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier
            .padding(top = 2.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

private val HorizontalPadding = 16.dp
private val VerticalPadding = 16.dp
private val MinRowHeight = 56.dp

@Composable
private fun GroupHeader(title: String) {
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 8.dp),
    ) {
        Text(
            text = title,
            color = MaterialTheme.colorScheme.secondary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = HorizontalPadding),
        )
    }
}

@Composable
private fun GroupSpacer() {
    Spacer(modifier = Modifier.height(12.dp))
}

@Composable
private fun PreferenceRow(
    title: String,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    advanced: Boolean = false,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = MinRowHeight)
            .clickable(enabled = onClick != null) { onClick?.invoke() }
            .padding(horizontal = HorizontalPadding, vertical = VerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontSize = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (advanced) AdvancedTag()
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.secondaryItemAlpha(),
                    maxLines = 10,
                )
            }
        }
        if (trailing != null) {
            Box(modifier = Modifier.padding(start = 16.dp)) {
                trailing()
            }
        }
    }
}

@Composable
private fun SwitchPreferenceRow(
    preference: Preference<Boolean>,
    title: String,
    subtitle: String? = null,
    advanced: Boolean = false,
) {
    val checked by preference.collectAsState()
    PreferenceRow(
        title = title,
        subtitle = subtitle,
        onClick = { preference.set(!checked) },
        advanced = advanced,
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = null,
            )
        },
    )
}

@Composable
private fun <T> ListPreferenceRow(
    preference: Preference<T>,
    title: String,
    entries: List<Pair<T, String>>,
    subtitle: String? = null,
    dialogNote: String? = null,
    advanced: Boolean = false,
) {
    val value by preference.collectAsState()
    var dialogShown by rememberSaveable { mutableStateOf(false) }
    val effectiveEntries = remember(entries, value) {
        if (entries.any { it.first == value }) {
            entries
        } else {
            entries + (value to value.toString())
        }
    }

    PreferenceRow(
        title = title,
        subtitle = subtitle ?: effectiveEntries.firstOrNull { it.first == value }?.second,
        onClick = { dialogShown = true },
        advanced = advanced,
    )

    if (dialogShown) {
        ListPreferenceDialog(
            title = title,
            value = value,
            entries = effectiveEntries,
            note = dialogNote,
            onValueChange = {
                preference.set(it)
                dialogShown = false
            },
            onDismissRequest = { dialogShown = false },
        )
    }
}

@Composable
private fun <T> ListPreferenceDialog(
    title: String,
    value: T,
    entries: List<Pair<T, String>>,
    note: String?,
    onValueChange: (T) -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = title) },
        text = {
            Column {
                entries.forEach { (entryValue, label) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .selectable(
                                selected = value == entryValue,
                                onClick = { if (value != entryValue) onValueChange(entryValue) },
                            )
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize(),
                    ) {
                        RadioButton(selected = value == entryValue, onClick = null)
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyLarge.merge(),
                            modifier = Modifier.padding(start = 24.dp),
                        )
                    }
                }
                if (note != null) {
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .secondaryItemAlpha(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}

/**
 * Flat multi-select (checkboxes, applied on OK). Nothing selected shows [emptyText]; stored keys that
 * are not in [entries] are kept.
 */
@Composable
private fun MultiSelectPreferenceRow(
    preference: Preference<Set<String>>,
    title: String,
    entries: List<Pair<String, String>>,
    emptyText: String,
) {
    val values by preference.collectAsState()
    var dialogShown by rememberSaveable { mutableStateOf(false) }
    val subtitle = remember(values, entries, emptyText) {
        entries.filter { it.first in values }.joinToString { it.second }.ifEmpty { emptyText }
    }

    PreferenceRow(title = title, subtitle = subtitle, onClick = { dialogShown = true })

    if (!dialogShown) return
    var selected by remember { mutableStateOf(values) }
    AlertDialog(
        onDismissRequest = { dialogShown = false },
        title = { Text(text = title) },
        text = {
            Column {
                entries.forEach { (key, label) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .toggleable(
                                value = key in selected,
                                onValueChange = { selected = if (it) selected + key else selected - key },
                            )
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize(),
                    ) {
                        Checkbox(checked = key in selected, onCheckedChange = null)
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(start = 24.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    preference.set(selected)
                    dialogShown = false
                },
            ) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { dialogShown = false }) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}

/**
 * Source picker: one row per source (tri-state checkbox: all/some/none of its languages),
 * expandable to one switch per language; the checkbox selects all languages unless all are selected. Ids selected earlier but no longer installed are kept.
 * Nothing selected = every source.
 */
@Composable
private fun SourcePickerRow(
    preference: Preference<Set<String>>,
    title: String,
    groups: List<AutoTranslateSourceGroup>,
    emptyText: String,
) {
    val values by preference.collectAsState()
    var dialogShown by rememberSaveable { mutableStateOf(false) }
    val allSources = stringResource(SYMR.strings.translation_all_sources)
    val subtitle = remember(values, groups, allSources) {
        groups.filter { it.selectedCount(values) > 0 }.joinToString { it.name }.ifEmpty { allSources }
    }

    PreferenceRow(title = title, subtitle = subtitle, onClick = { dialogShown = true })

    if (!dialogShown) return
    var selected by remember { mutableStateOf(values) }
    var query by rememberSaveable { mutableStateOf("") }
    val expanded = remember { mutableStateOf(setOf<String>()) }
    val shown = remember(groups, query) {
        val q = query.trim()
        if (q.isEmpty()) groups else groups.filter { it.name.contains(q, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = { dialogShown = false },
        title = { Text(text = title) },
        text = {
            if (groups.isEmpty()) {
                Text(text = emptyText)
                return@AlertDialog
            }
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(MR.strings.action_search)) },
                    leadingIcon = { Icon(MaterialSymbols.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                )
                LazyColumn {
                    shown.forEach { group ->
                        val isOpen = group.name in expanded.value
                        item(key = "g_" + group.name) {
                            SourceGroupRow(
                                group = group,
                                selected = selected,
                                expanded = isOpen,
                                onToggle = { selected = group.toggled(selected) },
                                onExpand = {
                                    expanded.value = if (isOpen) expanded.value - group.name else expanded.value + group.name
                                },
                            )
                        }
                        if (isOpen && group.languages.size > 1) {
                            items(group.languages, key = { "l_" + it.id }) { lang ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .clickable { selected = if (lang.id in selected) selected - lang.id else selected + lang.id }
                                        .heightIn(min = 48.dp)
                                        .padding(start = 40.dp),
                                ) {
                                    Text(
                                        text = languageLabel(lang.lang),
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Switch(checked = lang.id in selected, onCheckedChange = null)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    preference.set(selected)
                    dialogShown = false
                },
            ) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { dialogShown = false }) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
private fun SourceGroupRow(
    group: AutoTranslateSourceGroup,
    selected: Set<String>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onExpand: () -> Unit,
) {
    val count = group.selectedCount(selected)
    val total = group.languages.size
    val multi = total > 1
    val state = when (count) {
        0 -> ToggleableState.Off
        total -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    val subtitle = when {
        !multi -> languageLabel(group.languages.first().lang)
        count in 1 until total ->
            "$count/$total · " + group.languages.filter { it.id in selected }.joinToString { it.lang.uppercase() }
        else -> "$total · " + group.languages.joinToString { it.lang.uppercase() }
    }
    // Same shape as presentation-core LabeledCheckbox: clipped clickable row, leading checkbox.
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onToggle)
            .heightIn(min = 48.dp),
    ) {
        TriStateCheckbox(state = state, onClick = null)
        Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
            Text(text = group.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.secondaryItemAlpha(),
            )
        }
        if (multi) {
            IconButton(onClick = onExpand) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    modifier = Modifier.rotate(if (expanded) 180f else 0f),
                )
            }
        }
    }
}

/** "Japanese (JA)"; codes without a display name (`all`, `other`) show as the code. */
private fun languageLabel(lang: String): String {
    if (lang.isBlank()) return "-"
    val name = Locale.forLanguageTag(lang).getDisplayName(Locale.getDefault())
    return if (name.isBlank() || name.equals(lang, ignoreCase = true)) lang.uppercase() else "$name (${lang.uppercase()})"
}

@Composable
private fun SliderPreferenceRow(
    preference: Preference<Int>,
    title: String,
    valueRange: IntProgression,
    advanced: Boolean = false,
) {
    val value by preference.collectAsState()
    val clampedValue = value.coerceIn(valueRange.first, valueRange.last)
    LaunchedEffect(clampedValue) {
        if (clampedValue != value) {
            preference.set(clampedValue)
        }
    }
    BaseSliderItem(
        value = clampedValue,
        valueRange = valueRange,
        title = title,
        valueString = clampedValue.toString(),
        onChange = { preference.set(it.coerceIn(valueRange.first, valueRange.last)) },
        titleStyle = MaterialTheme.typography.titleLarge.copy(fontSize = 16.sp),
        modifier = Modifier.padding(horizontal = HorizontalPadding, vertical = VerticalPadding),
    )
    if (advanced) {
        Box(modifier = Modifier.padding(start = HorizontalPadding).offset(y = (-12).dp)) { AdvancedTag() }
    }
}

@Composable
private fun TextPreferenceField(
    preference: Preference<String>,
    title: String,
    supportingText: String,
    keyboardType: KeyboardType,
    isPassword: Boolean = false,
    // a new revision reloads the text from the preference (set elsewhere, e.g. by a scan)
    revision: Int = 0,
    action: (@Composable () -> Unit)? = null,
) {
    var text by rememberSaveable(revision) { mutableStateOf(preference.get()) }
    var visible by rememberSaveable { mutableStateOf(false) }

    val trailingIcon: (@Composable () -> Unit)? = if (isPassword) {
        {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    imageVector = if (visible) {
                        MaterialSymbols.RoundedFilled.VisibilityOff
                    } else {
                        MaterialSymbols.RoundedFilled.Visibility
                    },
                    contentDescription = null,
                )
            }
        }
    } else {
        action
    }

    OutlinedTextField(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HorizontalPadding, vertical = VerticalPadding),
        value = text,
        onValueChange = {
            text = it
            preference.set(it)
        },
        label = { Text(text = title) },
        supportingText = { Text(text = supportingText) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = keyboardType,
            imeAction = ImeAction.Done,
        ),
        visualTransformation = if (isPassword && !visible) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        trailingIcon = trailingIcon,
    )
}

/** Custom instructions: a row with the current text, edited in a dialog with a character counter. */
@Composable
private fun InstructionsRow(preferences: TranslationPreferences) {
    val value by preferences.instructions.collectAsState()
    var editing by remember { mutableStateOf(false) }
    PreferenceRow(
        title = stringResource(SYMR.strings.translation_instructions),
        subtitle = value.trim().ifEmpty { stringResource(SYMR.strings.translation_instructions_none) },
        onClick = { editing = true },
    )
    if (!editing) return
    var text by remember { mutableStateOf(value) }
    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text(stringResource(SYMR.strings.translation_instructions)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
                Text(stringResource(SYMR.strings.translation_instructions_summary))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(MAX_INSTRUCTIONS) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    supportingText = {
                        Text(stringResource(SYMR.strings.translation_instructions_count, text.trim().length, MAX_INSTRUCTIONS))
                    },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    preferences.instructions.set(text.trim())
                    editing = false
                },
            ) { Text(stringResource(MR.strings.action_ok)) }
        },
        dismissButton = {
            TextButton(onClick = { editing = false }) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

@Composable
private fun InfoNote(text: String) {
    Column(
        modifier = Modifier
            .padding(horizontal = HorizontalPadding, vertical = MaterialTheme.padding.medium)
            .secondaryItemAlpha(),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
    ) {
        Icon(
            imageVector = MaterialSymbols.Rounded.Info,
            contentDescription = null,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

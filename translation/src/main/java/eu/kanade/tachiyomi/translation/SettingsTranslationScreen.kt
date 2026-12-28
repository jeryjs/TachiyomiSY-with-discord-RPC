package eu.kanade.tachiyomi.translation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowBack
import mihon.icons.materialsymbols.rounded.Info
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.components.BaseSliderItem
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import tachiyomi.presentation.core.util.secondaryItemAlpha
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Settings screen for the Sumi translation connector.
 *
 * Lives in `:translation` and only uses presentation-core components, so the app keeps a single
 * hook (the entry in the Connections screen). No network code yet: choices that need `/v1/info`
 * (languages, models, context depth) show a "connect to load" placeholder instead of hard-coded
 * lists.
 */
object SettingsTranslationScreen : Screen {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val preferences = rememberTranslationPreferences()

        val contextDepth by preferences.contextDepth.collectAsState()
        val formatEntries = TranslationPreferences.CompressionFormat.entries.map {
            it to stringResource(it.titleRes)
        }
        val buttonModeEntries = TranslationPreferences.ButtonMode.entries.map {
            it to stringResource(it.titleRes)
        }

        Scaffold(
            topBar = { scrollBehavior ->
                TopAppBar(
                    title = { Text(text = stringResource(SYMR.strings.sumi_translation)) },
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
                item { GroupHeader(stringResource(SYMR.strings.sumi_connection)) }
                item {
                    SwitchPreferenceRow(
                        preference = preferences.enabled,
                        title = stringResource(SYMR.strings.sumi_enable_translation),
                        subtitle = stringResource(SYMR.strings.sumi_enable_translation_summary),
                    )
                }
                item {
                    TextPreferenceField(
                        preference = preferences.endpoint,
                        title = stringResource(SYMR.strings.sumi_endpoint),
                        supportingText = stringResource(SYMR.strings.sumi_endpoint_summary),
                        keyboardType = KeyboardType.Uri,
                    )
                }
                item {
                    TextPreferenceField(
                        preference = preferences.token,
                        title = stringResource(SYMR.strings.token),
                        supportingText = stringResource(SYMR.strings.sumi_token_summary),
                        keyboardType = KeyboardType.Password,
                        isPassword = true,
                    )
                }
                item { GroupSpacer() }

                // Translation
                item { GroupHeader(stringResource(SYMR.strings.sumi_translation_section)) }
                item {
                    // Placeholder until /v1/info provides the languages.
                    PreferenceRow(
                        title = stringResource(SYMR.strings.sumi_target_language),
                        subtitle = stringResource(SYMR.strings.sumi_connect_to_load_languages),
                    )
                }
                item {
                    // Placeholder until /v1/info provides the installed models.
                    PreferenceRow(
                        title = stringResource(SYMR.strings.sumi_models),
                        subtitle = stringResource(SYMR.strings.sumi_connect_to_load_models),
                    )
                }
                item { GroupSpacer() }

                // Compression: one format + quality shared by upload and download (D9)
                item { GroupHeader(stringResource(SYMR.strings.sumi_compression)) }
                item {
                    ListPreferenceRow(
                        preference = preferences.compressionFormat,
                        title = stringResource(SYMR.strings.sumi_compression_format),
                        entries = formatEntries,
                    )
                }
                item {
                    SliderPreferenceRow(
                        preference = preferences.compressionQuality,
                        title = stringResource(SYMR.strings.sumi_compression_quality),
                        valueRange = 1..100,
                    )
                }
                item { InfoNote(stringResource(SYMR.strings.sumi_compression_summary)) }
                item { GroupSpacer() }

                // Reader
                item { GroupHeader(stringResource(SYMR.strings.sumi_reader)) }
                item {
                    SwitchPreferenceRow(
                        preference = preferences.stream,
                        title = stringResource(SYMR.strings.sumi_stream),
                        subtitle = stringResource(SYMR.strings.sumi_stream_summary),
                    )
                }
                item {
                    SwitchPreferenceRow(
                        preference = preferences.autoTranslate,
                        title = stringResource(SYMR.strings.sumi_auto_translate),
                        subtitle = stringResource(SYMR.strings.sumi_auto_translate_summary),
                    )
                }
                item {
                    ListPreferenceRow(
                        preference = preferences.contextDepth,
                        title = stringResource(SYMR.strings.sumi_context_depth),
                        entries = listOf(
                            TranslationPreferences.CONTEXT_DEPTH_SERVER to
                                stringResource(SYMR.strings.sumi_context_depth_server),
                        ),
                        subtitle = if (contextDepth == TranslationPreferences.CONTEXT_DEPTH_SERVER) {
                            stringResource(SYMR.strings.sumi_context_depth_server)
                        } else {
                            contextDepth
                        },
                        dialogNote = stringResource(SYMR.strings.sumi_connect_to_load_depths),
                    )
                }
                item { GroupSpacer() }

                // Chapter button mode (D11)
                item { GroupHeader(stringResource(SYMR.strings.sumi_chapter_button)) }
                item {
                    ListPreferenceRow(
                        preference = preferences.buttonMode,
                        title = stringResource(SYMR.strings.sumi_button_mode),
                        entries = buttonModeEntries,
                    )
                }
                item { InfoNote(stringResource(SYMR.strings.sumi_button_mode_summary)) }
            }
        }
    }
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
) {
    val checked by preference.collectAsState()
    PreferenceRow(
        title = title,
        subtitle = subtitle,
        onClick = { preference.set(!checked) },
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
) {
    val value by preference.collectAsState()
    var dialogShown by rememberSaveable { mutableStateOf(false) }

    PreferenceRow(
        title = title,
        subtitle = subtitle ?: entries.firstOrNull { it.first == value }?.second,
        onClick = { dialogShown = true },
    )

    if (dialogShown) {
        ListPreferenceDialog(
            title = title,
            value = value,
            entries = entries,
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

@Composable
private fun SliderPreferenceRow(
    preference: Preference<Int>,
    title: String,
    valueRange: IntProgression,
) {
    val value by preference.collectAsState()
    BaseSliderItem(
        value = value,
        valueRange = valueRange,
        title = title,
        valueString = value.toString(),
        onChange = { preference.set(it) },
        titleStyle = MaterialTheme.typography.titleLarge.copy(fontSize = 16.sp),
        modifier = Modifier.padding(horizontal = HorizontalPadding, vertical = VerticalPadding),
    )
}

@Composable
private fun TextPreferenceField(
    preference: Preference<String>,
    title: String,
    supportingText: String,
    keyboardType: KeyboardType,
    isPassword: Boolean = false,
) {
    var text by rememberSaveable { mutableStateOf(preference.get()) }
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
        null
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

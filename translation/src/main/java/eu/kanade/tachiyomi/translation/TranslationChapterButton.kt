package eu.kanade.tachiyomi.translation

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import mihon.core.metro.metroGraph
import mihon.icons.sy.custommaterialsymbols.SYCustomMaterialSymbols
import mihon.icons.sy.custommaterialsymbols.rounded.TranslateCircle
import mihon.icons.sy.custommaterialsymbols.rounded.TranslateCircleOutline
import mihon.icons.sy.materialsymbols.SYMaterialSymbols
import mihon.icons.sy.materialsymbols.rounded.Translate
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.components.material.IconButtonTokens
import tachiyomi.presentation.core.i18n.stringResource

/** Extra rows for the download button's own menu. */
typealias ChapterMenuItems = @Composable (close: () -> Unit) -> Unit

@Composable
internal fun backgroundTranslation(): BackgroundTranslation {
    val context = LocalContext.current
    return remember { context.metroGraph<TranslationGraph>().backgroundTranslation }
}

/**
 * Chapter button: the app's download indicator ([indicator]) until the chapter is queued,
 * translating, failed or translated; then a translated variant of the same button. "Translate" /
 * "Delete translation" join the indicator's menu ([indicator] gets them) and are a11y custom actions.
 * Hidden entirely (plain [indicator]) while the master switch is off.
 */
@Composable
fun TranslationChapterButton(
    chapterId: Long,
    enabled: Boolean,
    isDownloaded: () -> Boolean,
    isDownloading: () -> Boolean,
    onStartDownload: () -> Unit,
    onDeleteChapter: () -> Unit,
    modifier: Modifier = Modifier,
    indicator: @Composable (Modifier, ChapterMenuItems?) -> Unit,
) {
    val bt = backgroundTranslation()
    val on by remember { bt.prefs.enabled.changes() }.collectAsState(bt.prefs.enabled.get())
    if (!on || chapterId < 0) {
        indicator(modifier, null)
        return
    }
    val state by remember(chapterId) { bt.chapterState(chapterId) }.collectAsState(ChapterTranslationState.None)
    val scope = rememberCoroutineScope()
    val translate: () -> Unit = {
        scope.launch {
            val downloaded = isDownloaded()
            bt.translate(chapterId, downloaded)
            if (!downloaded && !isDownloading()) onStartDownload()
        }
    }
    val deleteTranslation: () -> Unit = { bt.deleteTranslations(listOf(chapterId)) }
    val translateLabel = stringResource(SYMR.strings.translation_translate)
    val deleteLabel = stringResource(SYMR.strings.translation_delete_translation)
    val a11y = Modifier.semantics {
        customActions = buildList {
            if (state == ChapterTranslationState.None) {
                add(
                    CustomAccessibilityAction(translateLabel) {
                        translate()
                        true
                    },
                )
            }
            if (state != ChapterTranslationState.None) {
                add(
                    CustomAccessibilityAction(deleteLabel) {
                        deleteTranslation()
                        true
                    },
                )
            }
        }
    }
    when (val s = state) {
        ChapterTranslationState.None -> indicator(modifier.then(a11y)) { close ->
            DropdownMenuItem(text = { Text(translateLabel) }, onClick = {
                translate()
                close()
            })
        }
        ChapterTranslationState.Queued, is ChapterTranslationState.Translating -> TranslatingButton(
            enabled = enabled,
            state = s,
            modifier = modifier.then(a11y),
            onCancel = { bt.queue.remove(listOf(chapterId)) },
            onDeleteTranslation = deleteTranslation,
        )
        is ChapterTranslationState.Failed -> FailedButton(
            enabled = enabled,
            item = s.item,
            bt = bt,
            modifier = modifier.then(a11y),
        )
        ChapterTranslationState.Translated -> TranslatedButton(
            enabled = enabled,
            modifier = modifier.then(a11y),
            onDeleteTranslation = deleteTranslation,
            onDeleteChapter = onDeleteChapter,
        )
    }
}

@Composable
private fun ButtonBox(
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    Box(
        modifier = modifier
            .size(IconButtonTokens.StateLayerSize)
            .combinedClickable(
                enabled = enabled,
                onLongClick = {
                    onLongClick()
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                },
                onClick = onClick,
                role = Role.Button,
                interactionSource = null,
                indication = ripple(bounded = false, radius = IconButtonTokens.StateLayerSize / 2),
            ),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun TranslatingButton(
    enabled: Boolean,
    state: ChapterTranslationState,
    modifier: Modifier,
    onCancel: () -> Unit,
    onDeleteTranslation: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    ButtonBox(enabled, modifier, onClick = { menu = true }, onLongClick = { menu = true }) {
        val color = MaterialTheme.colorScheme.primary
        val stroke = Stroke(width = with(LocalDensity.current) { 2.dp.toPx() }, cap = StrokeCap.Round)
        val running = state as? ChapterTranslationState.Translating
        if (running == null || running.total == 0 || running.done == 0) {
            CircularWavyProgressIndicator(
                modifier = IndicatorModifier,
                color = color,
                trackColor = Color.Transparent,
                stroke = stroke,
                trackStroke = stroke,
                amplitude = if (running != null) 0.6f else 0f,
                wavelength = 7.dp,
            )
        } else {
            val p by animateFloatAsState(
                running.done.toFloat() / running.total,
                WavyProgressIndicatorDefaults.ProgressAnimationSpec,
                label = "translate",
            )
            CircularWavyProgressIndicator(
                progress = { p },
                modifier = IndicatorModifier,
                color = color,
                trackColor = color.copy(alpha = 0.25f),
                stroke = stroke,
                trackStroke = stroke,
                amplitude = { WavyProgressIndicatorDefaults.indicatorAmplitude(it) * 0.6f },
                wavelength = 7.dp,
            )
        }
        Icon(
            imageVector = SYMaterialSymbols.Rounded.Translate,
            contentDescription = stringResource(
                if (running != null) SYMR.strings.translation_translating else SYMR.strings.translation_queued,
            ),
            modifier = Modifier.size(14.dp),
            tint = color,
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(MR.strings.action_cancel)) }, onClick = {
                onCancel()
                menu = false
            })
            DropdownMenuItem(
                text = { Text(stringResource(SYMR.strings.translation_delete_translation)) },
                onClick = {
                    onDeleteTranslation()
                    menu = false
                },
            )
        }
    }
}

@Composable
private fun TranslatedButton(
    enabled: Boolean,
    modifier: Modifier,
    onDeleteTranslation: () -> Unit,
    onDeleteChapter: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    ButtonBox(enabled, modifier, onClick = { menu = true }, onLongClick = { menu = true }) {
        Icon(
            imageVector = SYCustomMaterialSymbols.Rounded.TranslateCircle,
            contentDescription = stringResource(SYMR.strings.translation_translated),
            modifier = Modifier.size(IndicatorSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(SYMR.strings.translation_delete_translation)) },
                onClick = {
                    onDeleteTranslation()
                    menu = false
                },
            )
            DropdownMenuItem(text = { Text(stringResource(MR.strings.action_delete)) }, onClick = {
                onDeleteChapter()
                menu = false
            })
        }
    }
}

/** Tap retries, long-press shows the details. */
@Composable
private fun FailedButton(enabled: Boolean, item: QueuedTranslation, bt: BackgroundTranslation, modifier: Modifier) {
    var details by remember { mutableStateOf(false) }
    ButtonBox(enabled, modifier, onClick = { bt.retry(item.chapterId) }, onLongClick = { details = true }) {
        Icon(
            imageVector = SYCustomMaterialSymbols.Rounded.TranslateCircleOutline,
            contentDescription = stringResource(SYMR.strings.translation_failed),
            modifier = Modifier.size(IndicatorSize),
            tint = MaterialTheme.colorScheme.error,
        )
    }
    if (details) TranslationDetailsDialog(bt.details(item)) { details = false }
}

/** Details dialog with Copy (same text as the reader's). */
@Composable
fun TranslationDetailsDialog(text: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(SYMR.strings.translation_failed)) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_ok)) } },
        dismissButton = {
            TextButton(onClick = { clipboard.setText(AnnotatedString(text)) }) { Text(stringResource(MR.strings.action_copy_to_clipboard)) }
        },
    )
}

private val IndicatorSize = 26.dp
private val IndicatorModifier = Modifier.size(IndicatorSize).padding(1.dp)

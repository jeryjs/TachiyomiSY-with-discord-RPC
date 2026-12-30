package eu.kanade.tachiyomi.ui.reader.translation

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.translation.MangaTranslateMode
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.icons.sy.materialsymbols.SYMaterialSymbols
import mihon.icons.sy.materialsymbols.rounded.Translate
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import androidx.compose.runtime.collectAsState as collectFlowAsState

/** Translation reader UI: bottom-bar chapter toggle, per-page long-press action, per-series mode. */
object TranslationReaderUi {

    private val modes = listOf(
        MangaTranslateMode.DEFAULT to MR.strings.label_default,
        MangaTranslateMode.ON to MR.strings.on,
        MangaTranslateMode.OFF to MR.strings.off,
    )

    /** Bottom-bar chapter toggle; hidden by "Show translate button in reader" (D29). */
    @Composable
    fun ChapterButton(vm: ReaderViewModel) {
        val rt = vm.readerTranslation
        val enabled by rt.prefs.enabled.collectAsState()
        val showButton by rt.prefs.showReaderButton.collectAsState()
        if (!enabled || !showButton) return
        val state by vm.state.collectFlowAsState()
        rt.tick.collectFlowAsState().value
        val chapter = state.currentChapter?.chapter ?: return
        val active = rt.isActive(chapter.id, chapter.mangaId)
        IconButton(onClick = { rt.setChapterActive(chapter.id, !active) }) {
            Icon(
                imageVector = SYMaterialSymbols.Rounded.Translate,
                contentDescription = stringResource(
                    if (active) SYMR.strings.translation_show_original_chapter else SYMR.strings.translation_translate_chapter,
                ),
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }

    /** Page long-press: always offers a manual translate, independent of filters and the button (D22, D29). */
    @Composable
    fun PageToggle(vm: ReaderViewModel, page: ReaderPage, onDone: () -> Unit) {
        val rt = vm.readerTranslation
        if (!rt.enabled) return
        val key = TranslationReader.key(vm, page) ?: return
        val translated = rt.isPageTranslated(key.chapterId, key.mangaId, key.pageIndex)
        val label = when {
            translated -> SYMR.strings.translation_show_original_page
            rt.isActive(key.chapterId, key.mangaId) -> SYMR.strings.translation_show_translated_page
            else -> SYMR.strings.translation_translate_page
        }
        TextButton(
            onClick = {
                rt.setPageTranslated(key.chapterId, key.pageIndex, !translated)
                onDone()
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) {
            Text(stringResource(label))
        }
    }

    /** Reader settings sheet, "For this series": auto-translate Default / On / Off (D22). */
    @Composable
    fun SeriesMode(vm: ReaderViewModel) {
        val rt = vm.readerTranslation
        val enabled by rt.prefs.enabled.collectAsState()
        val mangaId = vm.manga?.id
        if (!enabled || mangaId == null) return
        val pref = remember(mangaId) { rt.prefs.mangaMode(mangaId) }
        val mode by pref.collectAsState()
        SettingsChipRow(SYMR.strings.translation_series_auto_translate) {
            modes.forEach { (m, label) ->
                FilterChip(
                    selected = mode == m,
                    onClick = { if (mode != m) rt.setMangaMode(mangaId, m) },
                    label = { Text(stringResource(label)) },
                )
            }
        }
    }
}

package eu.kanade.tachiyomi.ui.reader.translation

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import tachiyomi.presentation.core.util.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.icons.sy.materialsymbols.SYMaterialSymbols
import mihon.icons.sy.materialsymbols.rounded.Translate
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.i18n.stringResource

/** Sumi (P4) reader UI: bottom-bar chapter toggle and the per-page "show original" action. */
object SumiReaderUi {

    @Composable
    fun ChapterButton(vm: ReaderViewModel) {
        val rt = vm.readerTranslation
        val enabled by rt.prefs.enabled.collectAsState()
        if (!enabled) return
        val state by vm.state.collectAsState()
        rt.tick.collectAsState().value
        val chapter = state.currentChapter?.chapter ?: return
        val active = rt.isActive(chapter.id, chapter.mangaId)
        IconButton(onClick = { rt.setChapterActive(chapter.id, !active) }) {
            Icon(
                imageVector = SYMaterialSymbols.Rounded.Translate,
                contentDescription = stringResource(
                    if (active) SYMR.strings.sumi_show_original_chapter else SYMR.strings.sumi_translate_chapter,
                ),
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }

    @Composable
    fun PageToggle(vm: ReaderViewModel, page: ReaderPage, onDone: () -> Unit) {
        val rt = vm.readerTranslation
        val key = SumiReader.key(vm, page) ?: return
        if (!rt.isActive(key.chapterId, key.mangaId)) return
        val original = rt.isPageOriginal(key.chapterId, key.pageIndex)
        TextButton(
            onClick = {
                rt.setPageOriginal(key.chapterId, key.pageIndex, !original)
                onDone()
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) {
            Text(
                stringResource(if (original) SYMR.strings.sumi_show_translated_page else SYMR.strings.sumi_show_original_page),
            )
        }
    }
}

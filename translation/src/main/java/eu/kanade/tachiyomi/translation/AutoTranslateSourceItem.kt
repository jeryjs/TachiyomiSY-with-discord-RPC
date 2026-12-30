package eu.kanade.tachiyomi.translation

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.util.system.toast
import mihon.core.metro.metroGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/** Result of the browse long-press toggle; [narrowed] = an empty list (every source) became this one source. */
data class AutoTranslateToggle(val sources: Set<String>, val narrowed: Boolean)

object AutoTranslateSourceToggle {
    /** "Remove" only for an explicitly ticked source; "Add" otherwise (an empty list narrows to it). */
    fun toggle(selected: Set<String>, sourceId: Long): AutoTranslateToggle {
        val id = sourceId.toString()
        return if (id in selected) {
            AutoTranslateToggle(selected - id, narrowed = false)
        } else {
            AutoTranslateToggle(selected + id, narrowed = selected.isEmpty())
        }
    }
}

/** Browse > source long-press row: "Add to / Remove from Auto-Translate" for this exact source (id = name + language). */
@Composable
fun AutoTranslateSourceItem(sourceId: Long, sourceName: String, onDone: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.metroGraph<TranslationGraph>().backgroundTranslation.prefs }
    val enabled by prefs.enabled.collectAsState()
    if (!enabled) return
    val selected by prefs.autoTranslateSources.collectAsState()
    val ticked = sourceId.toString() in selected
    Text(
        text = stringResource(
            if (ticked) SYMR.strings.translation_remove_auto_translate else SYMR.strings.translation_add_auto_translate,
        ),
        modifier = Modifier
            .clickable {
                val r = AutoTranslateSourceToggle.toggle(prefs.autoTranslateSources.get(), sourceId)
                prefs.autoTranslateSources.set(r.sources)
                if (r.narrowed && !prefs.narrowNoteShown.get()) {
                    prefs.narrowNoteShown.set(true)
                    context.toast(context.stringResource(SYMR.strings.translation_narrow_note, sourceName), Toast.LENGTH_LONG)
                }
                onDone()
            }
            .fillMaxWidth()
            .padding(vertical = 16.dp),
    )
}

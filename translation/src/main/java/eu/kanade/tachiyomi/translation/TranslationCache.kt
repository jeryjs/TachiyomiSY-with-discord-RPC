package eu.kanade.tachiyomi.translation

import com.hippo.unifile.UniFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Translation storage: `<base>/translations/<chapterId>/<pageIndex>.<ext>` keyed by ids (survives renames,
 * CBZ-agnostic) + `index.json` per chapter (source hash, job id, result hash, options key).
 * Online chapters are size-capped (LRU by chapter); downloaded chapters are kept until the chapter is deleted.
 */
class TranslationCache(
    private val root: () -> UniFile?,
    private val onlineCapBytes: Long = DEFAULT_ONLINE_CAP,
    private val json: Json = SumiProtocol.json,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    data class Entry(
        val page: Int,
        val ext: String,
        val source: String,
        val job: String,
        val result: String,
        val options: String,
        val size: Long,
    )

    @Serializable
    data class Index(
        val online: Boolean = false,
        val mangaId: Long = -1,
        val lastUsed: Long = 0,
        val entries: Map<Int, Entry> = emptyMap(),
    )

    private val lock = Any()
    private val indexes = HashMap<Long, Index>()

    private fun chapterDir(chapterId: Long, create: Boolean): UniFile? {
        val r = root() ?: return null
        val name = chapterId.toString()
        return if (create) r.createDirectory(name) else r.findFile(name)
    }

    private fun loadIndex(chapterId: Long): Index = synchronized(lock) {
        indexes[chapterId] ?: run {
            val idx = chapterDir(chapterId, false)?.findFile(INDEX)?.openInputStream()?.use {
                runCatching { json.decodeFromString(Index.serializer(), it.readBytes().decodeToString()) }.getOrNull()
            } ?: Index()
            indexes[chapterId] = idx
            idx
        }
    }

    private fun saveIndex(chapterId: Long, idx: Index) {
        indexes[chapterId] = idx
        val dir = chapterDir(chapterId, true) ?: return
        val f = dir.findFile(INDEX) ?: dir.createFile(INDEX) ?: return
        f.openOutputStream().use { it.write(json.encodeToString(Index.serializer(), idx).encodeToByteArray()) }
    }

    /** Cached entry for this page if it matches the source bytes (when known) and options. */
    fun lookup(chapterId: Long, pageIndex: Int, optionsKey: String, sourceSha: String? = null): Entry? =
        synchronized(lock) {
            val e = loadIndex(chapterId).entries[pageIndex] ?: return null
            if (e.options != optionsKey) return null
            if (sourceSha != null && e.source != sourceSha) return null
            e
        }

    /** File for a looked-up entry; null if it vanished (index is repaired). */
    fun file(chapterId: Long, entry: Entry): UniFile? = synchronized(lock) {
        val f = chapterDir(chapterId, false)?.findFile(fileName(entry.page, entry.ext))
        if (f == null || !f.exists()) {
            val idx = loadIndex(chapterId)
            saveIndex(chapterId, idx.copy(entries = idx.entries - entry.page))
            return null
        }
        touch(chapterId)
        f
    }

    fun put(chapterId: Long, mangaId: Long, online: Boolean, entry: Entry, bytes: ByteArray) {
        synchronized(lock) {
            val dir = chapterDir(chapterId, true) ?: return
            val idx = loadIndex(chapterId)
            idx.entries[entry.page]?.let { old ->
                if (old.ext != entry.ext) dir.findFile(fileName(old.page, old.ext))?.delete()
            }
            val name = fileName(entry.page, entry.ext)
            val f = dir.findFile(name) ?: dir.createFile(name) ?: return
            f.openOutputStream().use { it.write(bytes) }
            // A chapter becomes "kept" once any put says it is downloaded.
            saveIndex(
                chapterId,
                idx.copy(
                    online = if (idx.entries.isEmpty()) online else idx.online && online,
                    mangaId = mangaId,
                    lastUsed = now(),
                    entries = idx.entries + (entry.page to entry.copy(size = bytes.size.toLong())),
                ),
            )
            if (online) evictOnline(keep = chapterId)
        }
    }

    /** Stored pages of a chapter in page order (reader for chapters whose original was deleted). */
    fun pages(chapterId: Long): List<UniFile> = synchronized(lock) {
        val dir = chapterDir(chapterId, false) ?: return emptyList()
        loadIndex(chapterId).entries.values.sortedBy { it.page }
            .mapNotNull { dir.findFile(fileName(it.page, it.ext)) }
    }

    /** This exact source image was sent before (retranslate / options change): the server likely has it. */
    fun knowsSource(chapterId: Long, sourceSha: String): Boolean =
        loadIndex(chapterId).entries.values.any { it.source == sourceSha }

    fun hasChapter(chapterId: Long): Boolean = loadIndex(chapterId).entries.isNotEmpty()

    fun deleteChapter(chapterId: Long) = deleteChapters(listOf(chapterId))

    fun deleteChapters(chapterIds: Collection<Long>) = synchronized(lock) {
        chapterIds.forEach { id ->
            indexes.remove(id)
            chapterDir(id, false)?.delete()
        }
    }

    /** Deletes every chapter of [mangaId] (scans the chapter indexes; rare operation). */
    fun deleteManga(mangaId: Long, keep: Set<Long> = emptySet()) = synchronized(lock) {
        val r = root() ?: return@synchronized
        r.listFiles().orEmpty()
            .mapNotNull { it.name?.toLongOrNull() }
            .filter { it !in keep && loadIndex(it).mangaId == mangaId }
            .forEach { id ->
                indexes.remove(id)
                chapterDir(id, false)?.delete()
            }
    }

    private fun touch(chapterId: Long) {
        val idx = loadIndex(chapterId)
        if (now() - idx.lastUsed > TOUCH_GRANULARITY_MS) saveIndex(chapterId, idx.copy(lastUsed = now()))
    }

    private fun evictOnline(keep: Long) {
        val r = root() ?: return
        val online = r.listFiles().orEmpty()
            .mapNotNull { it.name?.toLongOrNull() }
            .map { it to loadIndex(it) }
            .filter { (_, idx) -> idx.online }
        var total = online.sumOf { (_, idx) -> idx.entries.values.sumOf { it.size } }
        for ((id, idx) in online.sortedBy { it.second.lastUsed }) {
            if (total <= onlineCapBytes) break
            if (id == keep) continue
            total -= idx.entries.values.sumOf { it.size }
            indexes.remove(id)
            chapterDir(id, false)?.delete()
        }
    }

    companion object {
        const val DIR = "translations"
        const val INDEX = "index.json"
        const val DEFAULT_ONLINE_CAP = 300L * 1024 * 1024
        private const val TOUCH_GRANULARITY_MS = 60_000L

        fun fileName(pageIndex: Int, ext: String) = "$pageIndex.$ext"

        /** Options that change the output; a mismatch is a cache miss. */
        fun optionsKey(targetLang: String, format: String, quality: Int, debugBoxes: Boolean = false) =
            "$targetLang|$format|$quality" + if (debugBoxes) "|boxes" else ""
    }
}

package eu.kanade.tachiyomi.translation

import com.hippo.unifile.UniFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A chapter's place in the stores: [path] null = online cache, else its dir relative to the downloads root. */
data class ChapterRef(val chapterId: Long, val mangaId: Long, val path: List<String>? = null) {
    val online: Boolean get() = path == null
}

/**
 * Translated pages `<pageIndex>.<ext>` + `index.json` (ids, source hash, job id, result hash, options) per chapter:
 * - online: `<cacheDir>/translations/<chapterId>/`, size-capped (LRU by chapter), clearable;
 * - downloaded: `downloads/<Source>.translation/<Manga>/<Chapter>/` (DownloadProvider names), kept until the
 *   chapter is deleted. Always folders, also when downloads are CBZ. A dir a rename missed is found by the
 *   chapter id in its index (fallback lookup inside the manga dir).
 */
class TranslationCache(
    private val onlineRoot: () -> UniFile?,
    private val downloadsRoot: () -> UniFile?,
    private val onlineCapBytes: () -> Long = { DEFAULT_ONLINE_CAP },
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
        val chapterId: Long = -1,
        val mangaId: Long = -1,
        val lastUsed: Long = 0,
        val entries: Map<Int, Entry> = emptyMap(),
    )

    private val lock = Any()
    private val indexes = HashMap<Pair<Boolean, Long>, Index>()

    /** Resolved downloaded chapter dirs (SAF lookups are binder calls). */
    private val dirs = HashMap<Long, UniFile>()

    /** Bumped when a chapter's translations are deleted: a write started before that is dropped, not resurrected. */
    private val epochs = HashMap<Long, Int>()

    /** The chapter's delete epoch; take it before the work whose result goes to [put]. */
    fun epoch(chapterId: Long): Int = synchronized(lock) { epochs[chapterId] ?: 0 }

    /** Downloaded chapters the id fallback did not find this session. */
    private val absent = HashSet<Long>()

    private val ChapterRef.memoKey get() = online to chapterId

    private fun resolve(path: List<String>, create: Boolean): UniFile? =
        path.fold(downloadsRoot()) { dir, name -> dir?.let { if (create) it.createDirectory(name) else it.findFile(name) } }

    private fun chapterDir(ref: ChapterRef, create: Boolean): UniFile? {
        val path = ref.path ?: return onlineRoot()?.let { root ->
            val name = ref.chapterId.toString()
            if (create) root.createDirectory(name) else root.findFile(name)
        }
        dirs[ref.chapterId]?.takeIf { it.exists() }?.let { return it }
        val dir = resolve(path, false) ?: findById(path, ref.chapterId) ?: if (create) resolve(path, true) else null
        if (dir != null) {
            dirs[ref.chapterId] = dir
            absent -= ref.chapterId
        }
        return dir
    }

    /** Fallback: a dir in the expected manga dir whose index carries this chapter id. */
    private fun findById(path: List<String>, chapterId: Long): UniFile? {
        if (chapterId in absent) return null
        val found = resolve(path.dropLast(1), false)?.listFiles().orEmpty()
            .firstOrNull { it.isDirectory && readIndex(it)?.chapterId == chapterId }
        if (found == null) absent += chapterId
        return found
    }

    private fun readIndex(dir: UniFile): Index? = dir.findFile(INDEX)?.openInputStream()?.use {
        runCatching { json.decodeFromString(Index.serializer(), it.readBytes().decodeToString()) }.getOrNull()
    }

    private fun loadIndex(ref: ChapterRef): Index = synchronized(lock) {
        indexes.getOrPut(ref.memoKey) { chapterDir(ref, false)?.let(::readIndex) ?: Index() }
    }

    private fun saveIndex(ref: ChapterRef, idx: Index) {
        val full = idx.copy(chapterId = ref.chapterId, mangaId = ref.mangaId)
        indexes[ref.memoKey] = full
        val dir = chapterDir(ref, true) ?: return
        val f = dir.findFile(INDEX) ?: dir.createFile(INDEX) ?: return
        f.openOutputStream().use { it.write(json.encodeToString(Index.serializer(), full).encodeToByteArray()) }
    }

    /** Cached entry for this page if it matches the source bytes (when known) and options. */
    fun lookup(ref: ChapterRef, pageIndex: Int, optionsKey: String, sourceSha: String? = null): Entry? =
        synchronized(lock) {
            val e = loadIndex(ref).entries[pageIndex] ?: return null
            if (e.options != optionsKey) return null
            if (sourceSha != null && e.source != sourceSha) return null
            e
        }

    /** File for a looked-up entry; null if it vanished (index is repaired). */
    fun file(ref: ChapterRef, entry: Entry): UniFile? = synchronized(lock) {
        val f = chapterDir(ref, false)?.findFile(fileName(entry.page, entry.ext))
        if (f == null || !f.exists()) {
            val idx = loadIndex(ref)
            saveIndex(ref, idx.copy(entries = idx.entries - entry.page))
            return null
        }
        if (ref.online) touch(ref)
        f
    }

    /** Stores one page; skipped when the chapter was deleted since [epoch] was taken (null = always store). */
    fun put(ref: ChapterRef, entry: Entry, bytes: ByteArray, epoch: Int? = null) {
        synchronized(lock) {
            if (epoch != null && epoch != (epochs[ref.chapterId] ?: 0)) return
            val dir = chapterDir(ref, true) ?: return
            val idx = loadIndex(ref)
            idx.entries[entry.page]?.let { old ->
                if (old.ext != entry.ext) dir.findFile(fileName(old.page, old.ext))?.delete()
            }
            val name = fileName(entry.page, entry.ext)
            val f = dir.findFile(name) ?: dir.createFile(name) ?: return
            f.openOutputStream().use { it.write(bytes) }
            saveIndex(
                ref,
                idx.copy(lastUsed = now(), entries = idx.entries + (entry.page to entry.copy(size = bytes.size.toLong()))),
            )
            if (ref.online) evictOnline(keep = ref.chapterId)
        }
    }

    /** Stored pages of a chapter in page order (reader for chapters whose original was deleted). */
    fun pages(ref: ChapterRef): List<UniFile> = synchronized(lock) {
        val dir = chapterDir(ref, false) ?: return emptyList()
        loadIndex(ref).entries.values.sortedBy { it.page }.mapNotNull { dir.findFile(fileName(it.page, it.ext)) }
    }

    /** This exact source image was sent before (retranslate / options change): the server likely has it. */
    fun knowsSource(ref: ChapterRef, sourceSha: String): Boolean =
        loadIndex(ref).entries.values.any { it.source == sourceSha }

    /** Deletes the chapters' translations from both stores; a manga / source dir left empty goes too. */
    fun deleteChapters(refs: Collection<ChapterRef>) = synchronized(lock) {
        refs.forEach { ref ->
            listOfNotNull(ref, ref.copy(path = null).takeIf { !ref.online }).forEach { r ->
                indexes.remove(r.memoKey)
                chapterDir(r, false)?.delete()
            }
            dirs.remove(ref.chapterId)
            epochs[ref.chapterId] = (epochs[ref.chapterId] ?: 0) + 1
        }
        refs.mapNotNullTo(HashSet()) { it.path?.dropLast(1) }.forEach { path -> resolve(path, false)?.let(::deleteIfEmpty) }
    }

    /** Every chapter of [mangaId] in both stores; [mangaPath] = its downloaded manga dir. */
    fun deleteManga(mangaId: Long, mangaPath: List<String>?) = synchronized(lock) {
        onlineRoot()?.listFiles().orEmpty()
            .mapNotNull { it.name?.toLongOrNull() }
            .filter { loadIndex(ChapterRef(it, mangaId)).mangaId == mangaId }
            .forEach { id -> deleteChapters(listOf(ChapterRef(id, mangaId))) }
        val mangaDir = mangaPath?.let { resolve(it, false) } ?: return@synchronized
        mangaDir.listFiles().orEmpty().forEach { dir ->
            val id = readIndex(dir)?.chapterId
            dir.delete()
            if (id != null) {
                indexes.remove(false to id)
                dirs.remove(id)
                epochs[id] = (epochs[id] ?: 0) + 1
            }
        }
        deleteIfEmpty(mangaDir)
    }

    /**
     * Orphan cleanup for one manga: downloaded translation dirs under [mangaPath] whose chapter id is not in
     * [chapterIds] (or that have no index) and online entries of [mangaId] for unknown chapters. Returns dirs removed.
     */
    fun prune(mangaId: Long, mangaPath: List<String>?, chapterIds: Set<Long>): Int = synchronized(lock) {
        var n = 0
        onlineRoot()?.listFiles().orEmpty()
            .mapNotNull { it.name?.toLongOrNull() }
            .filter { it !in chapterIds && loadIndex(ChapterRef(it, mangaId)).mangaId == mangaId }
            .forEach { id ->
                deleteChapters(listOf(ChapterRef(id, mangaId)))
                n++
            }
        val mangaDir = mangaPath?.let { resolve(it, false) } ?: return@synchronized n
        mangaDir.listFiles().orEmpty().filter { it.isDirectory }.forEach { dir ->
            val id = readIndex(dir)?.chapterId
            if (id == null || id !in chapterIds) {
                dir.delete()
                if (id != null) {
                    indexes.remove(false to id)
                    dirs.remove(id)
                }
                n++
            }
        }
        deleteIfEmpty(mangaDir)
        n
    }

    /** Translation tree of a download dir that no longer belongs to any manga: `<sourceDir>.translation/<mangaDir>`. */
    fun deleteOrphanMangaDir(sourceDir: String, mangaDir: String): Boolean = synchronized(lock) {
        val dir = resolve(listOf(sourceDir + SOURCE_SUFFIX, mangaDir), false) ?: return@synchronized false
        dir.delete()
        dirs.clear()
        absent.clear()
        resolve(listOf(sourceDir + SOURCE_SUFFIX), false)?.let { if (it.listFiles()?.isEmpty() == true) it.delete() }
        true
    }

    /** Deletes an empty manga dir, then its source dir if that is empty too. */
    private fun deleteIfEmpty(mangaDir: UniFile) {
        if (mangaDir.listFiles()?.isEmpty() != true) return
        val sourceDir = mangaDir.parentFile
        mangaDir.delete()
        if (sourceDir?.listFiles()?.isEmpty() == true) sourceDir.delete()
    }

    /** Download rename hook: renames `parent/from` to `parent/to` in the downloads root, if present. */
    fun rename(parent: List<String>, from: String, to: String) = synchronized(lock) {
        if (from == to) return@synchronized
        val dir = resolve(parent + from, false) ?: return@synchronized
        if (from.equals(to, ignoreCase = true) && !dir.renameTo(to + TMP_SUFFIX)) return@synchronized
        dir.renameTo(to)
        dirs.clear()
        absent.clear()
    }

    /** Size of the online cache in bytes. */
    fun onlineSize(): Long = onlineRoot()?.let(::sizeOf) ?: 0L

    /** "Clear translation cache": every online chapter; returns the number of files deleted. */
    fun clearOnline(): Int = synchronized(lock) {
        indexes.keys.removeAll { it.first }
        onlineRoot()?.listFiles().orEmpty().sumOf { dir ->
            val n = dir.listFiles()?.size ?: 1
            if (dir.delete()) n else 0
        }
    }

    private fun sizeOf(f: UniFile): Long = if (f.isDirectory) f.listFiles().orEmpty().sumOf(::sizeOf) else f.length()

    private fun touch(ref: ChapterRef) {
        val idx = loadIndex(ref)
        if (now() - idx.lastUsed > TOUCH_GRANULARITY_MS) saveIndex(ref, idx.copy(lastUsed = now()))
    }

    private fun evictOnline(keep: Long) {
        val online = onlineRoot()?.listFiles().orEmpty()
            .mapNotNull { it.name?.toLongOrNull() }
            .map { it to loadIndex(ChapterRef(it, -1)) }
        var total = online.sumOf { (_, idx) -> idx.entries.values.sumOf { it.size } }
        val cap = onlineCapBytes()
        for ((id, idx) in online.sortedBy { it.second.lastUsed }) {
            if (total <= cap) break
            if (id == keep) continue
            total -= idx.entries.values.sumOf { it.size }
            indexes.remove(true to id)
            chapterDir(ChapterRef(id, -1), false)?.delete()
        }
    }

    companion object {
        const val DIR = "translations"
        const val INDEX = "index.json"

        /** `<Source>.translation` next to the source's download dir; never a valid source dir name ("Name (LANG)"). */
        const val SOURCE_SUFFIX = ".translation"
        private const val TMP_SUFFIX = "_tmp"
        const val DEFAULT_ONLINE_CAP = 300L * 1024 * 1024
        private const val TOUCH_GRANULARITY_MS = 60_000L

        fun fileName(pageIndex: Int, ext: String) = "$pageIndex.$ext"

        /** Options that change the output; a mismatch is a cache miss. */
        fun optionsKey(
            targetLang: String,
            format: String,
            quality: Int,
            debugBoxes: Boolean = false,
            instructions: String = "",
            vision: Boolean = false,
        ) = "$targetLang|$format|$quality" +
            (if (debugBoxes) "|boxes" else "") +
            (if (instructions.isNotEmpty()) "|i:" + SumiPositionKeys.sha256Hex(instructions.toByteArray()).take(16) else "") +
            (if (vision) "|vision" else "")
    }
}

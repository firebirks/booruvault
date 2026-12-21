package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.util.ProblemException
import io.github.firebirks.booruvault.util.isAbsent
import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.FileLocks
import io.github.firebirks.booruvault.vault.crypto.Recipient
import io.github.firebirks.booruvault.vault.crypto.SealedFile
import io.github.firebirks.booruvault.vault.crypto.SealedFormat
import io.github.firebirks.booruvault.vault.crypto.SealedOutputStream
import io.github.firebirks.booruvault.vault.crypto.SyncedFileOutputStream
import io.github.firebirks.booruvault.vault.crypto.VaultKeys
import io.github.firebirks.booruvault.vault.crypto.isSealedFormatFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

class VaultMissingException : ProblemException(Problem.Code.NO_VAULT)

/** What [VaultStore.repairMeta] did with a meta file no key of the vault reads. */
internal enum class MetaRepair {
    /** Written anew from what the vault still knows of its item. */
    REBUILT,

    /** Gone, with its item: nothing else in the vault knew it. */
    DELETED,

    /**
     * Left as it is: changed since it was judged, the vault's keys changed meanwhile, or its
     * media failed to read in a way that may pass.
     */
    CHANGED,

    /** Left as it is: its new copy could not be written, on a full storage for one. */
    NOT_WRITTEN,
}
class VaultLockedException : ProblemException(Problem.Code.VAULT_LOCKED)

/** A download or import longer than [VaultStore.MAX_MEDIA_BYTES]: stopped where it stood. */
class MediaTooLargeException : ProblemException(Problem.Code.TOO_LARGE)

/**
 * The vault's contents. Every item is three sealed files named by a random id:
 * `media/<id>`, `thumbs/<id>` and `meta/<id>`. The meta files are the source of truth;
 * `index.bin` is a sealed cache of all of them so that unlocking does not decrypt thousands of
 * files, and is rebuilt from them whenever it is missing or unreadable.
 *
 * The index is the whole list in one file, megabytes of it in a large vault, so it is not
 * written for every change: the list in memory is brought up to date at once, and the index
 * once changes have stopped coming for [indexQuietMs], or [indexMaxWaitMs] after the first of a
 * run that does not stop. Nothing is lost by an index that lags, at a lock or at the end of the
 * process: the next unlock reads the meta files it does not list and drops the entries whose
 * files are gone.
 *
 * Writing needs only the public key, so downloads can add items while the vault is locked;
 * they appear the next time it is unlocked.
 */
@OptIn(ExperimentalSerializationApi::class)
class VaultStore(
    private val root: File,
    private val manager: VaultManager,
    private val json: Json,
    scope: CoroutineScope,
    private val indexQuietMs: Long = 30_000,
    private val indexMaxWaitMs: Long = 120_000,
    /** Runs just before the list is read after an unlock; lets a test land a lock in the read. */
    private val beforeLoad: () -> Unit = {},
) {
    private val mediaDir = File(root, "media")
    private val thumbDir = File(root, "thumbs")
    private val metaDir = File(root, "meta")
    private val indexFile = File(root, "index.bin")
    private val listSerializer = ListSerializer(VaultItem.serializer())

    private val mutex = Mutex()
    private val reconcileRequests = Channel<Unit>(Channel.CONFLATED)
    private val indexRequests = Channel<Unit>(Channel.CONFLATED)

    /** True while the list in memory holds what the index on storage does not. Guarded by [mutex]. */
    private var indexStale = false

    /** How many times the index has been written; tests count on it. */
    @Volatile
    internal var indexWrites = 0
        private set

    /** Completed once leftovers of interrupted writes are gone; writes wait for it. */
    private val cleaned = CompletableDeferred<Unit>()
    private var loadedKeys: VaultKeys? = null

    private val _items = MutableStateFlow<List<VaultItem>>(emptyList())

    /** Newest first. Empty while locked. */
    val items: StateFlow<List<VaultItem>> = _items.asStateFlow()

    /** Items committed and not in [items] yet, which takes in those of a burst together. Empty while locked. */
    private val arriving = MutableStateFlow<List<VaultItem>>(emptyList())

    /** What the vault holds this moment: [items], and what was committed since they were last brought up to date. */
    val held: Flow<List<VaultItem>> = combine(_items, arriving) { listed, coming -> listed + coming }

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** Whether [items] is the vault's list, read since the last unlock; false while locked. */
    private val loaded = MutableStateFlow(false)

    /**
     * Returns once [items] is the vault's list, or at once while the vault is locked, when there
     * is no list to wait for. Right after an unlock the list is still being read, and until then
     * nothing in the vault can be told apart from what is not.
     */
    suspend fun awaitLoaded() {
        combine(manager.state, loaded) { state, read -> read || state !is VaultState.Unlocked }.first { it }
    }

    init {
        scope.launch(Dispatchers.IO) {
            // Leftovers of writes interrupted by a crash, the re-sealer's copies included; new
            // writes wait until this is done.
            try {
                mediaDir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
                thumbDir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
                metaDir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
                // The settings', cookies', queue's, index's and header's own, cut short at the rename.
                // Each under the lock its write takes: a save begun since the start, its copy not
                // yet renamed into place, must not lose it.
                root.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }?.forEach { tmp ->
                    synchronized(FileLocks.of(File(root, tmp.name.removeSuffix(".tmp")))) { tmp.delete() }
                }
                listOf(root, mediaDir, thumbDir, metaDir).forEach { dir -> dir.listFiles { f -> f.name.endsWith(".rekey") }?.forEach { it.delete() } }
                dropUncommitted()
            } finally {
                cleaned.complete(Unit)
            }
            manager.state.collect { state ->
                mutex.withLock {
                    if (state is VaultState.Unlocked) {
                        // A password change opens the vault anew over a list that may be ahead
                        // of the index: written first, it is not read back one file at a time.
                        flushIndex()
                        _loading.value = true
                        try {
                            beforeLoad()
                            load(state.keys)
                        } finally {
                            _loading.value = false
                            // Even when reading failed: what waits on it must not wait for good.
                            loaded.value = true
                        }
                    } else {
                        // Nothing is written on the way out: a lock forgets at once, and a
                        // write still waiting must not take the emptied list for the vault's.
                        indexStale = false
                        loadedKeys = null
                        loaded.value = false
                        _items.value = emptyList()
                        arriving.value = emptyList()
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            for (request in reconcileRequests) {
                mutex.withLock { loadedKeys?.let { reconcile(it) } }
                // New items tend to arrive in bursts; batch them into fewer passes.
                delay(750)
            }
        }
        scope.launch(Dispatchers.IO) {
            for (request in indexRequests) {
                // Until changes stop coming for a while, though not past the longest wait.
                val deadline = System.nanoTime() + indexMaxWaitMs * 1_000_000
                while (true) {
                    val left = (deadline - System.nanoTime()) / 1_000_000
                    if (left <= 0) break
                    withTimeoutOrNull(minOf(indexQuietMs, left)) { indexRequests.receive() } ?: break
                }
                mutex.withLock { flushIndex() }
            }
        }
    }

    /**
     * Deletes the media and thumbnails no meta file names: a download or an import whose process
     * ended after its file was written and before the item was committed, or a deletion cut short
     * after its meta file went. No item lists them, so nothing else would ever take them away.
     * Run before any write, at the start of the process: a write under way would look the same.
     * Only against a listing of the meta files that worked, where one that failed would make
     * every file look uncommitted.
     */
    private fun dropUncommitted() {
        val committed = metaDir.list()?.toHashSet() ?: return
        for (dir in listOf(mediaDir, thumbDir)) {
            dir.listFiles { f -> f.isFile && ID.matches(f.name) && f.name !in committed }?.forEach { it.delete() }
        }
    }

    fun newId(): String = UUID.randomUUID().toString()

    /**
     * An id names a file in the vault's folders; only the UUIDs the app makes are accepted, so a
     * forged meta file, sealed to the public key that sits in clear in the header, cannot name
     * a path outside them.
     */
    private fun checkId(id: String): String {
        if (!ID.matches(id)) throw IllegalArgumentException("not a vault id")
        return id
    }

    fun containsPost(sourceId: String, postId: Long): Boolean = holds { it.postId == postId && it.sourceId == sourceId }

    fun containsMd5(md5: String): Boolean = holds { it.md5.equals(md5, ignoreCase = true) }

    // What arrives is looked at first: listed meanwhile, it is found among the items.
    private fun holds(item: (VaultItem) -> Boolean): Boolean = arriving.value.any(item) || _items.value.any(item)

    /** Whether what the vault holds can be read; a locked one can only be added to. */
    val unlocked: Boolean get() = manager.keys != null

    private fun requireKeys(): VaultKeys = manager.keys ?: throw VaultLockedException()

    /** Seals what [block] writes as the media of item [id]. Returns the plaintext size. */
    suspend fun writeMedia(id: String, block: suspend (OutputStream) -> Unit): Long = withContext(Dispatchers.IO) {
        checkId(id)
        cleaned.await()
        manager.sealing { recipient ->
            mediaDir.mkdirs()
            val part = File(mediaDir, "$id.part")
            try {
                // Synced before the rename, as every write that becomes a file of the vault is: a
                // power cut right after must not leave an item that is there in name only.
                val sealed = SealedOutputStream(SyncedFileOutputStream(part).buffered(256 * 1024), recipient)
                sealed.use { block(CappedOutputStream(it, MAX_MEDIA_BYTES)) }
                if (!part.moveOver(File(mediaDir, id))) throw IOException("cannot store media")
                sealed.bytesWritten
            } catch (e: Throwable) {
                part.delete()
                throw e
            }
        } ?: throw VaultMissingException()
    }

    suspend fun writeThumbnail(id: String, jpeg: ByteArray) = withContext(Dispatchers.IO) {
        checkId(id)
        cleaned.await()
        manager.sealing { recipient ->
            thumbDir.mkdirs()
            val part = File(thumbDir, "$id.part")
            SealedOutputStream(SyncedFileOutputStream(part).buffered(), recipient, quantum = SealedFormat.SMALL_QUANTUM).use { it.write(jpeg) }
            if (!part.moveOver(File(thumbDir, id))) throw IOException("cannot store thumbnail")
        } ?: throw VaultMissingException()
    }

    /** Makes an item whose media is already written visible. */
    suspend fun commit(item: VaultItem) = withContext(Dispatchers.IO) {
        checkId(item.id)
        cleaned.await()
        manager.sealing { recipient ->
            metaDir.mkdirs()
            val tmp = File(metaDir, "${item.id}.tmp")
            val bytes = json.encodeToString(VaultItem.serializer(), item).toByteArray()
            // A restore refuses a metadata file over 4 MiB, and with it the whole backup: one
            // that large is refused here instead, where the download fails and nothing is lost.
            if (bytes.size > MAX_META_BYTES) {
                bytes.fill(0)
                throw ProblemException(Problem.Code.BAD_RESPONSE)
            }
            try {
                SealedOutputStream(SyncedFileOutputStream(tmp).buffered(), recipient, quantum = SealedFormat.SMALL_QUANTUM).use { it.write(bytes) }
            } finally {
                bytes.fill(0)
            }
            if (!tmp.moveOver(File(metaDir, item.id))) throw IOException("cannot store metadata")
        } ?: throw VaultMissingException()
        if (unlocked) {
            arriving.update { it + item }
            // A lock that came in between has emptied it already.
            if (!unlocked) arriving.value = emptyList()
        }
        reconcileRequests.trySend(Unit)
    }

    /** Removes whatever was written for an item that will not be committed. */
    fun discard(id: String) {
        checkId(id)
        // Under the locks the re-keyer takes to put its copies in place, or one could come back.
        FileLocks.delete(File(metaDir, id))
        FileLocks.delete(File(mediaDir, id))
        File(mediaDir, "$id.part").delete()
        FileLocks.delete(File(thumbDir, id))
    }

    suspend fun delete(ids: Set<String>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ids.forEach(::checkId)
            // Meta first: an item without meta is gone even if the rest outlives a crash.
            ids.forEach { FileLocks.delete(File(metaDir, it)) }
            ids.forEach { discard(it) }
            _items.value = _items.value.filterNot { it.id in ids }
            arriving.update { list -> list.filterNot { it.id in ids } }
            indexChanged()
        }
    }

    fun openMedia(id: String): SealedFile = open(File(mediaDir, checkId(id)), requireKeys())

    fun openThumbnail(id: String): SealedFile = open(File(thumbDir, checkId(id)), requireKeys())

    /**
     * Opens [file] with [keys]. One that fails once [keys] are no longer the vault's, wiped by a
     * lock that landed meanwhile, failed for the lock, not for the file: [VaultLockedException].
     */
    internal fun open(file: File, keys: VaultKeys): SealedFile = try {
        SealedFile(file, keys)
    } catch (e: Exception) {
        if (manager.keys !== keys) throw VaultLockedException()
        throw e
    }

    fun item(id: String): VaultItem? = _items.value.firstOrNull { it.id == id }

    private fun load(keys: VaultKeys) {
        // Decoded as it is decrypted, chunk by chunk: the whole index is never in memory as
        // text, which in a large vault would be tens of megabytes that cannot be overwritten.
        val cached = try {
            if (indexFile.exists()) SealedFile(indexFile, keys).use { json.decodeFromStream(listSerializer, it.inputStream()) } else null
        } catch (e: Exception) {
            // Failed after the keys stopped being the vault's, wiped by a lock or replaced: nothing
            // is known of the index, which must not be rebuilt from metadata the same keys cannot
            // read either. The state that follows is loaded in its turn.
            if (manager.keys !== keys) return
            null
        }
        _items.value = cached.orEmpty()
        loadedKeys = keys
        // Without a usable index, every meta file counts as new and the index is rebuilt. What
        // an unlock finds is written at once: it is one write, and the next unlock is spared it.
        reconcile(keys, forceSave = cached == null && indexFile.exists(), atOnce = true)
    }

    /**
     * Brings the list in line with the meta files on disk; the index follows, [atOnce] or when
     * changes settle. A folder that is there and cannot be listed says nothing of what it holds:
     * the list and the index stay as they are, and the next look at the folder tells.
     */
    private fun reconcile(keys: VaultKeys, forceSave: Boolean = false, atOnce: Boolean = false) {
        val listed = metaDir.list() ?: if (metaDir.isAbsent()) emptyArray() else return
        val onDisk = listed.filterNot { it.endsWith(".tmp") }.toSet()
        val current = _items.value
        val kept = current.filter { it.id in onDisk }
        val known = kept.mapTo(HashSet()) { it.id }
        val accepted = ArrayList<VaultItem>()
        val seenPosts = kept.mapNotNullTo(HashSet()) { it.postKey() }
        val seenMd5 = kept.mapNotNullTo(HashSet()) { it.md5?.lowercase() }
        for (id in onDisk - known) {
            val item = try {
                SealedFile(File(metaDir, id), keys).use { sealed ->
                    decode(sealed.readAll()) { text -> json.decodeFromString(VaultItem.serializer(), text) }
                }
            } catch (e: Exception) {
                continue
            }
            // The item must be the file it sits in: a meta file naming another id is not trusted.
            if (item.id != id || !ID.matches(id)) continue
            val postKey = item.postKey()
            val md5 = item.md5?.lowercase()
            if ((postKey != null && postKey in seenPosts) || (md5 != null && md5 in seenMd5)) {
                // Downloaded twice while the vault was locked; keep the first copy.
                discard(item.id)
                continue
            }
            postKey?.let(seenPosts::add)
            md5?.let(seenMd5::add)
            accepted += item
        }
        // Read with keys a lock or a key swap took meanwhile: what did not read says nothing.
        if (manager.keys !== keys) return
        val changed = accepted.isNotEmpty() || kept.size != current.size
        if (changed) _items.value = (kept + accepted).sortedByDescending { it.addedAt }
        // Listed now, or given up for a copy already there or for not reading.
        arriving.update { list -> list.filterNot { it.id in onDisk } }
        if (!changed && !forceSave) return
        indexChanged()
        if (atOnce) flushIndex()
    }

    /**
     * For [VaultRekeyer]: [file], a meta file that no key of the vault reads any more, as
     * [snapshot] found it. Its item is not lost with it while the vault still knows it: the meta
     * file is written anew, sealed to the current key, from the item the list holds, which the
     * index brought; without one, from its media, if that reads with [keys]. Only an item known
     * nowhere, whose media is gone or fails the format's own checks, goes with its meta file,
     * which is then deleted. Each under the meta file's lock, and only while it is as [snapshot]
     * found it. A meta file changed meanwhile, keys the vault no longer holds, or media that failed
     * to read in a way that may pass, leave it as it is: [MetaRepair.CHANGED]; a new copy that
     * could not be written leaves it too: [MetaRepair.NOT_WRITTEN]. Nothing is thrown.
     */
    internal suspend fun repairMeta(file: File, snapshot: FileSnapshot, keys: VaultKeys): MetaRepair {
        val id = file.name
        if (!ID.matches(id) || file.absoluteFile.parentFile != metaDir.absoluteFile) return MetaRepair.CHANGED
        awaitLoaded()
        if (manager.keys !== keys) return MetaRepair.CHANGED
        val listed = item(id)
        // Dated as the meta file was, which nothing re-sealed: the media's time is the re-sealing's.
        val item = listed ?: when (val read = readMedia(id, keys, snapshot.lastModified)) {
            is MediaRead.Item -> read.item
            MediaRead.Unknown -> return MetaRepair.CHANGED
            MediaRead.Unreadable -> {
                // With keys taken meanwhile, a failure says nothing of the file.
                if (manager.keys !== keys) return MetaRepair.CHANGED
                return if (deleteIfUnchanged(file, snapshot)) MetaRepair.DELETED else MetaRepair.CHANGED
            }
        }
        val outcome = withContext(Dispatchers.IO) {
            val tmp = File(metaDir, "$id.tmp")
            try {
                manager.sealing { recipient ->
                    val bytes = json.encodeToString(VaultItem.serializer(), item).toByteArray()
                    try {
                        SealedOutputStream(SyncedFileOutputStream(tmp).buffered(), recipient, quantum = SealedFormat.SMALL_QUANTUM).use { it.write(bytes) }
                    } finally {
                        bytes.fill(0)
                    }
                    val moved = synchronized(FileLocks.of(file)) { snapshot.matches(file) && tmp.moveOver(file) }
                    if (!moved) tmp.delete()
                    if (moved) MetaRepair.REBUILT else MetaRepair.CHANGED
                } ?: MetaRepair.CHANGED
            } catch (e: CancellationException) {
                tmp.delete()
                throw e
            } catch (e: Exception) {
                // No room for the copy, for one: the damaged file stays where it is, for the next try.
                tmp.delete()
                MetaRepair.NOT_WRITTEN
            }
        }
        // An item the list did not hold is listed from its new meta file, as one committed is.
        if (outcome == MetaRepair.REBUILT && listed == null) reconcileRequests.trySend(Unit)
        return outcome
    }

    /** What an item's media tells of it, for [repairMeta]. */
    private sealed interface MediaRead {
        /** The least of the item: see [readMedia]. */
        class Item(val item: VaultItem) : MediaRead

        /** Gone, or failing the format's own checks: no later read will mend it. */
        data object Unreadable : MediaRead

        /** A read that failed in a way that may pass: nothing is known of the media. */
        data object Unknown : MediaRead
    }

    /**
     * The least of an item that [id]'s media tells, when it reads with [keys]: its size, its kind
     * from its first bytes, and whether a thumbnail is there; dated [addedAt], or the media's own
     * time when that is not known.
     */
    private fun readMedia(id: String, keys: VaultKeys, addedAt: Long): MediaRead {
        val media = File(mediaDir, id)
        if (!media.exists()) return MediaRead.Unreadable
        return try {
            SealedFile(media, keys).use { sealed ->
                val head = ByteArray(minOf(sealed.size, SNIFF_BYTES.toLong()).toInt())
                val (mime, extension) = try {
                    if (head.isNotEmpty() && sealed.read(0, head, 0, head.size) != head.size) return MediaRead.Unreadable
                    sniff(head)
                } finally {
                    head.fill(0)
                }
                MediaRead.Item(
                    VaultItem(
                        id = id,
                        addedAt = addedAt.takeIf { it > 0 } ?: media.lastModified(),
                        fileName = "$id.$extension",
                        mimeType = mime,
                        size = sealed.size,
                        hasThumbnail = File(thumbDir, id).isFile,
                    ),
                )
            }
        } catch (e: Exception) {
            if (e.isSealedFormatFailure()) MediaRead.Unreadable else MediaRead.Unknown
        }
    }

    /** The list in memory has moved on from the index: it is written once changes settle. */
    private fun indexChanged() {
        indexStale = true
        indexRequests.trySend(Unit)
    }

    /** Writes the index if the list has moved on from it. One that cannot be written stays owed. */
    private fun flushIndex() {
        if (indexStale && saveIndex(_items.value)) indexStale = false
    }

    /**
     * Seals [items] as the index, encoded straight into the sealed stream. False when it could
     * not be written, on a full disk for one: the index is a cache, and one left as it was
     * costs the next unlock some reading, where a failure thrown from here would cost the app.
     */
    private fun saveIndex(items: List<VaultItem>): Boolean = manager.sealing { recipient ->
        val tmp = File(root, "index.bin.tmp")
        try {
            SealedOutputStream(SyncedFileOutputStream(tmp).buffered(), recipient, quantum = SealedFormat.SMALL_QUANTUM).use {
                json.encodeToStream(listSerializer, items, it)
            }
            val moved = synchronized(FileLocks.of(indexFile)) { tmp.moveOver(indexFile) }
            if (moved) indexWrites++ else tmp.delete()
            moved
        } catch (e: IOException) {
            tmp.delete()
            false
        }
    } ?: false

    /** Decodes decrypted bytes, then overwrites them. */
    private inline fun <T> decode(bytes: ByteArray, parse: (String) -> T): T = try {
        parse(bytes.decodeToString())
    } finally {
        bytes.fill(0)
    }

    private fun VaultItem.postKey(): String? = if (sourceId != null && postId != null) "$sourceId/$postId" else null


    companion object {
        /** The most one media file may hold; a download or import past it is dropped. */
        const val MAX_MEDIA_BYTES = 2L shl 30

        /**
         * The most an item's metadata may weigh before it is sealed: sealing adds its padding and
         * chunk tags, still under the 4 MiB a restore takes. A post the app read makes a few
         * kilobytes as a rule, and under two megabytes at the very most (see
         * [io.github.firebirks.booruvault.booru.bounded]).
         */
        const val MAX_META_BYTES = 3 shl 20

        internal val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /** How much of a media file [sniff] looks at: an ISO-BMFF file's brands lie within it. */
        internal const val SNIFF_BYTES = 32

        private val AVIF_BRANDS = setOf("avif", "avis")
        private val HEIF_BRANDS = setOf("heic", "heix", "heim", "heis", "mif1", "msf1")

        /**
         * The MIME type and extension of a file whose first bytes are [head]: the formats the vault
         * takes in, else a generic one. An ISO-BMFF file is told by its brands: the major one, and
         * for a generic HEIF one the compatible brands that follow, as far as [head] reaches.
         */
        internal fun sniff(head: ByteArray): Pair<String, String> {
            fun at(offset: Int, vararg bytes: Int) = head.size >= offset + bytes.size && bytes.indices.all { head[offset + it] == bytes[it].toByte() }
            fun brand(offset: Int) = String(head, offset, 4, Charsets.ISO_8859_1)
            return when {
                at(0, 0xff, 0xd8, 0xff) -> "image/jpeg" to "jpg"
                at(0, 0x89, 0x50, 0x4e, 0x47) -> "image/png" to "png"
                at(0, 0x47, 0x49, 0x46, 0x38) -> "image/gif" to "gif"
                at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> "image/webp" to "webp"
                at(0, 0x1a, 0x45, 0xdf, 0xa3) -> "video/webm" to "webm"
                at(0, 0x50, 0x4b, 0x03, 0x04) -> "application/zip" to "zip"
                at(4, 0x66, 0x74, 0x79, 0x70) && head.size >= 12 -> {
                    val major = brand(8)
                    // The box's own length bounds its compatible brands, which follow the minor version.
                    val boxLength = ((head[0].toInt() and 0xff) shl 24) or ((head[1].toInt() and 0xff) shl 16) or
                        ((head[2].toInt() and 0xff) shl 8) or (head[3].toInt() and 0xff)
                    val end = if (boxLength in 16..head.size) boxLength else head.size
                    val compatible = (16..end - 4 step 4).map(::brand)
                    when {
                        major in AVIF_BRANDS -> "image/avif" to "avif"
                        major in HEIF_BRANDS -> if (compatible.any { it in AVIF_BRANDS }) "image/avif" to "avif" else "image/heic" to "heic"
                        major == "qt  " -> "video/quicktime" to "mov"
                        else -> "video/mp4" to "mp4"
                    }
                }
                at(0, 0x42, 0x4d) -> "image/bmp" to "bmp"
                else -> "application/octet-stream" to "bin"
            }
        }
    }
}

/** Passes bytes through up to [max] in all, then refuses the rest. */
private class CappedOutputStream(private val out: OutputStream, private val max: Long) : OutputStream() {
    private var written = 0L

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        written += len
        if (written > max) throw MediaTooLargeException()
        out.write(b, off, len)
    }

    override fun flush() = out.flush()

    override fun close() = out.close()
}

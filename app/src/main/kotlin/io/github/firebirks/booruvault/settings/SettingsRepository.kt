package io.github.firebirks.booruvault.settings

import io.github.firebirks.booruvault.booru.BooruSource
import io.github.firebirks.booruvault.booru.Presets
import io.github.firebirks.booruvault.booru.Rating
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.vault.SealedJson
import io.github.firebirks.booruvault.vault.SealedRead
import io.github.firebirks.booruvault.vault.TagCollection
import io.github.firebirks.booruvault.vault.UpgradeNotice
import io.github.firebirks.booruvault.vault.VaultManager
import io.github.firebirks.booruvault.vault.VaultState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
enum class GridSize(val minCellDp: Int) {
    SMALL(96),
    MEDIUM(132),
    LARGE(180),
}

@Serializable
data class AppSettings(
    val sources: List<BooruSource> = Presets.defaults,
    val selectedSourceId: String? = null,
    val allowedRatings: Set<Rating> = setOf(Rating.GENERAL),
    /** One rule per line; a post is hidden when it has every tag of any rule. */
    val blacklist: String = "",
    val gridSize: GridSize = GridSize.MEDIUM,
    val viewerOriginal: Boolean = false,
    val downloadOriginal: Boolean = true,
    val pageSize: Int = 40,
    /** How many results "download all" takes, as last chosen. */
    val batchMax: Int = 100,
    /** Seconds in background before the app locks; 0 locks at once. */
    val autoLockSeconds: Int = 300,
    /**
     * Keep downloading after the vault locks. Off by default: the queue, the sources it uses and
     * their cookies must then stay in memory until it drains.
     */
    val downloadWhileLocked: Boolean = false,
    /** Read pages that keep demanding an anti-bot check through a hidden browser. */
    val hiddenBrowser: Boolean = false,
    /** With Tor on and no Tor Browser, let a link open in a normal browser after a warning. */
    val linksOutsideTor: Boolean = false,
    /** Bookmarked tag sets, shown as collections in the vault. */
    val collections: List<TagCollection> = emptyList(),
    /** Tags the user starred, per source id, in the order they were starred. */
    val favouriteTags: Map<String, List<String>> = emptyMap(),
    /** How many searches named each tag, per source id; the most used are offered with the favourites. */
    val tagUses: Map<String, Map<String, Int>> = emptyMap(),
    val secureScreen: Boolean = true,
    /** Set by an upgrade of the vault, kept here until the user has seen it. */
    val upgradeNotice: UpgradeNotice? = null,
    /** Damaged files the upgrade deleted, kept here until the user has been told. */
    val upgradeDeletedFiles: Int = 0,
) {
    val selectedSource: BooruSource?
        get() = sources.firstOrNull { it.id == selectedSourceId } ?: sources.firstOrNull()

    /** The blacklist's rules, one a line, each a query: see [allows]. */
    val blacklistRules: List<String>
        get() = blacklistLines(blacklist)

    /**
     * Whether the user has set nothing here: the defaults, but for what the app notes on its own,
     * the upgrade's word and the searches' tags, and the source last browsed.
     */
    val untouched: Boolean
        get() = copy(selectedSourceId = null, tagUses = emptyMap(), upgradeNotice = null, upgradeDeletedFiles = 0) == AppSettings()

    /** These settings with what the app noted on its own in [since], settings that stood in for them. */
    fun withNotesOf(since: AppSettings): AppSettings = copy(
        tagUses = (tagUses.keys + since.tagUses.keys).associateWith { id ->
            val counts = tagUses[id].orEmpty().toMutableMap()
            since.tagUses[id].orEmpty().forEach { (tag, uses) -> counts.merge(tag, uses, Int::plus) }
            counts
        },
        upgradeNotice = since.upgradeNotice ?: upgradeNotice,
        upgradeDeletedFiles = upgradeDeletedFiles + since.upgradeDeletedFiles,
    )
}

/**
 * Settings, sources and their API keys, sealed inside the vault (`config.bin`). They exist in
 * memory only while the vault is unlocked; locking resets them to defaults and [ready] to false.
 * A file that does not read is set aside and the settings start afresh; should it read at a later
 * unlock, with nothing set meanwhile, it takes its place again.
 */
class SettingsRepository(
    root: File,
    private val vault: VaultManager,
    json: Json,
    scope: CoroutineScope,
    /** Runs just before the settings are read after an unlock; lets a test land a lock in the read. */
    private val beforeRead: () -> Unit = {},
) {
    private val file = File(root, "config.bin")
    private val store = SealedJson(file, AppSettings.serializer(), json)
    private val mutex = Mutex()

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _ready = MutableStateFlow(false)

    /** True while the vault is unlocked and its settings have been read. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _failures = Channel<Problem>(Channel.BUFFERED)

    /**
     * Each time the settings could not be sealed to storage, or read back from it. A change that
     * did not land holds in memory for the session, as the user made it; settings that could not
     * be read start afresh, the file kept aside. Each is said once, to whoever collects, and
     * kept until someone does: one met with no screen up is not lost.
     */
    val failures: Flow<Problem> = _failures.receiveAsFlow()

    init {
        scope.launch(Dispatchers.IO) {
            vault.state.collect { state ->
                mutex.withLock {
                    if (state is VaultState.Unlocked) {
                        beforeRead()
                        val current = { vault.keys === state.keys }
                        var unreadable = false
                        val read = store.read(state.keys, current) { unreadable = true }
                        // The vault locked, or swapped its keys, during the read: the file is not
                        // known, and defaults taken for it would be sealed over it by the next edit.
                        // The state that follows is read in its turn.
                        if (read is SealedRead.Stale) return@withLock
                        val found = (read as? SealedRead.Found)?.value
                        // Settings set aside while a retired key could not be read are sound: they
                        // come back once it can, unless the user has set something since.
                        val back = if (found == null || found.untouched) store.bringBack(state.keys, current) else SealedRead.Absent
                        if (back is SealedRead.Stale) return@withLock
                        val original = (back as? SealedRead.Found)?.value
                        if (unreadable && original == null) _failures.trySend(Problem(Problem.Code.SETTINGS_UNREADABLE, "${file.name}.corrupt"))
                        val settings = if (original != null && found != null) original.withNotesOf(found) else original ?: found ?: AppSettings()
                        _settings.value = settings
                        _ready.value = true
                        if (original != null && settings != original) persist { it }
                    } else {
                        // Forgotten first: whoever sees ready drop must not find the old values.
                        _settings.value = AppSettings()
                        _ready.value = false
                    }
                }
            }
        }
        // Whenever the settings are ready and the vault holds a notice, not only after the read that
        // follows an unlock: a fingerprint opens a version 1 vault first and the password upgrades it later.
        scope.launch(Dispatchers.IO) {
            combine(_ready, vault.upgradeNotice) { ready, notice -> if (ready) notice else null }.collect { notice ->
                if (notice == null) return@collect
                mutex.withLock {
                    // The vault forgets its copy only once ours is sealed; a failed write leaves it for the
                    // next try, and none in memory: closed from there, it would come back from the vault's.
                    if (persistIfSealed { it.copy(upgradeNotice = notice) }) vault.upgradeNoticeTaken()
                }
            }
        }
        // The same for the damaged files the upgrade deleted, which the vault holds as they go, a
        // lock or a write that fails meanwhile notwithstanding.
        scope.launch(Dispatchers.IO) {
            combine(_ready, vault.upgradeDeletedPending) { ready, pending -> ready && pending > 0 }.collect { due ->
                if (!due) return@collect
                mutex.withLock {
                    // Read here, not as it was told: what an earlier copy took is no longer owed.
                    val pending = vault.upgradeDeletedPending.value
                    if (pending == 0) return@withLock
                    if (persistIfSealed { it.copy(upgradeDeletedFiles = it.upgradeDeletedFiles + pending) }) vault.upgradeDeletedTaken(pending)
                }
            }
        }
    }

    private suspend fun edit(transform: (AppSettings) -> AppSettings) {
        mutex.withLock { persist(transform) }
    }

    /** Applies [transform] and seals the result; true only if it reached storage. Holds [mutex]. */
    private suspend fun persist(transform: (AppSettings) -> AppSettings): Boolean = write(transform, keepUnsaved = true)

    /**
     * [persist], but the settings in memory take the change only once it is sealed: for what the
     * vault holds until it is sealed, the upgrade's notice and its count, which must not show for a
     * moment and go again, nor be sealed by a later edit on its own while the vault still holds
     * them, to be shown or counted twice.
     */
    private suspend fun persistIfSealed(transform: (AppSettings) -> AppSettings): Boolean = write(transform, keepUnsaved = false)

    private suspend fun write(transform: (AppSettings) -> AppSettings, keepUnsaved: Boolean): Boolean {
        // Edits only make sense on settings that came from the vault.
        if (!_ready.value) return false
        val next = transform(_settings.value)
        // An edit shows at once; what the vault holds until it is sealed shows only once it is.
        if (keepUnsaved) _settings.value = next
        try {
            val sealed = withContext(Dispatchers.IO) { vault.sealing { recipient -> store.write(recipient, next) } } != null
            if (!keepUnsaved) {
                // With no vault to seal to, nothing was sealed.
                if (!sealed) return false
                _settings.value = next
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Every screen edits the settings from a coroutine of its own with no handler: a full
            // disk must be told, not crash the app.
            _failures.trySend(Problem(Problem.Code.STORAGE_WRITE, e.message ?: e.javaClass.simpleName))
            return false
        }
    }

    suspend fun setSources(sources: List<BooruSource>) = edit { current ->
        // A removed source takes its tags with it.
        val ids = sources.mapTo(HashSet()) { it.id }
        current.copy(
            sources = sources,
            favouriteTags = current.favouriteTags.filterKeys { it in ids },
            tagUses = current.tagUses.filterKeys { it in ids },
        )
    }

    suspend fun toggleFavouriteTag(sourceId: String, tag: String) = edit { current ->
        val list = current.favouriteTags[sourceId].orEmpty()
        val next = if (tag in list) list - tag else list + tag
        current.copy(favouriteTags = current.favouriteTags + (sourceId to next))
    }

    /** Counts a search's tags for [sourceId]; only the most used are kept, the long tail is dropped. */
    suspend fun recordTagUses(sourceId: String, tags: Collection<String>) = edit { current ->
        if (tags.isEmpty()) return@edit current
        val counts = current.tagUses[sourceId].orEmpty().toMutableMap()
        tags.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        val kept = counts.entries.sortedByDescending { it.value }.take(MAX_TAG_USES).associate { it.key to it.value }
        current.copy(tagUses = current.tagUses + (sourceId to kept))
    }

    private companion object {
        const val MAX_TAG_USES = 100
    }

    suspend fun clearUpgradeNotice() = edit { it.copy(upgradeNotice = null) }
    suspend fun clearUpgradeDeletedFiles() = edit { it.copy(upgradeDeletedFiles = 0) }

    suspend fun selectSource(id: String) = edit { it.copy(selectedSourceId = id) }
    suspend fun setRatings(ratings: Set<Rating>) = edit { it.copy(allowedRatings = ratings) }
    suspend fun setBlacklist(text: String) = edit { it.copy(blacklist = text) }
    suspend fun setGridSize(size: GridSize) = edit { it.copy(gridSize = size) }
    suspend fun setViewerOriginal(value: Boolean) = edit { it.copy(viewerOriginal = value) }
    suspend fun setDownloadOriginal(value: Boolean) = edit { it.copy(downloadOriginal = value) }
    suspend fun setPageSize(value: Int) = edit { it.copy(pageSize = value) }
    suspend fun setBatchMax(value: Int) = edit { it.copy(batchMax = value) }
    suspend fun setAutoLock(seconds: Int) = edit { it.copy(autoLockSeconds = seconds) }
    suspend fun setSecureScreen(value: Boolean) = edit { it.copy(secureScreen = value) }
    suspend fun setDownloadWhileLocked(value: Boolean) = edit { it.copy(downloadWhileLocked = value) }
    suspend fun setHiddenBrowser(value: Boolean) = edit { it.copy(hiddenBrowser = value) }
    suspend fun setLinksOutsideTor(value: Boolean) = edit { it.copy(linksOutsideTor = value) }

    suspend fun saveCollection(collection: TagCollection) = edit { current ->
        val others = current.collections.filterNot { it.id == collection.id }
        val index = current.collections.indexOfFirst { it.id == collection.id }
        current.copy(collections = if (index < 0) others + collection else others.toMutableList().apply { add(index, collection) })
    }

    suspend fun deleteCollection(id: String) = edit { current -> current.copy(collections = current.collections.filterNot { it.id == id }) }

    suspend fun addToBlacklist(tag: String) = edit { current ->
        if (current.blacklist.lines().any { it.trim() == tag }) current
        else current.copy(blacklist = (current.blacklist.trimEnd() + "\n" + tag).trim())
    }

    /** Drops the rule that is [tag] alone, as [addToBlacklist] wrote it; a rule of several tags stays. */
    suspend fun removeFromBlacklist(tag: String) = edit { current ->
        current.copy(blacklist = current.blacklist.lines().filterNot { it.trim() == tag }.joinToString("\n").trim())
    }
}

package io.github.firebirks.booruvault.ui.vault

import java.util.UUID
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import io.github.firebirks.booruvault.vault.TagQuery
import io.github.firebirks.booruvault.vault.TagCollection
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.ui.common.UiText
import io.github.firebirks.booruvault.ui.common.resolve
import io.github.firebirks.booruvault.R
import android.net.Uri
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.firebirks.booruvault.AppContainer
import io.github.firebirks.booruvault.vault.EndedTransfer
import io.github.firebirks.booruvault.vault.ExportResult
import io.github.firebirks.booruvault.vault.FileExported
import io.github.firebirks.booruvault.vault.ImportResult
import io.github.firebirks.booruvault.vault.Transfer
import io.github.firebirks.booruvault.vault.TransferFailed
import io.github.firebirks.booruvault.vault.TransferOutcome
import io.github.firebirks.booruvault.vault.VaultItem
import io.github.firebirks.booruvault.vault.VaultState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class VaultViewModel(private val c: AppContainer) : ViewModel() {
    var query by mutableStateOf("")
    var newestFirst by mutableStateOf(true)

    /** The collection being looked at, or null for everything. */
    var collectionId by mutableStateOf<String?>(null)

    val collections: StateFlow<List<TagCollection>> = c.settings.settings.map { it.collections }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * What the grid shows: the collection looked at, filtered and in order. Null until the first
     * list is worked out, so a vault opening on many items does not say for a moment that
     * nothing matches.
     */
    val items: StateFlow<List<VaultItem>?> = combine(
        c.vaultStore.items,
        snapshotFlow { query },
        snapshotFlow { newestFirst },
        snapshotFlow { collectionId },
        collections,
    ) { items, query, newest, id, collections ->
        val collection = collections.firstOrNull { it.id == id }
        val inCollection = collection?.let { items.filter(TagQuery.matcher(it.query)) } ?: items
        val filtered = inCollection.filter(TagQuery.matcher(query, loose = true))
        if (newest) filtered else filtered.reversed()
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** How many items each collection holds right now. */
    val counts: StateFlow<Map<String, Int>> = combine(c.vaultStore.items, collections) { items, collections ->
        collections.associate { collection -> collection.id to items.count(TagQuery.matcher(collection.query)) }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection: StateFlow<Set<String>> = _selection.asStateFlow()

    // What a system picker was opened for. Kept here, not in the screen: the picker puts the app
    // in the background, and a screen recreated meanwhile would come back knowing nothing of it.

    /** Files picked for import, awaiting the question about their originals. */
    var pendingImport by mutableStateOf<List<Uri>>(emptyList())

    /** Items to export into the folder being picked. */
    var exportIds by mutableStateOf<Set<String>>(emptySet())

    /** The item to export into the file being picked. */
    var exportItem by mutableStateOf<VaultItem?>(null)

    private var pickerHold: (() -> Unit)? = null

    /** Keeps the vault open while a system picker is in front; [pickerClosed] ends that. */
    fun pickerOpened() {
        pickerHold?.invoke()
        pickerHold = c.autoLock.hold()
    }

    fun pickerClosed() {
        pickerHold?.invoke()
        pickerHold = null
    }

    val transfer: StateFlow<Transfer?> = c.transfers.running

    /** Imports and exports that are over: each stays until a screen has shown it, as [transferShown] tells. */
    val transfersEnded: StateFlow<List<EndedTransfer>> = c.transfers.ended

    fun transferShown(transfer: EndedTransfer) = c.transfers.shown(transfer)

    private val _messages = MutableSharedFlow<UiText>(extraBufferCapacity = 4)
    val messages: SharedFlow<UiText> = _messages

    private val _scrollTo = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** The id of the item the viewer was closed on; the grid brings it into view. */
    val scrollTo: SharedFlow<String> = _scrollTo

    fun requestScroll(id: String) {
        _scrollTo.tryEmit(id)
    }

    init {
        // Locking forgets the selection and the filter along with everything else. A password
        // change publishes a new unlocked state, which is no reason to drop them.
        viewModelScope.launch {
            c.vault.state.collect { state ->
                if (state is VaultState.Unlocked) return@collect
                _selection.value = emptySet()
                query = ""
                collectionId = null
                pendingImport = emptyList()
                exportIds = emptySet()
                exportItem = null
            }
        }
    }

    fun toggle(id: String) = _selection.update { if (id in it) it - id else it + id }
    fun startSelection(id: String) = _selection.update { it + id }
    fun selectAll() = _selection.update { items.value.orEmpty().mapTo(HashSet()) { it.id } }
    fun clearSelection() {
        _selection.value = emptySet()
    }

    fun delete(ids: Set<String>) {
        viewModelScope.launch {
            c.vaultStore.delete(ids)
            _selection.update { it - ids }
            _messages.tryEmit(if (ids.size == 1) UiText.Res(R.string.vault_deleted_one) else UiText.Plural(R.plurals.vault_deleted, ids.size))
        }
    }

    fun import(uris: List<Uri>, deleteOriginals: Boolean) {
        if (uris.isEmpty()) return
        c.transfers.start(importing = true, uris.size) { c.transfer.import(uris, deleteOriginals, it) }
    }

    fun exportToFolder(ids: Set<String>, tree: Uri) {
        val chosen = c.vaultStore.items.value.filter { it.id in ids }
        if (chosen.isEmpty()) return
        val export = c.transfers.start(importing = false, chosen.size) { c.transfer.exportToFolder(chosen, tree, it) }
        // A folder that could not be opened leaves the selection, to pick another one for.
        viewModelScope.launch { if (export.await() is ExportResult) clearSelection() }
    }

    fun exportOne(item: VaultItem, target: Uri) {
        c.transfers.start(importing = false, 1) {
            c.transfer.exportTo(item, target)
            FileExported
        }
    }

    fun lock() = c.vault.lock()

    fun saveCollection(existing: TagCollection?, name: String, query: String) {
        val collection = TagCollection(existing?.id ?: UUID.randomUUID().toString(), name, query, existing?.createdAt ?: System.currentTimeMillis())
        viewModelScope.launch {
            c.settings.saveCollection(collection)
            collectionId = collection.id
            _messages.tryEmit(UiText.Res(R.string.collection_saved, listOf(name)))
        }
    }

    fun deleteCollection(id: String) {
        if (collectionId == id) collectionId = null
        viewModelScope.launch { c.settings.deleteCollection(id) }
    }
}

/** What to say of an import or export that is over. */
internal fun TransferOutcome.text(): UiText = when (this) {
    // The counts, and for what failed the first file's name and reason: enough to know what to
    // do about it, without a list that would not fit a message.
    is ImportResult -> UiText.Join(
        listOfNotNull(
            UiText.Plural(R.plurals.vault_imported, imported),
            if (failed > 0) UiText.Plural(R.plurals.vault_import_failed, failed) else null,
            firstFailure?.let { UiText.Res(R.string.vault_import_failure_detail, listOf(it.name, UiText.Of(it.problem))) },
            if (leftOut > 0) UiText.Plural(R.plurals.vault_import_left_out, leftOut) else null,
            if (originalsNotDeleted > 0) UiText.Plural(R.plurals.vault_originals_kept, originalsNotDeleted) else null,
        ),
    )
    is ExportResult -> {
        val folder = folderName ?: UiText.Res(R.string.vault_export_folder_fallback)
        if (failed == 0) {
            UiText.Plural(R.plurals.vault_exported_to, done, listOf(done, folder))
        } else {
            UiText.Plural(R.plurals.vault_export_partial, total, listOf(done, total, folder, UiText.Of(firstProblem ?: Problem(Problem.Code.UNKNOWN))))
        }
    }
    FileExported -> UiText.Res(R.string.vault_exported_one)
    is TransferFailed -> if (importing) UiText.Of(problem) else UiText.Res(R.string.vault_export_failed, listOf(UiText.Of(problem)))
}

/**
 * Shows in [snackbar] the imports and exports that ended, one at a time. Forgotten once shown, not
 * before: a screen left meanwhile leaves it for the next one that listens.
 */
@Composable
internal fun ShowTransfersEnded(vm: VaultViewModel, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    LaunchedEffect(vm) {
        vm.transfersEnded.collect { list ->
            val next = list.firstOrNull() ?: return@collect
            snackbar.showSnackbar(next.outcome.text().resolve(context))
            vm.transferShown(next)
        }
    }
}

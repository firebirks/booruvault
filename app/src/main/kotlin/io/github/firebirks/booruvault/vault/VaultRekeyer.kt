package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.download.QueuePreviews
import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.FileLocks
import io.github.firebirks.booruvault.vault.crypto.HybridKeys
import io.github.firebirks.booruvault.vault.crypto.HybridRecipient
import io.github.firebirks.booruvault.vault.crypto.SealedFile
import io.github.firebirks.booruvault.vault.crypto.SealedFormat
import io.github.firebirks.booruvault.vault.crypto.SealedFormatException
import io.github.firebirks.booruvault.vault.crypto.SealedOutputStream
import io.github.firebirks.booruvault.vault.crypto.SyncedFileOutputStream
import io.github.firebirks.booruvault.vault.crypto.VaultKeys
import io.github.firebirks.booruvault.vault.crypto.isSealedFormatFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** What a run of [VaultRekeyer] is for. */
enum class RekeyKind {
    /** Re-sealing to the pair a password change made. */
    PASSWORD,

    /** Re-sealing to the hybrid pair the upgrade made, while a P-256 pair is retired. */
    UPGRADE,

    /** Bringing the files to the version the current key writes. */
    FORMAT,
}

/** How far a run of the re-sealing has come, in files, and what it is for. */
data class RekeyProgress(val done: Int, val total: Int, val kind: RekeyKind)

/** The steps at the end of a re-keying that a crash may come between; see [VaultRekeyer]. */
internal enum class EndStep { DAMAGED_DELETED, PAIRS_DROPPED }

/**
 * Re-seals the vault's files to its current key pair whenever it is unlocked and its header lists
 * a retired pair: after a password change ([RekeyKind.PASSWORD]), or after the upgrade of a P-256
 * vault to hybrid keys ([RekeyKind.UPGRADE]), which retires its P-256 pairs; a password change
 * during the upgrade keeps them retired, and the run an upgrade. Whether a run is due, and its
 * kind, are the header's to say ([VaultManager.rekeyPending], [VaultManager.upgradeResealing]),
 * not the pairs the unlock recovered: a pair the header lists that could not be read for a reason
 * that may pass is missing, not gone ([VaultState.Unlocked.missingRetired]), and one proven
 * damaged is still listed until the end drops it. Locking stops a run, and so does any change of the
 * vault's keys; the next unlock, or the new keys, start a run anew, so a crash or an auto-lock
 * midway costs nothing. A P-256 pair with retired ones is a password change 0.7.x left
 * unfinished. While the header is still version 1, which a fingerprint opens without upgrading
 * it, nothing is done under that pair, and the upgrade the password brings re-seals what it left.
 *
 * A run looks over every sealed file of the vault, pass after pass. Each file keeps a streak: how
 * many tries in a row came to the same outcome, the file unchanged; any other outcome, or a
 * change to the file, starts it again. What a try found with keys the vault no longer holds,
 * replaced or locked away meanwhile, is not counted: the run ends there. A streak lasts as long
 * as its run, and a run as long as the keys it began with, so no change of keys carries one on.
 * - A file that opens but cannot be written anew, on a full disk for one, or that cannot be read
 *   for a reason that may pass, is never given up: dropping the retired pairs would leave it
 *   sealed to a key the vault no longer has, though it may be sound. Once one has failed
 *   [GIVE_UP_AFTER] times in a row, the run stops at the end of that pass, dropping nothing, and
 *   the next unlock tries again: going on would open every file of the vault at every pass, for
 *   as long as the storage stays full. [held] counts the files whose last try came to one of
 *   these two.
 * - A folder of the vault that cannot be listed may hold files sealed to a retired pair: no pass
 *   is clean without it, and it counts in [held] as one more while it cannot. After
 *   [GIVE_UP_AFTER] listings in a row that fail, the run stops as for an unreadable file.
 * - A file that fails the format's own checks ([SealedFormatException]), whose tag does not
 *   match, or that ends before its own accounting says, fails the same way at every try with the
 *   same keys: after [GIVE_UP_AFTER] tries in a row it is given up, and no longer holds the run
 *   back. Any other failure, a failed read or a provider short of an algorithm, is one that may
 *   pass, above. In an upgrade, a file given up whose header reads as a version 1 or 2 one with a
 *   P-256 key is damaged: no P-256 pair the vault holds reads it. One given up in version 3, or in
 *   its shape whatever its version byte says, one whose header does not read as the format's or
 *   could not be read now, or that does not begin as a sealed file, is never deleted. After a
 *   password change, one set aside as `.corrupt` is deleted, if unchanged since it was judged and
 *   no retired pair is missing: an old copy of the header could still read some of it.
 * - While a retired pair the header lists is missing, could not be read for a reason that may
 *   pass, the run re-seals what the pairs at hand read. Once settled it stops there, deleting
 *   nothing and dropping nothing, and the next unlock tries again: what the missing pair sealed
 *   may be sound. A retired entry proven damaged is not missing: the files only it read fail
 *   under every pair at hand, are given up like any damaged file, and the end goes on.
 *
 * Once two full passes in a row, each begun with no write in flight, find every file current or
 * given up, and no write is in flight still, the run ends, in this order:
 * 1. In an upgrade, each damaged file goes under its file lock, if it is unchanged since it was
 *    last judged, and the vault ([VaultManager.addUpgradeDeleted]) and [onDamagedDeleted] are
 *    told how many went. A damaged meta file is not simply deleted: the [store] writes it anew
 *    from the item its list holds, or from its media if that reads, and deletes it only when its
 *    item is known nowhere and its media is gone or fails the format's own checks
 *    ([VaultStore.repairMeta]); without a store it is left as it is. Only files gone are counted,
 *    whatever stops the step. One that changed, or a meta file whose media failed to read in a
 *    way that may pass, is judged anew, and the run goes on; so it does for a meta file whose new
 *    copy could not be written (no room, for one), until that has failed [GIVE_UP_AFTER] times:
 *    then the run stops as for any file that cannot be written, with this one counted in [held].
 *    Neither the pairs nor the format marker go past any of them.
 * 2. The retired pairs are dropped from the header.
 * 3. The format pass, below, which the vault's state without them begins.
 * A crash between two steps resumes on its own: before step 2 the header still lists the retired
 * pairs, and the next unlock runs the re-keying again, which finds the same damaged files, or
 * none; after it, the format marker is missing.
 *
 * Neither [onDamagedDeleted] nor the vault failing to drop the pairs ends the app: an exception
 * from either is caught, a [CancellationException] aside. One from [onDamagedDeleted] loses
 * nothing: the files stay deleted, the vault holds the count until the settings do, and the end
 * goes on. One from dropping the pairs ends the run unsettled, the pairs still listed, and the
 * next unlock runs it anew.
 *
 * The format pass ([RekeyKind.FORMAT]) runs at an unlock whose header lists no retired pair,
 * until a marker says every file is in the version the current key writes: 3 for a hybrid key,
 * 2 for a P-256 one. Under a P-256 key, the files in an older version are re-sealed in one pass;
 * one that fails its own check is left as it is, and one that cannot be read or written now
 * waits for the next unlock, the marker unwritten. Under a hybrid key, a file whose header reads
 * as a version 1 or 2 one with a P-256 key is sealed to a key the vault no longer has: it goes as
 * the damaged files of an upgrade do, a meta file through the store, if unchanged since its
 * version was read, and is counted with them. One in the shape of version 3, whatever its version
 * byte says, or whose header does not read as the format's, is left as it is. The marker is
 * written only once none is left, and never while a file's version or header could not be read:
 * a failed read says nothing of the file. Once it is, the files are not looked over again:
 * nothing writes an older version.
 */
class VaultRekeyer internal constructor(
    private val root: File,
    private val vault: VaultManager,
    scope: CoroutineScope,
    /** Told how many damaged files were just deleted, once they are gone, even as the vault locks. */
    private val onDamagedDeleted: suspend (Int) -> Unit = {},
    /** Opens a sealed file for a try; tests make it fail. */
    internal val openSealed: (File, VaultKeys) -> SealedFile = { f, k -> SealedFile(f, k) },
    /** Called once each step of the end is done; tests stop there, as a crash would. */
    internal val afterEndStep: suspend (EndStep) -> Unit = {},
    /** Lists a folder of the vault, null when it cannot; tests make it fail. */
    internal val listFolder: (File) -> Array<File>? = { it.listFiles() },
    /** The vault's store, which puts back damaged meta files; without it they are never deleted. */
    private val store: VaultStore? = null,
    /** Reads a file's version, as [SealedFormat.readVersion] does; tests make it fail. */
    internal val readVersion: (File) -> Byte? = SealedFormat::readVersion,
) {
    private val _progress = MutableStateFlow<RekeyProgress?>(null)

    /** Non-null while re-sealing is under way. */
    val progress: StateFlow<RekeyProgress?> = _progress.asStateFlow()

    private val _held = MutableStateFlow(0)

    /**
     * Files that held the last run back (UNREADABLE or NOT_WRITTEN, or a damaged meta file that
     * could not be written anew), and one more while a folder of the vault could not be listed;
     * stays after the run stops, reset when a run starts.
     */
    val held: StateFlow<Int> = _held.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            // Every change of the vault's keys, a lock among them, stops the run under way; the
            // one begun for the new state starts afresh.
            vault.state.collectLatest { state ->
                try {
                    if (state is VaultState.Unlocked) {
                        val keys = state.keys
                        when {
                            // The header's word, published before the state: a retired pair it lists
                            // that did not open is still listed, and a format pass must not run then.
                            !vault.rekeyPending.value -> formatPass(keys)
                            keys is HybridKeys -> rekey(keys, state.missingRetired)
                            // A password change 0.7.x left unfinished, opened by fingerprint: the
                            // upgrade the password brings re-seals what it left. See the class.
                            else -> Unit
                        }
                    }
                } finally {
                    _progress.value = null
                }
            }
        }
    }

    /**
     * [CORRUPT]: the file fails its own authentication or structure, or ends before its own
     * accounting says, which no later try will mend; [UNREADABLE]: a read failed, which may pass.
     */
    private enum class Outcome { RESEALED, CURRENT, UNREADABLE, CORRUPT, NOT_WRITTEN }

    private class Unreadable(cause: Exception) : Exception(cause) {
        val outcome: Outcome get() = if (cause.isCorruption()) Outcome.CORRUPT else Outcome.UNREADABLE
    }

    /** [count] tries in a row on a file came to [outcome], the file unchanged; the last found it as [snapshot]. */
    private class Streak(val outcome: Outcome, val count: Int, val snapshot: FileSnapshot) {
        /** Holds the run back, and is never given up. */
        val holds: Boolean get() = outcome == Outcome.UNREADABLE || outcome == Outcome.NOT_WRITTEN

        val givenUp: Boolean get() = outcome == Outcome.CORRUPT && count >= GIVE_UP_AFTER
    }

    /**
     * The streak of each file a run has tried and not seen through, and how its listings of the
     * vault's folders went, with [held] kept in step.
     */
    private inner class Streaks {
        private val byFile = HashMap<File, Streak>()

        /** How many times each damaged meta file, given up and unchanged since, could not be written anew. */
        private val notRepaired = HashMap<File, Int>()

        /** How many streaks hold the run back. */
        private var holding = 0

        /** Listings in a row that met a folder of the vault that could not be listed. */
        private var unlisted = 0

        init {
            publish()
        }

        fun record(file: File, outcome: Outcome, snapshot: FileSnapshot): Streak {
            val last = byFile[file]
            val count = if (last != null && last.outcome == outcome && last.snapshot == snapshot) last.count + 1 else 1
            val streak = Streak(outcome, count, snapshot)
            // A file seen through needs no streak: the next outcome starts one afresh either way.
            put(file, streak.takeUnless { outcome == Outcome.RESEALED || outcome == Outcome.CURRENT })
            // Changed since it was given up, or read after all: its repairs are counted afresh.
            if (!streak.givenUp && notRepaired.remove(file) != null) publish()
            return streak
        }

        fun remove(file: File) {
            notRepaired.remove(file)
            put(file, null)
        }

        /** [file], a damaged meta file, could not be written anew: it stays given up, to be tried again. */
        fun notRepaired(file: File) {
            notRepaired.merge(file, 1, Int::plus)
            publish()
        }

        /** Forgets the files that are gone. */
        fun keepOnly(files: List<File>) {
            val there = files.toHashSet()
            byFile.keys.retainAll(there)
            notRepaired.keys.retainAll(there)
            holding = byFile.values.count { it.holds }
            publish()
        }

        /** Whether the vault's folders could all be listed; while one could not, it counts in [held] as one more. */
        fun listed(all: Boolean) {
            unlisted = if (all) 0 else unlisted + 1
            publish()
        }

        /** Some file has failed to be read or written [GIVE_UP_AFTER] times in a row, or the vault's folders to be listed. */
        val stuck: Boolean
            get() = unlisted >= GIVE_UP_AFTER ||
                byFile.values.any { it.holds && it.count >= GIVE_UP_AFTER } ||
                notRepaired.values.any { it >= GIVE_UP_AFTER }

        fun givenUp(): List<Pair<File, Streak>> = byFile.filterValues { it.givenUp }.toList()

        private fun put(file: File, streak: Streak?) {
            val last = if (streak == null) byFile.remove(file) else byFile.put(file, streak)
            holding += (if (streak?.holds == true) 1 else 0) - (if (last?.holds == true) 1 else 0)
            publish()
        }

        private fun publish() {
            _held.value = holding + notRepaired.size + (if (unlisted > 0) 1 else 0)
        }
    }

    /**
     * Tries [file] with [keys], and records what came of it. Null, with nothing recorded, once the
     * vault's keys are not [keys]: replaced or locked away meanwhile, perhaps destroyed under the
     * try, they say nothing of the file.
     */
    private suspend fun judge(file: File, keys: VaultKeys, streaks: Streaks): Streak? {
        // Taken before the file is opened: a file replaced between the two would pass as unchanged.
        val snapshot = FileSnapshot.of(file)
        val outcome = reseal(file, keys, snapshot)
        currentCoroutineContext().ensureActive()
        if (vault.keys !== keys) return null
        return streaks.record(file, outcome, snapshot)
    }

    /**
     * Re-seals everything to the pair of [keys], then drops the retired ones; with [missing]
     * retired pairs the header lists not among [keys], re-seals what it can and stops there. See
     * the class.
     */
    private suspend fun rekey(keys: HybridKeys, missing: Int) {
        // Only the upgrade retires a P-256 pair; a password change during it keeps it retired. The
        // header says so even of a P-256 pair that did not open.
        val kind = if (vault.upgradeResealing.value) RekeyKind.UPGRADE else RekeyKind.PASSWORD
        val started = System.currentTimeMillis()
        root.walkTopDown().filter { it.isFile && it.name.endsWith(SUFFIX) }.forEach { it.delete() }
        val streaks = Streaks()
        var cleanPasses = 0
        while (true) {
            // A write begun under the old pair can land after the listing, unseen by this pass.
            val writesBefore = vault.writesInFlight
            val files = candidates()
            streaks.listed(files != null)
            if (files == null) {
                // What a folder that could not be listed holds may be sealed to a retired pair: no
                // pass is clean without it.
                if (streaks.stuck) return
                cleanPasses = 0
                delay(1000)
                continue
            }
            streaks.keepOnly(files)
            var resealed = 0
            var failed = 0
            _progress.value = RekeyProgress(0, files.size, kind)
            for ((done, file) in files.withIndex()) {
                currentCoroutineContext().ensureActive()
                val streak = judge(file, keys, streaks) ?: return
                when (streak.outcome) {
                    Outcome.RESEALED -> resealed++
                    Outcome.CURRENT -> Unit
                    Outcome.UNREADABLE, Outcome.NOT_WRITTEN -> failed++
                    // Under retired keys a file may be one more try away from the right key; past
                    // that, it fails the same way at every try, and must not hold the run back.
                    Outcome.CORRUPT -> when {
                        !streak.givenUp -> failed++
                        // Set aside as unreadable, and no key here opens it either: what the app gave
                        // up on, and an old copy of the header could still read some of. Gone with the
                        // old pair, as the rest of what that pair sealed is re-sealed; never while a
                        // pair the header lists is missing, which may be the one that reads it.
                        kind == RekeyKind.PASSWORD && missing == 0 && file.name.endsWith(CORRUPT) ->
                            if (deleteIfUnchanged(file, streak.snapshot)) streaks.remove(file)
                    }
                }
                _progress.value = RekeyProgress(done + 1, files.size, kind)
            }
            // A file not read, or not written, in as many tries: the next unlock tries again, the retired pairs kept.
            if (streaks.stuck) return
            cleanPasses = if (resealed == 0 && failed == 0 && writesBefore == 0) cleanPasses + 1 else 0
            // A write that read the old recipient just before the header changed may still land.
            val settled = cleanPasses >= 2 && vault.writesInFlight == 0 && System.currentTimeMillis() - started >= GRACE_MS
            if (settled) {
                // Judged with these keys alone: keys replaced meanwhile decide nothing.
                if (vault.keys !== keys) return
                // A pair the header lists could not be read for now: what it sealed may be sound.
                // Nothing is deleted and nothing dropped; the next unlock tries again.
                if (missing > 0) return
                if (finish(keys, kind, streaks) || streaks.stuck) return
                cleanPasses = 0
            }
            delay(if (resealed == 0) 1000 else 50)
        }
    }

    /**
     * Ends a settled re-keying, in order: in an upgrade the damaged files go, then the retired
     * pairs. False, with nothing dropped, when a damaged file changed since it was judged, or a
     * meta file could not be written anew: it is judged again, and the run goes on.
     */
    private suspend fun finish(keys: HybridKeys, kind: RekeyKind, streaks: Streaks): Boolean {
        if (kind == RekeyKind.UPGRADE) {
            // Given up, its header that of a version 1 or 2 file sealed for a P-256 pair: no P-256 pair
            // the vault holds reads it. Anything else is not the upgrade's to delete; see the class.
            val damaged = streaks.givenUp().filter { (file, _) -> sealedForP256(file) == true }
            // Deleted and counted as one: a lock in between would lose the count of files already gone.
            val waits = withContext(NonCancellable) {
                var deleted = 0
                var waits = false
                try {
                    for ((file, streak) in damaged) {
                        val disposal = dispose(file, streak.snapshot, keys)
                        when (disposal) {
                            Disposal.DELETED -> deleted++
                            Disposal.REPLACED, Disposal.LEFT -> Unit
                            // The end waits: the file is judged anew, and the run goes on.
                            Disposal.CHANGED, Disposal.NOT_WRITTEN -> waits = true
                        }
                        if (disposal == Disposal.NOT_WRITTEN) streaks.notRepaired(file) else streaks.remove(file)
                    }
                } finally {
                    // Whatever stopped the loop, the files already gone are counted.
                    reportDeleted(deleted)
                }
                waits
            }
            if (waits) return false
        }
        afterEndStep(EndStep.DAMAGED_DELETED)
        currentCoroutineContext().ensureActive()
        // Dropped, and the step told of, even as the vault locks: the header is written whole either way.
        withContext(NonCancellable) {
            try {
                vault.retireFinished(keys.recipient)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The run ends unsettled: the next unlock begins anew from what the header lists.
                return@withContext
            }
            afterEndStep(EndStep.PAIRS_DROPPED)
        }
        // The vault's state changed with the pairs dropped, and the run begun for it does the format pass.
        return true
    }

    /** What became of a file the end of a run, or the format pass, was to delete. */
    private enum class Disposal {
        DELETED,

        /** A meta file written anew from what the vault still knows of its item. */
        REPLACED,

        /** A meta file left as it is, for want of a store to put it back. */
        LEFT,

        /**
         * Left as it is, to be judged anew: changed since it was judged, the vault's keys changed
         * meanwhile, or a meta file the store could not tell the fate of for now.
         */
        CHANGED,

        /** A meta file left as it is: the store could not write its new copy, for want of room for one. */
        NOT_WRITTEN,
    }

    /**
     * Deletes [file], given up as [snapshot] found it, if it is unchanged since. A meta file goes
     * through the [store] instead, which writes it anew while the vault still knows its item.
     * Throws nothing but a [CancellationException]: whatever else goes wrong leaves the file as it is.
     */
    private suspend fun dispose(file: File, snapshot: FileSnapshot, keys: VaultKeys): Disposal = try {
        if (file.parentFile?.name != "meta") {
            if (deleteIfUnchanged(file, snapshot)) Disposal.DELETED else Disposal.CHANGED
        } else {
            when (store?.repairMeta(file, snapshot, keys)) {
                null -> Disposal.LEFT
                MetaRepair.REBUILT -> Disposal.REPLACED
                MetaRepair.DELETED -> Disposal.DELETED
                MetaRepair.CHANGED -> Disposal.CHANGED
                MetaRepair.NOT_WRITTEN -> Disposal.NOT_WRITTEN
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Disposal.CHANGED
    }

    /** Whether [file] is sealed for a P-256 pair, as its header shows; null when that could not be read now. */
    private fun sealedForP256(file: File): Boolean? = try {
        SealedFormat.isP256Sealed(file)
    } catch (e: Exception) {
        null
    }

    /**
     * Tells the vault, which keeps the count until the sealed settings hold it, and
     * [onDamagedDeleted] that [count] damaged files are gone, if any. A report that fails loses
     * nothing: the vault has the count, and what was to follow goes on.
     */
    private suspend fun reportDeleted(count: Int) {
        if (count == 0) return
        vault.addUpgradeDeleted(count)
        try {
            onDamagedDeleted(count)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing to undo, and nothing the run waits on.
        }
    }

    /**
     * Brings the files to the version written for [keys]' recipient; called while the header lists
     * no retired pair. See the class.
     */
    private suspend fun formatPass(keys: VaultKeys) {
        val target = SealedFormat.versionFor(keys.recipient)
        val marker = File(root, "format-$target")
        if (marker.exists()) return
        val streaks = Streaks()
        val older = olderFormat(target)
        streaks.listed(older != null)
        if (older == null) return
        if (keys.recipient is HybridRecipient) {
            // With these keys, under a header that lists no retired pair: one it lists, even one
            // that did not open, may be what sealed these files.
            if (vault.keys !== keys || vault.rekeyPending.value) return
            // Deleted and counted as one, as the damaged files of an upgrade are.
            val left = withContext(NonCancellable) {
                var deleted = 0
                var left = older.unknown
                try {
                    for ((file, snapshot) in older.files) {
                        when (sealedForP256(file)) {
                            // Sealed to a P-256 pair the vault no longer has.
                            true -> when (dispose(file, snapshot, keys)) {
                                Disposal.DELETED -> deleted++
                                Disposal.REPLACED -> Unit
                                Disposal.LEFT, Disposal.CHANGED, Disposal.NOT_WRITTEN -> left++
                            }
                            // In the shape of version 3 whatever its version byte says, or a header the
                            // format does not read: no older version's file, and not the pass's to delete.
                            false -> Unit
                            // Its header could not be read now: nothing is known of it.
                            null -> left++
                        }
                    }
                } finally {
                    // Whatever stopped the loop, the files already gone are counted.
                    reportDeleted(deleted)
                }
                left
            }
            if (left == 0) markFormatCurrent(marker)
            return
        }
        var failed = older.unknown
        _progress.value = RekeyProgress(0, older.files.size, RekeyKind.FORMAT)
        for ((done, entry) in older.files.withIndex()) {
            currentCoroutineContext().ensureActive()
            val streak = judge(entry.first, keys, streaks) ?: return
            // Under one key, a file that fails its own check will fail it at every unlock: it must
            // not keep the pass from being counted as done.
            if (streak.holds) failed++
            _progress.value = RekeyProgress(done + 1, older.files.size, RekeyKind.FORMAT)
        }
        // Nothing hangs on an older format but its sizes: one pass, the rest at the next unlock.
        if (failed == 0) markFormatCurrent(marker)
    }

    /** Says every file is in the version the marker names; holds nothing, and is gone with the vault. */
    private fun markFormatCurrent(marker: File) {
        runCatching { marker.createNewFile() }
    }

    /** The sealed files in a version older than a target, and how many could not be read to tell. */
    private class Older(val files: List<Pair<File, FileSnapshot>>, val unknown: Int)

    /**
     * The sealed files still in a version older than [target], each as it was before its version
     * was read, and how many whose version could not be read: no marker must say the vault is
     * current while one may be older. Null when a folder could not be listed: then nothing is known.
     */
    private fun olderFormat(target: Byte): Older? {
        val files = candidates() ?: return null
        val older = ArrayList<Pair<File, FileSnapshot>>()
        var unknown = 0
        for (file in files) {
            // Taken first: a file put in place after its version was read is not taken for it.
            val snapshot = FileSnapshot.of(file)
            val version = try {
                readVersion(file)
            } catch (e: IOException) {
                // One deleted meanwhile is no longer the vault's; one that is there says nothing.
                if (file.isFile) unknown++
                continue
            }
            if (version != null && version >= SealedFormat.OLDEST_VERSION && version < target) older += file to snapshot
        }
        return Older(older, unknown)
    }

    /**
     * Every sealed file of the vault, finished writes only; null when a folder that is there could
     * not be listed: what it holds is not known.
     */
    private fun candidates(): List<File>? {
        val items = ArrayList<File>()
        // The previews of the downloads listed are a cache, but one sealed like the rest.
        for (dir in listOf("media", "thumbs", "meta", QueuePreviews.DIR)) {
            items += listed(File(root, dir))
                ?.filter { f -> f.isFile && !f.name.endsWith(".part") && !f.name.endsWith(".tmp") && !f.name.endsWith(SUFFIX) }
                ?: return null
        }
        val blobs = listOf("index.bin", "config.bin", "cookies.bin", "downloads.bin").map { File(root, it) }.filter { it.isFile }
        // Set aside as unreadable, perhaps for want of a key the vault had then: the API keys of a
        // config.bin.corrupt among them. Left out, an old copy of the header would still read them.
        val setAside = listed(root)?.filter { f -> f.isFile && f.name.endsWith(CORRUPT) } ?: return null
        return items + blobs + setAside
    }

    /** What [folder] holds: nothing when there is no such folder, null when there is and it could not be listed. */
    private fun listed(folder: File): List<File>? = listFolder(folder)?.toList() ?: if (folder.isDirectory) null else emptyList()

    /**
     * Re-seals [file], as [snapshot] found it before it was opened, if a retired pair sealed it, or
     * an older format did; tells a current file from one that would not open. The copy is synced to
     * storage before it replaces the file, as the vault's other writes are, so a power cut right
     * after leaves the old file rather than an empty new one; and it stops where it is when the
     * vault locks, the copy deleted.
     */
    private suspend fun reseal(file: File, keys: VaultKeys, snapshot: FileSnapshot): Outcome {
        val target = SealedFormat.versionFor(keys.recipient)
        val sealed = try {
            openSealed(file, keys)
        } catch (e: Exception) {
            return when {
                e.isCorruption() -> Outcome.CORRUPT
                file.isFile -> Outcome.UNREADABLE
                else -> Outcome.CURRENT
            }
        }
        sealed.use { source ->
            if (source.sealedTo.encoded.contentEquals(keys.recipient.encoded) && source.version == target) return Outcome.CURRENT
            // Without room for the copy, the write would fill the storage to the last byte, at every
            // unlock. A small file asks little room: a re-keying must get through them on a full phone.
            val media = file.parentFile?.name == "media"
            val room = file.parentFile?.usableSpace ?: 0L
            if (room < snapshot.length + SealedFormat.MAX_PADDING + (if (media) SPACE_MARGIN else SMALL_SPACE_MARGIN)) return Outcome.NOT_WRITTEN
            // Proven before the copy: the last chunk, which a file cut short at a power cut lacks,
            // and which the copy of a large one would otherwise reach only after decrypting and
            // writing all the rest, at every unlock; for an empty payload, its one chunk.
            try {
                if (source.size == 0L) source.readAll() else source.read(source.size - 1, ByteArray(1), 0, 1)
            } catch (e: Exception) {
                return Unreadable(e).outcome
            }
            val tmp = File(file.path + SUFFIX)
            // Padded as the store would pad it: to the media quantum under media/, the small one elsewhere.
            val quantum = if (media) SealedFormat.MEDIA_QUANTUM else SealedFormat.SMALL_QUANTUM
            val raw = try {
                SyncedFileOutputStream(tmp)
            } catch (e: Exception) {
                return Outcome.NOT_WRITTEN
            }
            val out = SealedOutputStream(raw.buffered(256 * 1024), keys.recipient, quantum = quantum)
            // A copy given up is dropped as it stands, with no final chunk and no sync, then deleted.
            fun drop() {
                raw.abandon()
                out.abandon()
                tmp.delete()
            }
            try {
                val buffer = ByteArray(256 * 1024)
                try {
                    val input = source.inputStream()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = try {
                            input.read(buffer)
                        } catch (e: Exception) {
                            throw Unreadable(e)
                        }
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                } finally {
                    buffer.fill(0)
                }
                out.close()
                // Closed before the move, as Windows will not replace a file that is open.
                source.close()
                // Rewritten meanwhile, under the current pair, or deleted: the copy is stale. Looked
                // at and moved under the lock the vault's saves and deletions take, so none can come
                // between the look and the move and be undone by the copy.
                val moved = synchronized(FileLocks.of(file)) { snapshot.matches(file) && tmp.moveOver(file) }
                if (!moved) {
                    tmp.delete()
                    return Outcome.NOT_WRITTEN
                }
                return Outcome.RESEALED
            } catch (e: CancellationException) {
                drop()
                throw e
            } catch (e: Unreadable) {
                drop()
                return e.outcome
            } catch (e: Exception) {
                drop()
                return Outcome.NOT_WRITTEN
            }
        }
    }

    private companion object {
        const val SUFFIX = ".rekey"
        const val CORRUPT = ".corrupt"
        const val GRACE_MS = 2000L
        const val GIVE_UP_AFTER = 5

        /** Storage left alone when a media copy is made: the vault's other writes, and the phone's, need some. */
        const val SPACE_MARGIN = 64L shl 20

        /** Storage left alone when a small file is copied: metadata, thumbnails and the blobs are a few KiB each. */
        const val SMALL_SPACE_MARGIN = 1L shl 20
    }
}

/**
 * A failure no later read of the same file will mend: the file fails the format's own checks, a
 * tag does not match, or it ends before its own accounting says; see [isSealedFormatFailure]. A
 * failed read is not one, nor a provider short of an algorithm. A file cut short stays as short
 * as it is: its length is part of what [FileSnapshot] compares, so a file that grows or is
 * replaced is judged anew.
 */
private fun Throwable?.isCorruption(): Boolean = this?.isSealedFormatFailure() == true

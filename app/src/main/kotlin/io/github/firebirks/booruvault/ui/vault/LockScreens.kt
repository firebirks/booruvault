package io.github.firebirks.booruvault.ui.vault

import kotlinx.coroutines.Dispatchers
import io.github.firebirks.booruvault.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.pluralStringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.firebirks.booruvault.ui.common.LocalContainer
import io.github.firebirks.booruvault.ui.common.PasswordField
import io.github.firebirks.booruvault.ui.common.rememberNotificationPermission
import io.github.firebirks.booruvault.util.formatBytes
import io.github.firebirks.booruvault.vault.BackupState
import io.github.firebirks.booruvault.vault.VaultBackup
import io.github.firebirks.booruvault.ui.common.findActivity
import io.github.firebirks.booruvault.ui.common.problemText
import io.github.firebirks.booruvault.ui.settings.DestroyVaultDialog
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.util.toProblem
import io.github.firebirks.booruvault.vault.BiometricKey
import io.github.firebirks.booruvault.vault.UpgradeResult
import io.github.firebirks.booruvault.vault.KdfMemoryException
import io.github.firebirks.booruvault.vault.VaultHeaderException
import io.github.firebirks.booruvault.vault.VaultManager
import io.github.firebirks.booruvault.vault.VaultState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.IOException

const val MIN_PASSWORD = 8

/**
 * Asks for a fingerprint and stores a biometric copy of the vault key. [scope] must outlive the
 * prompt: a screen that closes when the prompt opens would cancel the storing with it.
 */
fun enrollBiometric(activity: FragmentActivity, vault: VaultManager, scope: CoroutineScope, onResult: (String) -> Unit) {
    val cipher = try {
        BiometricKey.encryptCipher()
    } catch (e: Exception) {
        onResult(activity.getString(R.string.biometric_key_failed, e.message.orEmpty()))
        return
    }
    BiometricKey.authenticate(activity, activity.getString(R.string.biometric_enable_title), cipher) { authorized, error ->
        when {
            authorized != null -> scope.launch(Dispatchers.Main) {
                runCatching { vault.enableBiometric(authorized) }
                    .onSuccess { onResult(activity.getString(R.string.biometric_enabled)) }
                    .onFailure { onResult(activity.getString(R.string.biometric_enable_failed, it.message.orEmpty())) }
            }
            error != null -> onResult(error)
        }
    }
}

@Composable
private fun LockLayout(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) { content() }
        }
    }
}

@Composable
fun UnlockScreen(title: String, subtitle: String) {
    val container = LocalContainer.current
    val vault = container.vault
    val context = LocalContext.current
    val activity = context.findActivity() as? FragmentActivity
    val scope = rememberCoroutineScope()
    // Deliberately not saveable: a password has no business in the saved-state bundle.
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var prompted by rememberSaveable { mutableStateOf(false) }
    val needsUpgrade by vault.needsUpgrade.collectAsStateWithLifecycle()
    val wrongPassword = stringResource(R.string.password_wrong)
    val headerMismatch = stringResource(R.string.vault_header_mismatch)
    val noMemory = stringResource(R.string.upgrade_no_memory)
    val biometricChanged = stringResource(R.string.biometric_changed)
    val unlockFailed = stringResource(R.string.unlock_failed)
    val promptTitle = stringResource(R.string.biometric_unlock_title)
    val canBiometric = activity != null && vault.biometricEnabled && BiometricKey.isAvailable(context)

    fun unlockWithPassword() {
        if (password.isEmpty() || working) return
        working = true
        error = null
        scope.launch {
            val ok = try {
                vault.unlock(password.toCharArray())
            } catch (_: VaultHeaderException) {
                working = false
                error = headerMismatch
                return@launch
            } catch (_: KdfMemoryException) {
                // The key could not be derived for want of memory: said, not thrown. Only a version 1
                // vault has an update to finish; any other unlock just failed.
                working = false
                error = if (vault.needsUpgrade.value) noMemory else unlockFailed
                return@launch
            }
            working = false
            if (ok) password = "" else error = wrongPassword
        }
    }

    fun unlockWithBiometric() {
        val iv = vault.biometricIv ?: return
        val cipher = BiometricKey.decryptCipher(iv)
        if (cipher == null || activity == null) {
            // A header that cannot be written keeps the stale wrap, which no longer decrypts anyway.
            scope.launch {
                try {
                    vault.disableBiometric()
                } catch (_: IOException) {
                }
            }
            error = biometricChanged
            return
        }
        BiometricKey.authenticate(activity, promptTitle, cipher) { authorized, message ->
            if (authorized != null) {
                working = true
                scope.launch {
                    try {
                        if (!vault.unlockWithBiometric(authorized)) error = unlockFailed
                    } catch (_: VaultHeaderException) {
                        error = headerMismatch
                    }
                    working = false
                }
            } else if (message != null) {
                error = message
            }
        }
    }

    LaunchedEffect(canBiometric) {
        if (canBiometric && !prompted) {
            prompted = true
            unlockWithBiometric()
        }
    }

    LockLayout {
        Icon(Icons.Outlined.Lock, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (needsUpgrade) {
            Text(
                stringResource(R.string.upgrade_lock_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        PasswordField(
            value = password,
            onValueChange = {
                password = it
                error = null
            },
            label = stringResource(R.string.password),
            imeAction = ImeAction.Go,
            onDone = ::unlockWithPassword,
            isError = error != null,
            enabled = !working,
            modifier = Modifier.fillMaxWidth(),
        )
        // Under the field rather than in it: a text that appears inside a live region that is
        // always there is announced; the field's own supporting text, merged into it, is not.
        Box(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive }, contentAlignment = Alignment.Center) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
        }
        // The button's text is what a screen reader has of it: the seconds the key takes are said as they begin.
        Button(
            onClick = ::unlockWithPassword, enabled = password.isNotEmpty() && !working,
            modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            if (working) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(10.dp))
                Text(stringResource(R.string.unlock_deriving))
            } else {
                Text(stringResource(R.string.unlock_action))
            }
        }
        if (canBiometric) {
            OutlinedButton(onClick = ::unlockWithBiometric, enabled = !working, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Fingerprint, null)
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.unlock_fingerprint))
            }
        }
    }
}

/**
 * Asked after a fingerprint opened a vault that still has its version 1 keys: the new keys must
 * be locked with the password, which a fingerprint cannot give. Leaving it is allowed; the
 * question comes back at the next unlock.
 */
@Composable
fun UpgradePasswordDialog(onDismiss: () -> Unit) {
    val vault = LocalContainer.current.vault
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val wrongPassword = stringResource(R.string.password_wrong)
    val failed = stringResource(R.string.upgrade_failed)
    val headerMismatch = stringResource(R.string.vault_header_mismatch)
    val noMemory = stringResource(R.string.upgrade_no_memory)
    // After an upgrade that was refused or not saved the fingerprint wording is stale: say what happened.
    val writeFailed by vault.upgradeWriteFailed.collectAsStateWithLifecycle()

    fun submit() {
        if (password.isEmpty() || working) return
        working = true
        error = null
        scope.launch {
            // The upgrade wipes the array it is given; the field's text is cleared once it has worked.
            val result = try {
                vault.upgrade(password.toCharArray())
            } catch (_: VaultHeaderException) {
                working = false
                error = headerMismatch
                return@launch
            } catch (_: KdfMemoryException) {
                // The key could not be derived for want of memory: said, not thrown.
                working = false
                error = noMemory
                return@launch
            }
            working = false
            when (result) {
                UpgradeResult.WRONG_PASSWORD -> error = wrongPassword
                UpgradeResult.FAILED -> error = failed
                UpgradeResult.UPGRADED, UpgradeResult.NOT_NEEDED -> {
                    password = ""
                    onDismiss()
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        icon = { Icon(Icons.Outlined.Shield, null) },
        title = { Text(stringResource(R.string.upgrade_password_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Said once: by the field after a try in this dialog, here when it was the unlock's.
                Text(stringResource(if (writeFailed && error != failed) R.string.upgrade_failed else R.string.upgrade_password_text))
                PasswordField(
                    value = password,
                    onValueChange = {
                        password = it
                        error = null
                    },
                    label = stringResource(R.string.password),
                    imeAction = ImeAction.Go,
                    onDone = ::submit,
                    isError = error != null,
                    supportingText = error,
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = password.isNotEmpty() && !working, onClick = ::submit) {
                if (working) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.upgrade_password_action))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.action_not_now)) } },
    )
}

@Composable
fun VaultSetupScreen(onCreated: () -> Unit) {
    val vault = LocalContainer.current.vault
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var understood by rememberSaveable { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val tooShort = password.isNotEmpty() && password.length < MIN_PASSWORD
    val mismatch = confirm.isNotEmpty() && confirm != password
    val valid = password.length >= MIN_PASSWORD && password == confirm && understood
    // The other way to a vault: one brought back from a backup, which comes with its own password.
    val backups = LocalContainer.current.backups
    val backupState by backups.state.collectAsStateWithLifecycle()
    val restoring = (backupState as? BackupState.Running)?.takeIf { it.restoring }
    val restoreFailed = (backupState as? BackupState.Failed)?.takeIf { it.restoring }
    val askNotifications = rememberNotificationPermission()
    val restorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            error = null
            backups.restore(uri)
        }
    }
    val busy = working || restoring != null
    val noMemory = stringResource(R.string.upgrade_no_memory)

    fun create() {
        if (!valid || busy) return
        working = true
        error = null
        scope.launch {
            try {
                vault.create(password.toCharArray())
            } catch (e: CancellationException) {
                throw e
            } catch (_: KdfMemoryException) {
                // The key could not be derived for want of memory: said, not thrown.
                working = false
                error = noMemory
                return@launch
            } catch (e: Exception) {
                // The header could not be written: a full disk, most likely. Said here, not thrown.
                working = false
                error = context.problemText(e.storageProblem())
                return@launch
            }
            password = ""
            confirm = ""
            working = false
            onCreated()
        }
    }

    LockLayout {
        Icon(Icons.Outlined.Shield, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.headlineSmall)
        Text(
            stringResource(R.string.setup_text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        // The rule is under the field from the start, not sprung after the fact; Next moves on.
        PasswordField(
            value = password, onValueChange = { password = it }, label = stringResource(R.string.password),
            imeAction = ImeAction.Next, onDone = { focus.moveFocus(FocusDirection.Down) }, isError = tooShort,
            supportingText = pluralStringResource(R.plurals.password_too_short, MIN_PASSWORD, MIN_PASSWORD),
            enabled = !busy, modifier = Modifier.fillMaxWidth(),
        )
        PasswordField(
            value = confirm, onValueChange = { confirm = it }, label = stringResource(R.string.password_confirm),
            onDone = ::create, isError = mismatch,
            supportingText = if (mismatch) stringResource(R.string.password_mismatch) else null,
            enabled = !busy, modifier = Modifier.fillMaxWidth(),
        )
        // The whole row toggles, and reads as one checkbox with its text.
        Row(
            Modifier.fillMaxWidth().toggleable(value = understood, enabled = !busy, role = Role.Checkbox, onValueChange = { understood = it }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = understood, onCheckedChange = null, enabled = !busy)
            Text(
                stringResource(R.string.setup_understood),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Button(onClick = ::create, enabled = valid && !busy, modifier = Modifier.fillMaxWidth()) {
            if (working) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(10.dp))
                Text(stringResource(R.string.setup_creating))
            } else {
                Text(stringResource(R.string.setup_create))
            }
        }
        // The live region sits on a box that is always there: a text that appears inside it is
        // announced, one that appears as a new node is not.
        Box(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive }, contentAlignment = Alignment.Center) {
            val shown = error ?: restoreFailed?.let { stringResource(R.string.restore_failed, context.problemText(it.problem)) }
            shown?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center) }
        }
        if (restoring != null) {
            // A backup is read whole before it becomes the vault: how far, and a way to stop.
            Column(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (restoring.total > 0) {
                    Text(
                        stringResource(R.string.restore_progress, formatBytes(context, restoring.done), formatBytes(context, restoring.total)),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    LinearProgressIndicator(progress = { (restoring.done.toFloat() / restoring.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            TextButton(onClick = backups::cancel) { Text(stringResource(R.string.action_cancel)) }
        } else {
            TextButton(
                onClick = {
                    askNotifications()
                    restorePicker.launch(arrayOf(VaultBackup.MIME, "application/x-zip-compressed", "application/octet-stream"))
                },
                enabled = !working,
            ) { Text(stringResource(R.string.restore_action)) }
        }
    }
}

/**
 * Shown when a vault header is there but cannot be read: nothing behind it can be reached. The
 * header can be read again, for a storage that failed for a moment; otherwise the way on is to
 * delete the vault and start over, which asks to be confirmed in writing, as it does from the
 * settings.
 */
@Composable
fun VaultDamagedScreen() {
    val vault = LocalContainer.current.vault
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var stillUnread by remember { mutableStateOf(false) }
    LockLayout {
        Icon(Icons.Outlined.Warning, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.error)
        Text(stringResource(R.string.vault_damaged_title), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(
            stringResource(R.string.vault_damaged_text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        // A header that could not be read may read next time: a passing failure of the storage
        // is not a damaged vault, and deletion is not the only way on.
        Button(
            onClick = {
                scope.launch {
                    stillUnread = false
                    vault.reread()
                    stillUnread = vault.state.value == VaultState.Damaged
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.action_retry)) }
        // Said again when the retry found the header as it was, aloud too.
        Box(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, contentAlignment = Alignment.Center) {
            if (stillUnread) Text(stringResource(R.string.vault_damaged_title), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
        OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.settings_delete_vault), color = MaterialTheme.colorScheme.error)
        }
    }
    if (confirm) DestroyVaultDialog(onDismiss = { confirm = false })
}

/** What a write that failed stands for: the storage, when the system said so; whatever else it said otherwise. */
private fun Throwable.storageProblem(): Problem =
    if (this is IOException) Problem(Problem.Code.STORAGE_WRITE, message ?: javaClass.simpleName) else toProblem()

/**
 * The first start's last question, asked once the vault exists and before anything goes out: Tor
 * through Orbot, or a direct connection. Both answers look alike and neither is picked in advance.
 * Until one is given, no screen that makes requests is shown, and the HTTP client and the built-in
 * browser refuse anything that would leave.
 */
@Composable
fun RouteChoiceScreen(onChosen: (useTor: Boolean) -> Unit) {
    LockLayout {
        Icon(Icons.Outlined.Public, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.route_title), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(
            stringResource(R.string.route_text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        RouteOption(stringResource(R.string.tor_use), stringResource(R.string.route_tor_hint)) { onChosen(true) }
        RouteOption(stringResource(R.string.route_direct), stringResource(R.string.route_direct_hint)) { onChosen(false) }
        Text(
            stringResource(R.string.route_change_later, stringResource(R.string.settings_section_network)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun RouteOption(title: String, hint: String, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

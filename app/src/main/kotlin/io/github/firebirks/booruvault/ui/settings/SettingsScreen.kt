package io.github.firebirks.booruvault.ui.settings

import androidx.compose.material3.IconButton
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.WarningAmber
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HourglassTop
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import io.github.firebirks.booruvault.ui.theme.successColors
import androidx.compose.material.icons.outlined.FilterAlt
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.RadioButton
import io.github.firebirks.booruvault.settings.AppLanguage
import androidx.compose.material3.LocalContentColor
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.firebirks.booruvault.BuildConfig
import io.github.firebirks.booruvault.R
import io.github.firebirks.booruvault.booru.Rating
import io.github.firebirks.booruvault.net.TorManager
import io.github.firebirks.booruvault.net.TorState
import io.github.firebirks.booruvault.net.TorStatus
import io.github.firebirks.booruvault.settings.GridSize
import io.github.firebirks.booruvault.ui.common.LocalContainer
import io.github.firebirks.booruvault.ui.common.PasswordField
import io.github.firebirks.booruvault.ui.common.findActivity
import io.github.firebirks.booruvault.ui.common.labelRes
import io.github.firebirks.booruvault.ui.common.LocalLinkOpener
import io.github.firebirks.booruvault.ui.common.problemText
import io.github.firebirks.booruvault.ui.vault.MIN_PASSWORD
import io.github.firebirks.booruvault.ui.vault.enrollBiometric
import io.github.firebirks.booruvault.vault.BiometricKey
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.vault.RekeyKind
import io.github.firebirks.booruvault.vault.KdfMemoryException
import io.github.firebirks.booruvault.vault.VaultHeaderException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Settings as a hub of short pages, one per theme, each with its own back stack entry. The hub
 * shows where every page stands, so most answers are there without opening one.
 */
@Composable
fun SettingsTab(requestedPage: String? = null, onRequestShown: () -> Unit = {}, returnPage: String? = null, onReturn: () -> Unit = {}) {
    var page by rememberSaveable { mutableStateOf("main") }
    // Another tab can send here with a page in mind, such as the content filter from empty results.
    LaunchedEffect(requestedPage) {
        if (requestedPage != null) {
            page = requestedPage
            onRequestShown()
        }
    }
    // The way back from [returnPage], the page another tab opened, leads to that tab, by the
    // arrow as by Back: the hub was never passed through.
    val back = {
        val (before, leaves) = settingsBack(page, returnPage)
        page = before
        if (leaves) onReturn()
    }
    BackHandler(enabled = page != "main", onBack = back)
    when {
        page == "main" -> SettingsMain(onOpen = { page = it })
        page == "sources" -> SourcesScreen(onBack = back, onEdit = { page = "source:$it" })
        page.startsWith("source:") -> SourceEditor(id = page.removePrefix("source:").takeIf { it != NEW_SOURCE }, onDone = { page = "sources" })
        page == "content" -> SettingsPage(stringResource(R.string.settings_page_content), back) { ContentSettings() }
        page == "browsing" -> SettingsPage(stringResource(R.string.settings_page_browsing), back) { BrowsingSettings() }
        page == "vault" -> SettingsPage(stringResource(R.string.settings_section_vault), back) { VaultSettings() }
        page == "network" -> SettingsPage(stringResource(R.string.settings_section_network), back) { NetworkSettings() }
        page == "risky" -> RiskySettings(onBack = back)
        page == "language" -> SettingsPage(stringResource(R.string.settings_language), back) { LanguageSettings() }
        page == "about" -> SettingsPage(stringResource(R.string.settings_section_about), back) { AboutPage() }
    }
}

/**
 * Where Back leads from [page]: the page before it, and whether the settings are left for the
 * tab that opened [returnPage]. They are then left at the hub, for the next visit.
 */
internal fun settingsBack(page: String, returnPage: String?): Pair<String, Boolean> = when {
    page.startsWith("source:") -> "sources" to false
    else -> "main" to (page == returnPage)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsMain(onOpen: (String) -> Unit) {
    val container = LocalContainer.current
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val biometricOn by container.vault.biometric.collectAsStateWithLifecycle()
    val tor by container.tor.state.collectAsStateWithLifecycle()

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.settings_title)) }) }, contentWindowInsets = WindowInsets(0)) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            val count = pluralStringResource(R.plurals.settings_sources_count, settings.sources.size, settings.sources.size)
            val inUse = stringResource(R.string.settings_sources_in_use, settings.selectedSource?.name ?: stringResource(R.string.settings_sources_none))
            HubRow(Icons.Outlined.Language, stringResource(R.string.settings_section_sources), "$count · $inUse") { onOpen("sources") }

            val ratings = Rating.entries.filter { it in settings.allowedRatings }.map { stringResource(it.labelRes()) }.joinToString(" · ")
            val rules = settings.blacklistRules.size
            HubRow(
                Icons.Outlined.FilterAlt, stringResource(R.string.settings_page_content),
                "$ratings · " + pluralStringResource(R.plurals.settings_blacklist_rules, rules, rules),
            ) { onOpen("content") }

            HubRow(
                Icons.Outlined.GridView, stringResource(R.string.settings_page_browsing),
                stringResource(R.string.settings_browsing_summary, stringResource(settings.gridSize.labelRes()), settings.pageSize),
            ) { onOpen("browsing") }

            val autoLock = autoLockLabel(settings.autoLockSeconds)
            HubRow(
                Icons.Outlined.Lock, stringResource(R.string.settings_section_vault),
                if (biometricOn) "$autoLock · ${stringResource(R.string.settings_biometric)}" else autoLock,
            ) { onOpen("vault") }

            HubRow(
                Icons.Outlined.Public, stringResource(R.string.settings_section_network),
                if (tor.enabled) torStatusText(tor) else stringResource(R.string.settings_tor_off_summary),
            ) { onOpen("network") }

            val riskyOn = listOf(settings.downloadWhileLocked, settings.hiddenBrowser, settings.linksOutsideTor).count { it }
            HubRow(
                Icons.Outlined.WarningAmber, stringResource(R.string.settings_risky),
                if (riskyOn == 0) stringResource(R.string.settings_risky_hint) else pluralStringResource(R.plurals.settings_risky_on, riskyOn, riskyOn),
                tint = MaterialTheme.colorScheme.error,
            ) { onOpen("risky") }

            val context = LocalContext.current
            val language = AppLanguage.current(context)
            HubRow(
                Icons.Outlined.Translate, stringResource(R.string.settings_language),
                AppLanguage.choices.firstOrNull { it.tag == language }?.name ?: stringResource(R.string.language_system),
            ) { onOpen("language") }

            HubRow(Icons.Outlined.Info, stringResource(R.string.settings_section_about), stringResource(R.string.settings_about_version, BuildConfig.VERSION_NAME)) { onOpen("about") }
        }
    }
}

/** One entry of the hub: where to go, and where that page stands right now. */
@Composable
private fun HubRow(icon: ImageVector, title: String, summary: String, tint: Color = LocalContentColor.current, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(summary, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        leadingContent = { Icon(icon, null, tint = tint) },
        trailingContent = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/** A page of the hub: a title, a way back, and its rows in a scrolling column. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.action_back)) } },
            )
        },
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()), content = content)
    }
}

@Composable
private fun autoLockLabel(seconds: Int): String = when (seconds) {
    0 -> stringResource(R.string.auto_lock_immediately)
    in 1..59 -> stringResource(R.string.auto_lock_seconds, seconds)
    else -> stringResource(R.string.auto_lock_minutes, seconds / 60)
}

/** What is shown and what is hidden: ratings and the blacklist. */
@Composable
private fun ContentSettings() {
    val container = LocalContainer.current
    val repo = container.settings
    val settings by repo.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var adultAsked by remember { mutableStateOf<Rating?>(null) }
    ChoiceRow(
        title = stringResource(R.string.settings_ratings_title),
        subtitle = stringResource(R.string.settings_ratings_hint),
        options = Rating.entries,
        label = { stringResource(it.labelRes()) },
        isSelected = { it in settings.allowedRatings },
        onSelect = { rating ->
            val allowed = settings.allowedRatings
            when {
                rating in allowed -> if (allowed.size > 1) scope.launch { repo.setRatings(allowed - rating) }
                rating.asksAdultConsent(allowed) -> adultAsked = rating
                else -> scope.launch { repo.setRatings(allowed + rating) }
            }
        },
    )
    adultAsked?.let { rating ->
        AdultContentDialog(rating, onDismiss = { adultAsked = null }) {
            adultAsked = null
            scope.launch { repo.setRatings(settings.allowedRatings + rating) }
        }
    }
    // In the app's scope: the page's own ends with the page, and would cut short a save begun on the way out.
    BlacklistEditor(settings.blacklist) { container.scope.launch { repo.setBlacklist(it) } }
}

/**
 * Questionable and explicit posts are for adults, and so may be unrated ones: the first of the
 * two adult ratings to be turned on asks, and so does Unrated while neither is on. See
 * [Rating.asksAdultConsent].
 */
@Composable
private fun AdultContentDialog(rating: Rating, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.WarningAmber, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(R.string.adult_confirm_title)) },
        text = { Text(stringResource(if (rating == Rating.UNKNOWN) R.string.adult_confirm_text_unrated else R.string.adult_confirm_text)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.adult_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** How results are laid out and which version of a file is viewed or saved. */
@Composable
private fun BrowsingSettings() {
    val repo = LocalContainer.current.settings
    val settings by repo.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    ChoiceRow(stringResource(R.string.settings_grid_size), null, GridSize.entries, { stringResource(it.labelRes()) }, { it == settings.gridSize }) {
        scope.launch { repo.setGridSize(it) }
    }
    ChoiceRow(stringResource(R.string.settings_page_size), null, listOf(20, 40, 60, 100), { "$it" }, { it == settings.pageSize }) {
        scope.launch { repo.setPageSize(it) }
    }
    SwitchRow(stringResource(R.string.settings_viewer_original), stringResource(R.string.settings_viewer_original_hint), settings.viewerOriginal) {
        scope.launch { repo.setViewerOriginal(it) }
    }
    SwitchRow(stringResource(R.string.settings_download_original), stringResource(R.string.settings_download_original_hint), settings.downloadOriginal) {
        scope.launch { repo.setDownloadOriginal(it) }
    }
}

/** The lock, the password, the shortcut past it, the backup, and the one irreversible action, last. */
@Composable
private fun VaultSettings() {
    val container = LocalContainer.current
    val repo = container.settings
    val settings by repo.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var changePassword by remember { mutableStateOf(false) }
    var destroy by remember { mutableStateOf(false) }
    val biometricOn by container.vault.biometric.collectAsStateWithLifecycle()

    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_lock_now)) },
        supportingContent = { Text(stringResource(R.string.settings_lock_now_hint)) },
        leadingContent = { Icon(Icons.Outlined.Lock, null) },
        modifier = Modifier.clickable { container.vault.lock() },
    )
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_change_password)) },
        leadingContent = { Icon(Icons.Outlined.Password, null) },
        modifier = Modifier.clickable { changePassword = true },
    )
    val rekey by container.rekeyer.progress.collectAsStateWithLifecycle()
    val held by container.rekeyer.held.collectAsStateWithLifecycle()
    val rekeyPending by container.vault.rekeyPending.collectAsStateWithLifecycle()
    val upgradeResealing by container.vault.upgradeResealing.collectAsStateWithLifecycle()
    // A run over nothing (a vault with nothing in an older format) is no run to show.
    val run = rekey?.takeIf { it.total > 0 }
    // Only once no run is under way: a run retries what it holds, so "at the next unlock" is true only after it stopped.
    val showHeld = held > 0 && rekeyPending && rekey == null
    if (run != null || showHeld) {
        ListItem(
            headlineContent = {
                Text(
                    stringResource(
                        when (run?.kind) {
                            RekeyKind.UPGRADE -> R.string.upgrade_title
                            RekeyKind.FORMAT -> R.string.repad_title
                            null -> if (upgradeResealing) R.string.upgrade_title else R.string.rekey_title
                            RekeyKind.PASSWORD -> R.string.rekey_title
                        },
                    ),
                )
            },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (run != null) {
                        Text(pluralStringResource(R.plurals.rekey_progress, run.total, run.done, run.total))
                        LinearProgressIndicator(
                            progress = { run.done.toFloat() / run.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (showHeld) Text(pluralStringResource(R.plurals.rekey_held, held, held))
                }
            },
        )
    }
    val activity = context.findActivity() as? FragmentActivity
    if (activity != null && BiometricKey.isAvailable(context)) {
        SwitchRow(stringResource(R.string.settings_biometric), stringResource(R.string.settings_biometric_hint), biometricOn) { on ->
            if (on) {
                enrollBiometric(activity, container.vault, container.scope) { message ->
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            } else {
                container.scope.launch {
                    try {
                        container.vault.disableBiometric()
                    } catch (e: IOException) {
                        // The header could not be written: the fingerprint stays on, and the switch with it.
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, context.problemText(Problem(Problem.Code.STORAGE_WRITE, e.message ?: e.javaClass.simpleName)), Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                    BiometricKey.delete()
                }
            }
        }
    }
    ChoiceRow(
        title = stringResource(R.string.settings_auto_lock),
        subtitle = stringResource(R.string.settings_auto_lock_hint),
        options = listOf(0, 30, 60, 300, 900),
        label = { autoLockLabel(it) },
        isSelected = { it == settings.autoLockSeconds },
        onSelect = { scope.launch { repo.setAutoLock(it) } },
    )
    SwitchRow(
        stringResource(R.string.settings_secure_screen),
        stringResource(R.string.settings_secure_screen_hint),
        settings.secureScreen,
    ) { scope.launch { repo.setSecureScreen(it) } }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    BackupRow()
    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_delete_vault), color = MaterialTheme.colorScheme.error) },
        supportingContent = { Text(stringResource(R.string.settings_delete_vault_hint)) },
        leadingContent = { Icon(Icons.Outlined.DeleteForever, null, tint = MaterialTheme.colorScheme.error) },
        modifier = Modifier.clickable { destroy = true },
    )

    if (changePassword) ChangePasswordDialog(onDismiss = { changePassword = false })
    if (destroy) DestroyVaultDialog(onDismiss = { destroy = false })
}

/** Tor, and what the built-in browser brought back from sites. */
@Composable
private fun NetworkSettings() {
    val container = LocalContainer.current
    val context = LocalContext.current
    TorSettings()
    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    val cleared = stringResource(R.string.settings_cookies_cleared)
    var confirmClear by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_cookies)) },
        supportingContent = { Text(stringResource(R.string.settings_cookies_hint)) },
        trailingContent = { TextButton(onClick = { confirmClear = true }) { Text(stringResource(R.string.action_clear)) } },
    )
    // One tap would log out of every site at once: it is asked first.
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.settings_cookies_clear_title)) },
            text = { Text(stringResource(R.string.settings_cookies_clear_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    container.cookies.clear()
                    Toast.makeText(context, cleared, Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

/** The phone's language, or one of the app's own; each named in itself. */
@Composable
private fun LanguageSettings() {
    val context = LocalContext.current
    val current = AppLanguage.current(context)
    fun choose(tag: String?) {
        if (tag == current) return
        if (AppLanguage.set(context, tag)) context.findActivity()?.recreate()
    }
    Column(Modifier.selectableGroup()) {
        LanguageRow(stringResource(R.string.language_system), selected = current == null) { choose(null) }
        HorizontalDivider()
        AppLanguage.choices.forEach { choice ->
            LanguageRow(choice.name, selected = choice.tag == current) { choose(choice.tag) }
        }
    }
}

@Composable
private fun LanguageRow(name: String, selected: Boolean, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(name) },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
    )
}

/** Where the app's code, its releases and its issue tracker live. */
private const val SOURCE_URL = "https://github.com/firebirks/booruvault"

/** A project the app is built on, with the licence its code comes under. */
private class Library(val name: String, val author: String, val licence: String, val url: String)

private val LIBRARIES = listOf(
    Library("Kotlin, kotlinx.coroutines, kotlinx.serialization", "JetBrains", "Apache License 2.0", "https://kotlinlang.org"),
    Library("AndroidX: Core, Activity, Fragment, Lifecycle, Biometric, DocumentFile, WebKit", "The Android Open Source Project", "Apache License 2.0", "https://developer.android.com/jetpack/androidx"),
    Library("Jetpack Compose, Material 3, Material Icons", "The Android Open Source Project", "Apache License 2.0", "https://developer.android.com/compose"),
    Library("Media3 (ExoPlayer)", "The Android Open Source Project", "Apache License 2.0", "https://github.com/androidx/media"),
    Library("OkHttp", "Square, Inc.", "Apache License 2.0", "https://square.github.io/okhttp/"),
    Library("Coil", "Coil Contributors", "Apache License 2.0", "https://coil-kt.github.io/coil/"),
    Library("Telephoto", "Saket Narayan", "Apache License 2.0", "https://github.com/saket/telephoto"),
    Library("jsoup", "Jonathan Hedley", "MIT License", "https://jsoup.org"),
    Library("Bouncy Castle", "Legion of the Bouncy Castle Inc.", "MIT License", "https://www.bouncycastle.org"),
    Library("Public Suffix List (bundled with OkHttp)", "Mozilla Foundation", "Mozilla Public License 2.0", "https://publicsuffix.org"),
)

/** The version, how the vault is protected, the app's licence and the projects it stands on. */
@Composable
private fun AboutPage() {
    val links = LocalLinkOpener.current
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_about_version, BuildConfig.VERSION_NAME)) },
        supportingContent = { Text(stringResource(R.string.settings_about_text)) },
    )
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_about_licence)) },
        supportingContent = { Text("GNU GPL v3") },
        trailingContent = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) },
        modifier = Modifier.clickable { links.open("https://www.gnu.org/licenses/gpl-3.0.html") },
    )
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_about_source)) },
        supportingContent = { Text(stringResource(R.string.settings_about_source_hint)) },
        trailingContent = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) },
        modifier = Modifier.clickable { links.open(SOURCE_URL) },
    )
    SectionHeader(stringResource(R.string.settings_about_libraries))
    Text(
        stringResource(R.string.settings_about_libraries_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
    LIBRARIES.forEach { library ->
        ListItem(
            headlineContent = { Text(library.name) },
            supportingContent = { Text("${library.author} · ${library.licence}") },
            trailingContent = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) },
            modifier = Modifier.clickable { links.open(library.url) },
        )
    }
}

/**
 * Everything that trades protection for convenience, behind one door and off by default, each
 * with what it costs spelled out.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RiskySettings(onBack: () -> Unit) {
    val container = LocalContainer.current
    val repo = container.settings
    val settings by repo.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_risky)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.action_back)) } },
            )
        },
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            Text(
                stringResource(R.string.settings_risky_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(16.dp),
            )
            RiskySwitch(
                stringResource(R.string.settings_download_locked),
                onText = stringResource(R.string.settings_download_locked_on),
                offText = stringResource(R.string.settings_download_locked_off),
                checked = settings.downloadWhileLocked,
            ) { scope.launch { repo.setDownloadWhileLocked(it) } }
            HorizontalDivider()
            RiskySwitch(
                stringResource(R.string.settings_hidden_browser),
                onText = stringResource(R.string.settings_hidden_browser_on),
                offText = stringResource(R.string.settings_hidden_browser_off),
                checked = settings.hiddenBrowser,
            ) { scope.launch { repo.setHiddenBrowser(it) } }
            HorizontalDivider()
            RiskySwitch(
                stringResource(R.string.settings_links_outside_tor),
                onText = stringResource(R.string.settings_links_outside_tor_on),
                offText = stringResource(R.string.settings_links_outside_tor_off),
                checked = settings.linksOutsideTor,
            ) { scope.launch { repo.setLinksOutsideTor(it) } }
        }
    }
}

/**
 * A switch that gives up some protection. Turning it off is immediate. Turning it on first
 * shows what it costs, in full, and the button that confirms unlocks only after a few seconds,
 * so the text is read rather than dismissed. The row itself says what the current state does.
 */
@Composable
private fun RiskySwitch(title: String, onText: String, offText: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    var asking by remember { mutableStateOf(false) }
    SwitchRow(title, if (checked) onText else offText, checked) { on ->
        if (on) asking = true else onChange(false)
    }
    if (asking) {
        var remaining by remember { mutableIntStateOf(RISKY_WAIT_SECONDS) }
        LaunchedEffect(Unit) {
            while (remaining > 0) {
                delay(1000)
                remaining--
            }
        }
        AlertDialog(
            onDismissRequest = { asking = false },
            icon = { Icon(Icons.Outlined.WarningAmber, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(stringResource(R.string.risky_confirm_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, fontWeight = FontWeight.SemiBold)
                    Text(onText)
                }
            },
            confirmButton = {
                TextButton(enabled = remaining == 0, onClick = {
                    asking = false
                    onChange(true)
                }) {
                    Text(
                        if (remaining > 0) stringResource(R.string.risky_confirm_wait, remaining) else stringResource(R.string.risky_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

/** Seconds the explanation stays up before a risky option can be turned on: enough to read it, not to resent it. */
private const val RISKY_WAIT_SECONDS = 5

@Composable
private fun BlacklistEditor(stored: String, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(stored) }
    var edited by remember { mutableStateOf(false) }
    LaunchedEffect(stored) { if (!edited) text = stored }
    LaunchedEffect(text) {
        if (!edited) return@LaunchedEffect
        delay(600)
        if (text != stored) onSave(text)
    }
    // Leaving the page inside that pause cancels the save waiting in it: what was typed is saved on the way out.
    val storedNow by rememberUpdatedState(stored)
    val saveNow by rememberUpdatedState(onSave)
    DisposableEffect(Unit) {
        onDispose { if (edited && text != storedNow) saveNow(text) }
    }
    OutlinedTextField(
        value = text,
        onValueChange = {
            edited = true
            text = it
        },
        label = { Text(stringResource(R.string.settings_blacklist)) },
        supportingText = { Text(stringResource(R.string.settings_blacklist_hint)) },
        minLines = 3,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun ChangePasswordDialog(onDismiss: () -> Unit) {
    val vault = LocalContainer.current.vault
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var old by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf(false) }
    val valid = old.isNotEmpty() && new.length >= MIN_PASSWORD && new == confirm
    val changed = stringResource(R.string.password_changed)
    val headerMismatch = stringResource(R.string.vault_header_mismatch)
    val noMemory = stringResource(R.string.upgrade_no_memory)
    val tooShort = new.isNotEmpty() && new.length < MIN_PASSWORD
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(stringResource(R.string.settings_change_password)) },
        text = {
            // Four blocks of content and a keyboard: on a small phone only scrolling fits them.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.password_change_rekey_note), style = MaterialTheme.typography.bodySmall)
                PasswordField(
                    old, { old = it; wrong = false }, stringResource(R.string.password_current), imeAction = ImeAction.Next,
                    isError = wrong, supportingText = if (wrong) stringResource(R.string.password_current_wrong) else null, enabled = !working,
                )
                PasswordField(
                    new, { new = it }, stringResource(R.string.password_new), imeAction = ImeAction.Next, enabled = !working,
                    isError = tooShort,
                    supportingText = pluralStringResource(R.plurals.password_too_short, MIN_PASSWORD, MIN_PASSWORD),
                )
                PasswordField(
                    confirm, { confirm = it }, stringResource(R.string.password_new_confirm), enabled = !working,
                    isError = confirm.isNotEmpty() && confirm != new,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid && !working, onClick = {
                working = true
                scope.launch {
                    val ok = try {
                        vault.changePassword(old.toCharArray(), new.toCharArray())
                    } catch (_: VaultHeaderException) {
                        working = false
                        Toast.makeText(context, headerMismatch, Toast.LENGTH_LONG).show()
                        onDismiss()
                        return@launch
                    } catch (_: KdfMemoryException) {
                        // Not enough memory to turn a password into the key; nothing was changed.
                        working = false
                        Toast.makeText(context, noMemory, Toast.LENGTH_LONG).show()
                        onDismiss()
                        return@launch
                    } catch (e: IOException) {
                        // The new header could not be written; the old one, and the old password, stand.
                        working = false
                        Toast.makeText(context, context.problemText(Problem(Problem.Code.STORAGE_WRITE, e.message ?: e.javaClass.simpleName)), Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    working = false
                    if (ok) {
                        // The biometric copy held the old key; the Keystore key goes with it.
                        BiometricKey.delete()
                        Toast.makeText(context, changed, Toast.LENGTH_SHORT).show()
                        onDismiss()
                    } else {
                        wrong = true
                    }
                }
            }) {
                if (working) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Asks for the vault's deletion to be confirmed in writing, then deletes it. Also the way out of a damaged vault. */
@Composable
internal fun DestroyVaultDialog(onDismiss: () -> Unit) {
    val container = LocalContainer.current
    val scope = rememberCoroutineScope()
    var typed by remember { mutableStateOf("") }
    val word = stringResource(R.string.delete_vault_word)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.DeleteForever, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(R.string.delete_vault_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.delete_vault_text))
                OutlinedTextField(typed, { typed = it }, label = { Text(stringResource(R.string.delete_vault_type_to_confirm, word)) }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(enabled = sameConfirmWord(typed, word), onClick = {
                container.downloads.cancelAll()
                container.backups.cancel()
                scope.launch {
                    container.vault.destroy()
                    BiometricKey.delete()
                    onDismiss()
                }
            }) { Text(stringResource(R.string.delete_vault_confirm), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/**
 * The typed confirmation matches regardless of case and of diacritics, which keyboards render
 * differently (Hindi ं/ँ, Polish Ń, Turkish İ): it guards against a slip, not against an attacker.
 */
private fun sameConfirmWord(typed: String, word: String): Boolean {
    fun plain(s: String) = java.text.Normalizer.normalize(s.trim(), java.text.Normalizer.Form.NFKD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase(java.util.Locale.ROOT)
    return plain(typed).isNotEmpty() && plain(typed) == plain(word)
}

@Composable
private fun TorSettings() {
    val container = LocalContainer.current
    val tor = container.tor
    val state by tor.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var askInstall by remember { mutableStateOf(false) }
    var confirmOff by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf(false) }

    // Turning Tor off sends what follows from the home address, so it is asked for, not slipped
    // into: the long explanation is not part of the switch, where a tap while reading would count.
    SwitchRow(stringResource(R.string.tor_use), checked = state.enabled) { on ->
        when {
            on && !tor.isOrbotInstalled() -> askInstall = true
            on -> tor.setEnabled(true)
            else -> confirmOff = true
        }
    }
    if (state.enabled) {
        GreetOrbotWhileShown(tor)
        // One line says where Tor stands: Orbot, the port and the exit check together. It comes
        // right under the switch, with what can be done about it, and before the explanations:
        // the onion in Browse sends here to find out what is wrong, not to read how Tor works.
        TorVerdict(state)
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { openOrbot(context, tor) }) { Text(stringResource(R.string.tor_open_orbot)) }
            OutlinedButton(enabled = !verifying, onClick = {
                verifying = true
                // In the app's scope: leaving the screen must not cut the check short.
                container.scope.launch {
                    try {
                        tor.verify(container.http, container.json)
                    } finally {
                        verifying = false
                    }
                }
            }) { Text(stringResource(if (verifying) R.string.tor_verifying else R.string.tor_verify)) }
        }
    }
    Text(
        stringResource(R.string.tor_use_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    if (state.enabled) {
        Text(
            stringResource(R.string.tor_vpn_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        TorPortField(tor, state.socksPort)
    }

    if (askInstall) OrbotInstallDialog(stringResource(R.string.tor_need_orbot_text), onDismiss = { askInstall = false })
    if (confirmOff) {
        AlertDialog(
            onDismissRequest = { confirmOff = false },
            title = { Text(stringResource(R.string.tor_off_title)) },
            text = { Text(stringResource(R.string.tor_off_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmOff = false
                    tor.setEnabled(false)
                }) { Text(stringResource(R.string.tor_off_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmOff = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

/**
 * The one line that matters, in colour: green when the exit check passed, red when it failed or
 * nothing answers on the port, neutral while the port is being greeted or the check is being run.
 */
@Composable
private fun TorVerdict(state: TorState) {
    val (background, foreground, icon, text) = when {
        state.verifiedExit != null -> {
            val (bg, fg) = successColors()
            Verdict(bg, fg, Icons.Outlined.CheckCircle, stringResource(R.string.tor_verified, state.verifiedExit))
        }
        state.verifyError != null -> Verdict(
            MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer, Icons.Outlined.ErrorOutline, problemText(state.verifyError),
        )
        state.status == TorStatus.OFF || state.status == TorStatus.NOT_INSTALLED -> Verdict(
            MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer, Icons.Outlined.ErrorOutline, torStatusText(state),
        )
        // Orbot answers on the port; whether it is Tor behind it is what is still being checked.
        state.status == TorStatus.ON -> Verdict(
            MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant, Icons.Outlined.HourglassTop,
            stringResource(R.string.tor_status_on, state.socksPort) + " · " + stringResource(R.string.tor_verifying),
        )
        else -> Verdict(
            MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant, Icons.Outlined.HourglassTop, stringResource(R.string.tor_verifying),
        )
    }
    Surface(
        color = background,
        contentColor = foreground,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(28.dp))
            Text(text, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}

private data class Verdict(val background: Color, val foreground: Color, val icon: ImageVector, val text: String)

@Composable
private fun torStatusText(state: TorState): String = when (state.status) {
    TorStatus.ON -> stringResource(R.string.tor_status_on, state.socksPort)
    TorStatus.CHECKING -> stringResource(R.string.tor_verifying)
    TorStatus.NOT_INSTALLED -> stringResource(R.string.tor_status_not_installed)
    TorStatus.OFF, TorStatus.DISABLED -> stringResource(R.string.tor_status_off)
}

/**
 * The local port the app connects to Orbot on. It is applied when the field is left or confirmed,
 * not at every keystroke: each change drops the connections opened along the old route. A value
 * that is no port is not applied, and the field goes back to the port in use.
 */
@Composable
private fun TorPortField(tor: TorManager, port: Int) {
    var text by remember(port) { mutableStateOf(port.toString()) }
    val valid = text.toIntOrNull()?.let { it in 1..65535 } == true
    fun commit() {
        if (!valid || !tor.setSocksPort(text.toInt())) text = port.toString()
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it.filter(Char::isDigit).take(5) },
        label = { Text(stringResource(R.string.tor_port)) },
        supportingText = {
            Text(
                stringResource(if (valid) R.string.tor_port_hint else R.string.tor_port_invalid),
            )
        },
        isError = !valid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { commit() }),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).onFocusChanged { if (!it.isFocused) commit() },
    )
}

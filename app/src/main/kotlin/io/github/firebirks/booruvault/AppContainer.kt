package io.github.firebirks.booruvault

import android.content.Context
import android.os.SystemClock
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.firebirks.booruvault.booru.BooruApi
import io.github.firebirks.booruvault.booru.BooruApiFactory
import io.github.firebirks.booruvault.booru.BooruSource
import io.github.firebirks.booruvault.booru.DefaultUserAgent
import io.github.firebirks.booruvault.booru.GelbooruApi
import io.github.firebirks.booruvault.booru.SiteHeaders
import io.github.firebirks.booruvault.download.DownloadManager
import io.github.firebirks.booruvault.download.DownloadService
import io.github.firebirks.booruvault.download.QueuePreviewFetcher
import io.github.firebirks.booruvault.download.QueuePreviewKeyer
import io.github.firebirks.booruvault.net.Challenge
import io.github.firebirks.booruvault.net.GeckoEngine
import io.github.firebirks.booruvault.net.HiddenBrowser
import io.github.firebirks.booruvault.net.LiveCalls
import io.github.firebirks.booruvault.net.RouteChoiceGate
import io.github.firebirks.booruvault.net.RouteTls
import io.github.firebirks.booruvault.net.RoutedClient
import io.github.firebirks.booruvault.net.SecureCookieJar
import io.github.firebirks.booruvault.net.SocksCredential
import io.github.firebirks.booruvault.net.TorExitGate
import io.github.firebirks.booruvault.net.TorFailures
import io.github.firebirks.booruvault.net.TorListenerWatch
import io.github.firebirks.booruvault.net.TorManager
import io.github.firebirks.booruvault.net.TorRouteGuard
import io.github.firebirks.booruvault.settings.SettingsRepository
import io.github.firebirks.booruvault.util.LibraryBuffers
import io.github.firebirks.booruvault.util.NoImages
import io.github.firebirks.booruvault.util.debugNoImages
import io.github.firebirks.booruvault.util.SensitiveClipboard
import io.github.firebirks.booruvault.vault.AutoLock
import io.github.firebirks.booruvault.vault.BackupRunner
import io.github.firebirks.booruvault.vault.BackupService
import io.github.firebirks.booruvault.vault.BiometricKey
import io.github.firebirks.booruvault.vault.SystemLockAlarm
import io.github.firebirks.booruvault.vault.VaultBackup
import io.github.firebirks.booruvault.vault.VaultImageFetcher
import io.github.firebirks.booruvault.vault.VaultImageKeyer
import io.github.firebirks.booruvault.vault.VaultManager
import io.github.firebirks.booruvault.vault.VaultRekeyer
import io.github.firebirks.booruvault.vault.VaultState
import io.github.firebirks.booruvault.vault.VaultStore
import io.github.firebirks.booruvault.vault.TransferRunner
import io.github.firebirks.booruvault.vault.VaultTransfer
import coil3.ImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.serviceLoaderEnabled
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Everything with application lifetime, wired by hand.
 *
 * Nothing about what the user browses or keeps is stored in clear: settings, sources, cookies and
 * the download queue are sealed in the vault next to its contents, and the image cache is memory
 * only. In clear are the vault header, which holds no user data, and what must be read before an
 * unlock: the route (`network.xml`: Tor on or off, Orbot's port, whether the route was chosen)
 * and, before Android 13, the app's language (`ui.xml`). The built-in browsers' engine keeps
 * a profile of its own (`files/mozilla`) and its preferences (`files/gecko-config.yaml`); its
 * sessions are private ones, which store nothing of a visit there.
 */
class AppContainer(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
        encodeDefaults = true
    }

    private val vaultDir = File(context.filesDir, "vault")
    // The Keystore key of a biometric copy that an upgrade, a password change or a deletion dropped opens nothing any more.
    val vault = VaultManager(vaultDir, json, onBiometricDropped = BiometricKey::delete)
    val settings = SettingsRepository(vaultDir, vault, json, scope)

    // An install that already has a vault is not asked how to connect: it chose long ago.
    val tor = TorManager(context, scope, hasVault = vault.state.value != VaultState.Missing)
    val cookies = SecureCookieJar(vaultDir, vault, json, scope)

    /** The engine the built-in browsers are moving to; nothing of it starts until one opens. */
    val gecko = GeckoEngine(context)
    private val tls = RouteTls()

    /** What [httpBase] and the clients made from it have under way, for a route switch to end. */
    private val liveCalls = LiveCalls()

    /**
     * The app's only HTTP client: API calls, images (Coil), video (Media3), downloads. With Tor on
     * it can reach the network only through Orbot, and cannot resolve names itself. Callers get it
     * as [http], which makes each call along the route in force; its proxy is set there.
     */
    private val httpBase: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .dns(tor.dns)
        // A TLS session cache for the direct route alone, and cookies put on by SiteHeaders once the route is known.
        .socketFactory(tls.socketFactory)
        .sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
        // Nothing leaves before the user has chosen between Tor and a direct connection.
        .addInterceptor(RouteChoiceGate { tor.routeChosen.value })
        // Nothing leaves before the exit check says the SOCKS listener really is Tor.
        .addInterceptor(TorExitGate({ tor.enabled }, { tor.verified }) { tor.refreshStatus() })
        // Through Tor: a longer wait for the circuit, and Orbot blamed only when its port is silent.
        .addInterceptor(TorFailures({ tor.enabled }, { tor.state.value.socksPort }, onListenerLost = tor::listenerLost))
        .addInterceptor(DefaultUserAgent)
        // Per attempt: a redirect or a retry of a call let through finds a withdrawn verdict here.
        .addNetworkInterceptor(TorRouteGuard({ tor.enabled }, { tor.verified }))
        .addNetworkInterceptor(SiteHeaders(cookies))
        // A port that refuses the connection has lost Orbot: its verdict goes, the port is probed again.
        .eventListener(TorListenerWatch(tor::listenerLost) + liveCalls)
        .build()

    val http: RoutedClient = tor.routed(httpBase)

    /**
     * The same client for API calls and page reads, with a queue of its own: OkHttp runs a few
     * calls per host and queues the rest, and a grid of slow thumbnails would otherwise hold a
     * search or a tag suggestion back until they drained, which over Tor is a long time.
     */
    private val apiBase: OkHttpClient = httpBase.newBuilder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 8
        })
        .build()

    val apiHttp: RoutedClient = tor.routed(apiBase)

    val vaultStore = VaultStore(vaultDir, vault, json, scope)
    // The count of damaged files it deletes goes to the vault, which holds it until the settings do.
    val rekeyer = VaultRekeyer(vaultDir, vault, scope, store = vaultStore)
    val transfer = VaultTransfer(context, vaultStore)
    val transfers = TransferRunner(vault, scope)
    val backups = BackupRunner(context, VaultBackup(vaultDir, vault, json), vault, scope) {
        ContextCompat.startForegroundService(context, Intent(context, BackupService::class.java))
    }
    val hiddenBrowser = HiddenBrowser(gecko, tor, cookies)
    val downloads = DownloadManager(
        { ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java)) }, { api(it) }, http, { tor.enabled }, { host, since -> cookies.passExpiredSince(tor.route, host, since) },
        vaultStore, vault, settings, json, vaultDir, scope, awaitTorVerdict = { tor.awaitVerdict() },
    )
    val autoLock = AutoLock(vault, settings, scope, SystemLockAlarm(context))
    val clipboard = SensitiveClipboard.of(context)

    init {
        // Before the first connection through Orbot: the client and the engine say the same there.
        SocksCredential.install()
        // The exit check needs the client, which needs the manager: wired here, then started.
        tor.onVerifyNeeded = { scope.launch { tor.verify(http, json) } }
        tor.refreshStatus()
        // Connections opened along the old route must not be reused along the new one. Closing
        // a TLS socket writes a close alert, which the main thread, where the switch is flipped,
        // is not allowed to do; until the pool is empty the route guard refuses the old ones.
        tor.onRouteChanged = { switched ->
            // Nothing begun along one route goes on, or is taken up again by itself, along the
            // other: the two would be tied by what they carry.
            if (switched) downloads.routeSwitched()
            // Taken here, before anything can be asked along the new route.
            val before = if (switched) liveCalls.now() else emptyList()
            // The engine leaves the old route too, until a browser applies the new one.
            scope.launch(Dispatchers.Main) { gecko.park() }
            scope.launch(Dispatchers.IO) {
                httpBase.dispatcher.cancelAll()
                apiBase.dispatcher.cancelAll()
                // An answer being read, a video's above all, has left the dispatcher.
                before.forEach { it.cancel() }
                httpBase.connectionPool.evictAll()
                // Only now can a request be made that the cancellation will not take with it.
                tor.routeSettled()
            }
        }
        // Downloads allowed to outlive the lock keep the site cookies they need, and only them.
        cookies.retainWhileLocked = { downloads.workingWhileLocked }
        downloads.onLockedWorkDone = { cookies.releaseIfLocked() }
    }

    val imageLoader: ImageLoader = ImageLoader.Builder(context)
        .components {
            if (debugNoImages(context)) add(NoImages)
            add(OkHttpNetworkFetcherFactory(callFactory = { http }))
            add(VaultImageFetcher.Factory(vaultStore))
            add(VaultImageKeyer())
            add(QueuePreviewFetcher.Factory(downloads.previews))
            add(QueuePreviewKeyer())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) add(AnimatedImageDecoder.Factory()) else add(GifDecoder.Factory())
        }
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.25).build() }
        // No disk cache: browsed images would sit on storage in clear.
        .diskCache(null)
        // Only the components above: a service-loaded network fetcher would bring its own client.
        .serviceLoaderEnabled(false)
        .crossfade(true)
        .build()

    fun api(source: BooruSource): BooruApi =
        BooruApiFactory.create(source, apiHttp, json, hiddenBrowser.takeIf { settings.settings.value.hiddenBrowser })

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(autoLock)
        // Orbot may have stopped while the app was away, with nothing asked of it since: its port
        // is looked at again on the way back, and a silent one loses the verdict at once; after a
        // long absence the exit is checked again too.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var leftAt = 0L

            override fun onStop(owner: LifecycleOwner) {
                leftAt = SystemClock.elapsedRealtime()
            }

            override fun onStart(owner: LifecycleOwner) =
                tor.cameBack(if (leftAt == 0L) 0 else SystemClock.elapsedRealtime() - leftAt)
        })
        // The names the app's client goes by carry the phone's Chrome version; the system's WebView knows it.
        scope.launch(Dispatchers.Main) { Challenge.learnChromeVersion(context) }
        scope.launch(Dispatchers.IO) {
            removeLegacyPlaintext()
            Challenge.wipeLeftovers(context)
        }
        scope.launch {
            var wasUnlocked = false
            vault.state.collect { state ->
                if (state is VaultState.Unlocked) {
                    wasUnlocked = true
                } else if (wasUnlocked) {
                    wasUnlocked = false
                    forgetSession()
                }
            }
        }
    }

    /**
     * After a lock: drop what is still cached outside the components that clear themselves,
     * overwrite okio's pooled segments, then ask for a collection so released key objects and
     * buffers are reclaimed promptly; native key copies are cleared by BoringSSL when freed.
     * Kotlin cannot overwrite immutable strings or memory the runtime has already moved, so this
     * narrows the window rather than guaranteeing it.
     * Browsing requests are cancelled by their own screens; downloads the user lets run are not.
     */
    /**
     * Closes the connections waiting to be used again. After a check is passed in the browser,
     * the app's next request opens a new one, which Tor puts on the circuit its credential is
     * on now, the browser's: one opened long before may still be on an older circuit, whose
     * exit is another.
     */
    suspend fun freshConnections() = withContext(Dispatchers.IO) { httpBase.connectionPool.evictAll() }

    private suspend fun forgetSession() {
        withContext(Dispatchers.Main) { clipboard.forget() }
        GelbooruApi.forgetSession()
        imageLoader.memoryCache?.clear()
        httpBase.connectionPool.evictAll()
        // Let cancelled transfers unwind and the UI drop its state first.
        delay(500)
        LibraryBuffers.wipeOkioSegments()
        Runtime.getRuntime().gc()
        @Suppress("DEPRECATION")
        System.runFinalization()
        Runtime.getRuntime().gc()
    }

    /** Files the first builds kept in clear: settings, the clearance store, the image cache. */
    private fun removeLegacyPlaintext() {
        File(context.filesDir, "datastore").deleteRecursively()
        context.deleteSharedPreferences("clearance")
        File(context.cacheDir, "images").deleteRecursively()
        File(context.cacheDir, "image_cache").deleteRecursively()
    }
}

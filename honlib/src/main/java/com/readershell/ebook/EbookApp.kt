package com.readershell.ebook

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.readershell.core.Auth
import com.readershell.core.CloudClient
import com.readershell.core.ProgressQueue
import com.readershell.core.ProxyServer
import com.readershell.core.Reachability
import com.readershell.core.WebBundleUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Owns the long-lived shell components: config, auth, local index, progress
 * queue, proxy server. Started once at app launch; [reload] rebuilds the
 * stack after the setup screen saves new config.
 */
class EbookApp : Application() {

    lateinit var prefs: SharedPreferences
    lateinit var auth: Auth
    /** Newer versions of the app itself. [updater] is about the pages. */
    lateinit var appUpdater: AppUpdater

    var config: EbookConfig? = null
        private set
    var cloud: CloudClient? = null
        private set
    var shelf: BookShelf? = null
        private set
    var proxy: ProxyServer? = null
        private set
    var router: EbookRouter? = null
        private set
    var updater: WebBundleUpdater? = null
        private set

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Keeps trying while anything waits, whatever the network says about itself. */
    private val resend = Resend(ioScope) { router?.run { flushDirty(); isWaiting() } ?: false }

    /** Set by the screen that can ask for a new password. Not on the main thread. */
    @Volatile var onPasswordRefused: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("ebook_shell", Context.MODE_PRIVATE)
        auth = Auth(this, namespace = "ebook")
        appUpdater = AppUpdater(this, BuildConfig.UPDATE_FEED, BuildConfig.UPDATE_MANIFEST, BuildConfig.VERSION_CODE)
        // coldStart: promote any bundle downloaded last session before we serve.
        if (isConfigured()) reload(coldStart = true)
        registerConnectivityFlush()
    }

    private fun onUnmeteredNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }

    /** Download what is missing, after the list changed or a connection came back. */
    fun saveBooks() {
        val books = shelf ?: return
        ioScope.launch { books.sync() }
    }

    /** Everything worth doing with a connection. False when some of it has to be tried again. */
    fun syncNow(cancelled: () -> Boolean): Boolean {
        val r = router ?: return true
        r.flushDirty()
        if (cancelled()) return false
        val listed = r.freshLibrary() != null
        val saved = shelf?.sync(cancelled) ?: true
        return listed && saved && !r.isWaiting()
    }

    /**
     * Watch network state. Each time the device gains a validated internet
     * connection, try to push any dirty progress rows and unsent journal
     * changes to cloud. Cheap if nothing's dirty.
     */
    private fun registerConnectivityFlush() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .build()
        cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                ioScope.launch {
                    router?.let { r ->
                        val n = r.flushDirty()
                        if (n > 0) Log.i(TAG, "auto-flushed $n dirty row(s) on connectivity")
                    }
                    saveBooks()
                    // Regaining connectivity is a natural moment to pull a newer
                    // web bundle. It remains staged until launch or explicit apply.
                    updater?.checkForUpdate()
                    appUpdater.check()
                }
            }
        })
    }

    fun isConfigured(): Boolean {
        val url = prefs.getString(KEY_CLOUD_URL, null) ?: return false
        if (!url.startsWith("http")) return false
        if (auth.password.isNullOrEmpty()) return false
        return true
    }

    /**
     * Build/rebuild the proxy stack from current prefs. Stops any running proxy
     * first. [coldStart] is true only for the app-launch build: it promotes a
     * bundle staged last session and kicks off an update check. A warm rebuild
     * (e.g. after Setup saves or explicit update activation) serves the current
     * active bundle.
     */
    fun reload(coldStart: Boolean = false) {
        proxy?.stop()

        val url = prefs.getString(KEY_CLOUD_URL, null)
            ?: error("reload() called without a cloud URL set")
        val cfg = EbookConfig(url)
        val c = CloudClient(cfg, auth, testApp = BuildConfig.TEST_APP, onPasswordRefused = { onPasswordRefused?.invoke() })
        val upd = cfg.appBundleId?.let { WebBundleUpdater(this, c, cfg.cloudBaseUrl, it) }
        if (coldStart) upd?.activatePending()
        // Places, journals and books belong to one server. Another address starts
        // with its own, so that nothing read in one library is sent to another.
        val space = "server-" + cfg.contentIdFor(url)
        val home = File(filesDir, space).apply { mkdirs() }
        // Books can be downloaded again; the space is worth more than another server's copies.
        filesDir.listFiles { f -> f.name.startsWith("server-") && f != home }?.forEach { File(it, "books").deleteRecursively() }
        var covers: ((String) -> Unit)? = null
        val books = BookShelf(File(home, "books"), c, url, mayDownload = ::onUnmeteredNetwork, onSaved = { covers?.invoke(it) })
        val r = EbookRouter(
            this, c, books, ProgressQueue(this, "places_$space"), url, ProgressQueue(this, "journal_$space"),
            ProgressQueue(this, "bookmarks_$space"), home = home, onLibrary = ::saveBooks,
        )
        covers = r::saveCover
        // Pin this proxy to one immutable bundle root. If an explicit update is
        // activated while it is running, no request can mix old and new assets;
        // reload() creates the next proxy with the newly active root.
        val activeWebRoot = upd?.activeRoot()
        val p = ProxyServer.startOnFreePort(cfg.proxyPort) { port ->
            ProxyServer(this, cfg, c, assets, r, webRoot = { activeWebRoot }, port = port)
        }

        config = cfg
        cloud = c
        shelf = books
        router = r
        proxy = p
        updater = upd
        r.onWaiting { resend.start(); BackgroundSync.sendLater(this) }
        ioScope.launch { if (r.isWaiting()) resend.start() }
        BackgroundSync.keepUp(this)

        if (coldStart && upd != null) ioScope.launch {
            if (Reachability.isOnline(this@EbookApp)) upd.checkForUpdate()
        }
    }

    /** Download if needed, activate, and rebuild the proxy before reloading UI. */
    fun applyLatestWebBundle(onComplete: (Boolean) -> Unit) {
        val current = updater
        if (current == null) {
            onComplete(false)
            return
        }
        ioScope.launch {
            val applied = runCatching {
                if (!current.activateLatest()) false
                else { reload(); true }
            }.onFailure { Log.w(TAG, "could not apply web bundle", it) }
                .getOrDefault(false)
            withContext(Dispatchers.Main) { onComplete(applied) }
        }
    }

    /** Look for a newer app, unless that was done lately. [onDone] runs on the main thread. */
    fun checkForNewApp(force: Boolean = false, onDone: (Boolean) -> Unit) {
        ioScope.launch {
            val looked = appUpdater.check(force)
            withContext(Dispatchers.Main) { onDone(looked) }
        }
    }

    companion object {
        const val KEY_CLOUD_URL = "cloud_url"
        private const val TAG = "ReaderShellApp"
    }
}

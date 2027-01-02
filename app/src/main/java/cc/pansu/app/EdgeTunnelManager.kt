package cc.pansu.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped manager keeping the loopback racing proxy and WebView ProxyOverride active
 * across Activity recreations (e.g. returning from Quark/Baidu netdisk apps or rotation).
 */
object EdgeTunnelManager {
    private const val PREF_NAME = "panos_edge_cache"
    private const val WARM_TTL_MS = 24L * 60L * 60L * 1000L

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            command.run()
        } else {
            mainHandler.post(command)
        }
    }
    private val setupExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "panos-proxy-setup").apply { isDaemon = true }
    }
    private val networkCallbackRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var pool: EdgeNodePool? = null

    @Volatile
    private var proxy: LocalConnectProxy? = null

    @Volatile
    private var proxyOverrideApplied = false

    @Volatile
    private var proxyBypassedForSession = false

    fun ensureReady(context: Context, onReady: () -> Unit) {
        val appCtx = context.applicationContext
        appContext = appCtx
        registerNetworkObserverOnce(appCtx)

        if (proxyBypassedForSession || !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            onReady()
            return
        }

        val currentProxy = proxy
        val currentPool = pool
        if (proxyOverrideApplied && currentProxy != null && currentProxy.isRunning && currentPool != null) {
            currentPool.triggerRefreshAsync(force = false)
            onReady()
            return
        }

        setupExecutor.execute {
            val activeProxy: LocalConnectProxy
            val activePool: EdgeNodePool
            val alreadyApplied: Boolean
            try {
                synchronized(lock) {
                    if (proxyBypassedForSession) {
                        mainHandler.post { onReady() }
                        return@execute
                    }
                    val p = pool ?: EdgeNodePool(
                        onVerifiedBest = { ip, rttMs -> saveWarmNode(appCtx, ip, rttMs) },
                    ).also {
                        loadWarmNode(appCtx, it)
                        pool = it
                    }
                    val lp = proxy?.takeIf { it.isRunning } ?: LocalConnectProxy(p).also {
                        it.start()
                        proxy = it
                    }
                    activePool = p
                    activeProxy = lp
                    alreadyApplied = proxyOverrideApplied
                }
            } catch (_: Exception) {
                mainHandler.post { onReady() }
                return@execute
            }

            activePool.triggerRefreshAsync(force = false)

            if (alreadyApplied) {
                mainHandler.post { onReady() }
                return@execute
            }

            // Verify 127.0.0.1:<port> actually accepts IPv4 loopback connections before overriding WebView proxy.
            if (!activeProxy.verifyLoopbackReachable()) {
                synchronized(lock) {
                    proxyBypassedForSession = true
                    proxyOverrideApplied = false
                    proxy?.close()
                    proxy = null
                }
                mainHandler.post { onReady() }
                return@execute
            }

            mainHandler.post {
                if (proxyBypassedForSession) {
                    onReady()
                    return@post
                }
                try {
                    val builder = ProxyConfig.Builder()
                        .addProxyRule("http://127.0.0.1:${activeProxy.port}")
                        .addDirect()

                    if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE_REVERSE_BYPASS)) {
                        // Only route pansu.cc / www.pansu.cc through the loopback racing tunnel;
                        // all third-party images/assets bypass the proxy completely.
                        for (host in EdgeNodePool.TARGET_HOSTS) {
                            builder.addBypassRule(host)
                        }
                        builder.setReverseBypassEnabled(true)
                    } else {
                        builder.addBypassRule("<local>")
                    }

                    ProxyController.getInstance().setProxyOverride(
                        builder.build(),
                        mainExecutor,
                    ) {
                        proxyOverrideApplied = true
                        onReady()
                    }
                } catch (_: Exception) {
                    // Fail-safe: fall back to direct WebView networking if WebView rejects proxy override.
                    onReady()
                }
            }
        }
    }

    /**
     * Session-level circuit breaker: if WebView ever still reports ERR_PROXY_CONNECTION_FAILED
     * on an exotic ROM, clear the proxy override immediately so direct networking takes over.
     */
    fun fallbackToDirect(onCleared: () -> Unit) {
        synchronized(lock) {
            proxyBypassedForSession = true
            proxyOverrideApplied = false
        }
        mainHandler.post {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                closeProxyAsync()
                onCleared()
                return@post
            }
            try {
                ProxyController.getInstance().clearProxyOverride(mainExecutor) {
                    closeProxyAsync()
                    onCleared()
                }
            } catch (_: Exception) {
                closeProxyAsync()
                onCleared()
            }
        }
    }

    private fun closeProxyAsync() {
        setupExecutor.execute {
            synchronized(lock) {
                proxy?.close()
                proxy = null
            }
        }
    }

    fun reportMainFrameError() {
        proxy?.reportMainFrameError()
    }

    fun forceRefreshNodes() {
        pool?.triggerRefreshAsync(force = true)
    }

    fun candidateEdgeIps(limit: Int = 3): List<String> {
        return pool?.orderedCandidates(limit) ?: EdgeNodePool.DEFAULT_SEED_IPS.take(limit)
    }

    fun activeRouteSummary(): String {
        val activeIp = proxy?.activeTargetIp
        val best = pool?.bestVerifiedSummary()
        return when {
            !activeIp.isNullOrBlank() -> activeIp
            !best.isNullOrBlank() -> best
            else -> "direct"
        }
    }

    fun describeNetworkType(context: Context): String? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val active = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(active) ?: return null
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
                else -> "已联网"
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun networkBucket(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "any"
            val active = cm.activeNetwork ?: return "any"
            val caps = cm.getNetworkCapabilities(active) ?: return "any"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                else -> "other"
            }
        } catch (_: Exception) {
            "any"
        }
    }

    private fun loadWarmNode(context: Context, targetPool: EdgeNodePool) {
        try {
            val bucket = networkBucket(context)
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val ip = prefs.getString("ip_$bucket", null)
            val ts = prefs.getLong("ts_$bucket", 0L)
            val rtt = prefs.getLong("rtt_$bucket", 200L)
            if (!ip.isNullOrBlank() && System.currentTimeMillis() - ts < WARM_TTL_MS) {
                targetPool.seedWarmIp(ip, rtt)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveWarmNode(context: Context, ip: String, rttMs: Long) {
        try {
            val bucket = networkBucket(context)
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("ip_$bucket", ip)
                .putLong("rtt_$bucket", rttMs)
                .putLong("ts_$bucket", System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun registerNetworkObserverOnce(appCtx: Context) {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var seenInitial = false

                override fun onAvailable(network: Network) {
                    if (!seenInitial) {
                        seenInitial = true
                        return
                    }
                    val currentPool = pool ?: return
                    currentPool.onNetworkChanged()
                    appContext?.let { loadWarmNode(it, currentPool) }
                }
            })
        } catch (_: Exception) {
            networkCallbackRegistered.set(false)
        }
    }
}

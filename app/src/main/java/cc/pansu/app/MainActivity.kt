package cc.pansu.app

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var errorView: LinearLayout
    private lateinit var routeStatusText: TextView

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastBackPressedAt = 0L
    private var currentLoadFailed = false
    private var mainFrameAutoRetries = 0
    private var proxyFallbackTriggered = false
    private var lastErrorCodeLabel: String = ""
    private var pendingInitialUrl: String? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)
        errorView = findViewById(R.id.errorView)
        routeStatusText = findViewById(R.id.routeStatusText)

        val isSystemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        applySystemBarsTheme(isSystemDark)
        setupInsets()
        setupWebView()
        setupPullToRefresh()
        setupErrorControls()
        setupBackNavigation()

        if (savedInstanceState != null) {
            EdgeTunnelManager.ensureReady(this) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        webView.restoreState(savedInstanceState)
                    }
                }
            }
        } else {
            val initialUrl = resolveIncomingUrl(intent) ?: "${BuildConfig.PRIMARY_ORIGIN}/?source=android-app"
            pendingInitialUrl = initialUrl
            EdgeTunnelManager.ensureReady(this) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val target = pendingInitialUrl ?: initialUrl
                        pendingInitialUrl = null
                        webView.loadUrl(target)
                    }
                }
            }
        }

        UpdateChecker.checkIfDue(this, BuildConfig.VERSION_NAME) { release ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    showUpdateDialog(release)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val url = resolveIncomingUrl(intent)
        if (url != null) {
            webView.loadUrl(url)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    fun applySystemBarsTheme(dark: Boolean) {
        val bgColor = if (dark) Color.parseColor("#111110") else Color.parseColor("#FAFAF8")
        rootContainer.setBackgroundColor(bgColor)
        webView.setBackgroundColor(bgColor)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = "$userAgentString PanosAndroid/${BuildConfig.VERSION_NAME}"
        }

        webView.addJavascriptInterface(PanosJsBridge(this), "PanosApp")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                return handleRouteUrl(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (url?.startsWith("chrome-error://", ignoreCase = true) == true) return
                currentLoadFailed = false
                errorView.visibility = View.GONE
                progressBar.visibility = View.VISIBLE
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (!currentLoadFailed && url?.startsWith("chrome-error://", ignoreCase = true) != true) {
                    webView.visibility = View.VISIBLE
                    errorView.visibility = View.GONE
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressBar.visibility = View.GONE
                swipeRefresh.isRefreshing = false
                if (!currentLoadFailed && url?.startsWith("chrome-error://", ignoreCase = true) != true) {
                    mainFrameAutoRetries = 0
                    lastErrorCodeLabel = ""
                    webView.visibility = View.VISIBLE
                    errorView.visibility = View.GONE
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    currentLoadFailed = true
                    webView.visibility = View.INVISIBLE
                    val failedUrl = request.url?.toString()
                    val desc = error?.description?.toString()?.trim().orEmpty()
                    lastErrorCodeLabel = desc.removePrefix("net::").take(36)

                    // Circuit breaker: if local loopback proxy is ever rejected by an exotic ROM,
                    // clear ProxyOverride immediately and reload directly instead of looping on proxy errors.
                    if (desc.contains("ERR_PROXY_CONNECTION_FAILED", ignoreCase = true) && !proxyFallbackTriggered) {
                        proxyFallbackTriggered = true
                        mainFrameAutoRetries = 0
                        errorView.visibility = View.GONE
                        progressBar.visibility = View.VISIBLE
                        EdgeTunnelManager.fallbackToDirect {
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    val target = failedUrl?.takeIf { LinkRouter.isSafeInternalTarget(it) }
                                        ?: "${BuildConfig.PRIMARY_ORIGIN}/?source=android-app"
                                    webView.loadUrl(target)
                                }
                            }
                        }
                        return
                    }

                    if (LinkRouter.isSafeInternalTarget(failedUrl)) {
                        EdgeTunnelManager.reportMainFrameError()
                    }
                    if (mainFrameAutoRetries < MAX_MAIN_FRAME_AUTO_RETRIES) {
                        mainFrameAutoRetries++
                        errorView.visibility = View.GONE
                        progressBar.visibility = View.VISIBLE
                        webView.postDelayed(
                            {
                                if (!isFinishing && !isDestroyed) {
                                    if (!failedUrl.isNullOrBlank()) {
                                        webView.loadUrl(failedUrl)
                                    } else {
                                        webView.reload()
                                    }
                                }
                            },
                            AUTO_RETRY_DELAY_MS,
                        )
                        return
                    }
                    swipeRefresh.isRefreshing = false
                    progressBar.visibility = View.GONE
                    updateRouteStatusLabel()
                    errorView.visibility = View.VISIBLE
                    UpdateChecker.checkOnErrorOnce(this@MainActivity, BuildConfig.VERSION_NAME) { release ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                showUpdateDialog(release)
                            }
                        }
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                // Capture target="_blank" and window.open() URLs (e.g. Quark/Baidu/115 links)
                // and route them through LinkRouter so native netdisk Apps wake up seamlessly.
                val tempWebView = WebView(this@MainActivity).apply {
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            child: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val url = request?.url?.toString()
                            if (url != null) {
                                if (!handleRouteUrl(url)) {
                                    this@MainActivity.webView.loadUrl(url)
                                }
                            }
                            destroy()
                            return true
                        }
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = tempWebView
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                val intent = try {
                    fileChooserParams?.createIntent()
                } catch (_: Exception) {
                    null
                } ?: return false
                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            enqueueDownload(url, userAgent, contentDisposition, mimetype)
        }
    }

    private fun setupPullToRefresh() {
        swipeRefresh.setColorSchemeResources(R.color.panos_ink)
        swipeRefresh.setProgressBackgroundColorSchemeResource(R.color.panos_surface)
        swipeRefresh.setOnChildScrollUpCallback { _, _ -> webView.scrollY > 0 }
        swipeRefresh.setOnRefreshListener {
            webView.reload()
        }
    }

    private fun setupErrorControls() {
        findViewById<TextView>(R.id.btnRetry).setOnClickListener {
            switchRouteAndReload()
        }
        findViewById<TextView>(R.id.btnOpenBrowser).setOnClickListener {
            openExternally(BuildConfig.PRIMARY_ORIGIN)
        }
    }

    fun switchRouteAndReload() {
        mainFrameAutoRetries = 0
        webView.visibility = View.INVISIBLE
        errorView.visibility = View.GONE
        progressBar.visibility = View.VISIBLE
        EdgeTunnelManager.reportMainFrameError()
        EdgeTunnelManager.forceRefreshNodes()
        Toast.makeText(this, R.string.route_status_switching, Toast.LENGTH_SHORT).show()
        webView.postDelayed(
            {
                if (!isFinishing && !isDestroyed) {
                    val current = webView.url
                    if (current.isNullOrBlank() ||
                        current.startsWith("chrome-error://", ignoreCase = true) ||
                        current.equals("about:blank", ignoreCase = true)
                    ) {
                        webView.loadUrl("${BuildConfig.PRIMARY_ORIGIN}/?source=android-app")
                    } else {
                        webView.reload()
                    }
                }
            },
            350L,
        )
    }

    fun shareTextNatively(title: String, text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title.trim())
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.share_chooser_title)))
        } catch (_: ActivityNotFoundException) {
            // No share handler installed.
        }
    }

    fun performHapticClick() {
        webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun updateRouteStatusLabel() {
        val netLabel = EdgeTunnelManager.describeNetworkType(this)
        val base = if (netLabel == null) {
            getString(R.string.route_status_offline)
        } else {
            getString(R.string.route_status_hint, netLabel)
        }
        routeStatusText.text = if (lastErrorCodeLabel.isNotBlank()) {
            "$base · $lastErrorCodeLabel"
        } else {
            base
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                        return
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressedAt < 2000L) {
                        finish()
                    } else {
                        lastBackPressedAt = now
                        Toast.makeText(this@MainActivity, R.string.exit_confirm, Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )
    }

    private fun handleRouteUrl(url: String): Boolean {
        return when (LinkRouter.classify(url)) {
            RouteAction.LOAD_IN_WEBVIEW -> false
            RouteAction.OPEN_EXTERNAL_APP -> {
                openExternally(url)
                true
            }
            RouteAction.OPEN_INTENT_URI -> {
                openIntentUri(url)
                true
            }
            RouteAction.BLOCK -> true
        }
    }

    fun openExternally(url: String) {
        if (LinkRouter.classify(url) == RouteAction.BLOCK) return
        val extractedPwd = LinkRouter.extractSharePassword(url)
        if (!extractedPwd.isNullOrBlank()) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("PanOS", extractedPwd))
            Toast.makeText(this, getString(R.string.copied_pwd_toast, extractedPwd), Toast.LENGTH_SHORT).show()
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.app_not_installed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openIntentUri(rawUrl: String) {
        try {
            val intent = Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                component = null
                selector = null
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                val fallback = intent.getStringExtra("browser_fallback_url")
                if (!fallback.isNullOrBlank()) {
                    openExternally(fallback)
                } else {
                    Toast.makeText(this, R.string.app_not_installed, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (_: Exception) {
            // Ignore malformed intent URI safely
        }
    }

    private fun enqueueDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
    ) {
        if (!url.startsWith("https://", ignoreCase = true)) {
            openExternally(url)
            return
        }
        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mimetype)
                if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
                val cookies = CookieManager.getInstance().getCookie(url)
                if (!cookies.isNullOrBlank()) addRequestHeader("Cookie", cookies)
                setTitle(fileName)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(this, R.string.download_started, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            openExternally(url)
        }
    }

    private fun resolveIncomingUrl(intent: Intent?): String? {
        return when (intent?.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.dataString ?: return null
                if (LinkRouter.isSafeInternalTarget(data)) data else null
            }
            Intent.ACTION_SEND -> {
                if (intent.type?.startsWith("text/") != true) return null
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
                LinkRouter.buildSearchUrlFromSharedText(shared, BuildConfig.PRIMARY_ORIGIN)
            }
            else -> null
        }
    }

    private fun showUpdateDialog(release: ReleaseInfo) {
        val message = release.notes.ifBlank { getString(R.string.update_message) }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_title, release.versionTag))
            .setMessage(message)
            .setPositiveButton(R.string.update_now) { _, _ ->
                if (release.downloadUrl.endsWith(".apk", ignoreCase = true)) {
                    enqueueDownload(
                        url = release.downloadUrl,
                        userAgent = webView.settings.userAgentString,
                        contentDisposition = "attachment; filename=\"PanOS-${release.versionTag}.apk\"",
                        mimetype = "application/vnd.android.package-archive",
                    )
                } else {
                    openExternally(release.downloadUrl)
                }
            }
            .setNegativeButton(R.string.update_later, null)
            .show()
    }

    companion object {
        private const val MAX_MAIN_FRAME_AUTO_RETRIES = 2
        private const val AUTO_RETRY_DELAY_MS = 280L
    }
}

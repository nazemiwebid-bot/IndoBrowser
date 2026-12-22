package com.indobrowser.app

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.view.WindowManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.view.KeyEvent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.Editable
import android.text.TextWatcher
import android.util.Patterns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.Manifest
import android.content.pm.PackageManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.indobrowser.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: BrowserStorage
    private lateinit var downloader: ResumableDownloader
    private val translator = WebTranslator()

    private val tabs = CopyOnWriteArrayList<BrowserTab>()
    private var activeTabIndex = 0
    private var siteSettings = SiteSettings()

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var customFullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var audioFocusRequest: Any? = null

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    companion object {
        private const val DEFAULT_HOME_URL = "indobrowser://home"
        private const val INTERNAL_HOME_BASE = "https://indobrowser.home/"
        private const val INTERNAL_RETRY_URL = "https://indobrowser.retry/"
    }

    private val currentTab: BrowserTab
        get() = tabs[activeTabIndex]

    private val currentWebView: WebView
        get() = currentTab.webView!!

    private fun currentHomeUrl(): String = siteSettings.homeUrl.ifBlank { DEFAULT_HOME_URL }

    private fun isInternalUrl(url: String?): Boolean {
        return url.isNullOrBlank() ||
            url == DEFAULT_HOME_URL ||
            url.startsWith(INTERNAL_HOME_BASE) ||
            url.startsWith(INTERNAL_RETRY_URL) ||
            url.startsWith("about:") ||
            url.startsWith("data:")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        volumeControlStream = AudioManager.STREAM_MUSIC
        storage = BrowserStorage(this)
        downloader = ResumableDownloader(this, storage)
        siteSettings = storage.getSiteSettings()

        setupControls()
        setupFindInPageBar()
        setupBackNavigation()

        registerNetworkAutoRetry()

        val incomingUrl = intent?.dataString
        if (incomingUrl != null) {
            createNewTab(url = incomingUrl, isIncognito = false)
        } else {
            restoreOrCreateInitialTabs()
        }
    }

    private fun createNewTab(url: String = currentHomeUrl(), isIncognito: Boolean = false, groupName: String? = null) {
        val webView = createConfiguredWebView(isIncognito)
        val tab = BrowserTab(
            title = if (isIncognito) "Tab Samaran" else "Tab Baru",
            url = url,
            isIncognito = isIncognito,
            groupName = groupName,
            webView = webView
        )
        tabs.add(tab)
        switchToTab(tabs.lastIndex)
        loadUrlOrSearch(url)
    }

    private fun registerNetworkAutoRetry() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }
            }
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val tab = tabs.getOrNull(activeTabIndex) ?: return@runOnUiThread
                    val retryUrl = tab.failedUrl
                    if (siteSettings.autoRefreshOnline && tab.isOfflineErrorPage && !retryUrl.isNullOrBlank()) {
                        tab.isOfflineErrorPage = false
                        tab.failedUrl = null
                        Toast.makeText(this@MainActivity, "Internet tersambung kembali, memuat ulang...", Toast.LENGTH_SHORT).show()
                        loadUrlOrSearch(retryUrl)
                    }
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun loadStartPage(webView: WebView, tab: BrowserTab) {
        tab.url = DEFAULT_HOME_URL
        tab.title = if (tab.isIncognito) "Tab Samaran" else "Beranda"
        tab.isOfflineErrorPage = false
        tab.failedUrl = null
        webView.stopLoading()
        if (tab === tabs.getOrNull(activeTabIndex)) {
            updateTabUi()
        }
    }

    private fun restoreOrCreateInitialTabs() {
        val (savedTabs, activeUrl) = storage.getSavedTabSession()
        if (savedTabs.isEmpty()) {
            createNewTab(url = currentHomeUrl(), isIncognito = false)
            return
        }
        var targetIndex = 0
        savedTabs.forEachIndexed { idx, info ->
            val tab = BrowserTab(
                title = info.title,
                url = info.url,
                isIncognito = false,
                groupName = info.groupName,
                webView = null
            )
            tabs.add(tab)
            if (info.url == activeUrl) targetIndex = idx
        }
        switchToTab(targetIndex)
    }

    private fun switchToTab(index: Int) {
        if (index !in tabs.indices) return
        if (customFullscreenView != null) exitFullscreenVideo()
        val prevWebView = tabs.getOrNull(activeTabIndex)?.webView
        val targetTab = tabs[index]
        if (prevWebView !== targetTab.webView) {
            prevWebView?.onPause()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                prevWebView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
            }
        }
        activeTabIndex = index
        if (targetTab.webView == null) {
            val wv = createConfiguredWebView(targetTab.isIncognito)
            targetTab.webView = wv
            val targetUrl = targetTab.url.ifBlank { currentHomeUrl() }
            if (targetUrl == DEFAULT_HOME_URL || targetUrl == INTERNAL_HOME_BASE) {
                loadStartPage(wv, targetTab)
            } else {
                wv.loadUrl(targetUrl)
            }
        }
        currentWebView.onResume()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            currentWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        if (binding.findBar.visibility == View.VISIBLE) {
            binding.findBar.visibility = View.GONE
            binding.findInput.setText("")
            binding.findCountText.text = "0/0"
        }
        binding.webViewContainer.removeAllViews()
        binding.webViewContainer.addView(
            currentWebView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        // CookieManager bersifat global di WebView; jangan mematikan cookie global hanya karena tab samaran aktif.
        CookieManager.getInstance().setAcceptCookie(siteSettings.cookiesEnabled)
        updateTabUi()
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val wasActive = (index == activeTabIndex)
        if (wasActive && customFullscreenView != null) exitFullscreenVideo()
        val removed = tabs.removeAt(index)
        if (!removed.isIncognito && removed.url.isNotBlank() && !isInternalUrl(removed.url)) {
            storage.addClosedTab(removed.url, removed.title)
        }
        removed.webView?.let { wv ->
            wv.stopLoading()
            if (removed.isIncognito) {
                wv.clearHistory()
                wv.clearFormData()
            }
            wv.loadUrl("about:blank")
            wv.removeAllViews()
            wv.destroy()
        }

        if (tabs.isEmpty()) {
            activeTabIndex = 0
            createNewTab(currentHomeUrl(), isIncognito = false)
        } else if (wasActive) {
            activeTabIndex = index.coerceAtMost(tabs.lastIndex).coerceAtLeast(0)
            switchToTab(activeTabIndex)
        } else {
            if (index < activeTabIndex) {
                activeTabIndex--
            }
            activeTabIndex = activeTabIndex.coerceIn(0, tabs.lastIndex)
            updateTabUi()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(isIncognito: Boolean): WebView {
        return WebView(this).apply {
            applySiteSettingsToWebView(this, isIncognito)
            addJavascriptInterface(object {
                @JavascriptInterface
                fun onBlobDownloaded(base64Data: String, fileName: String, mimeType: String?) {
                    runOnUiThread {
                        val safeName = fileName.ifBlank { "unduhan_${System.currentTimeMillis()}.bin" }
                        downloader.saveBase64Download(safeName, base64Data, mimeType)
                        Toast.makeText(this@MainActivity, "Menyimpan $safeName ke Download...", Toast.LENGTH_SHORT).show()
                    }
                }
            }, "IndoBlobBridge")

            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                startSystemDownload(url, userAgent, contentDisposition, mimeType)
            }

            setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                binding.findCountText.text = if (numberOfMatches > 0) {
                    "${activeMatchOrdinal + 1}/$numberOfMatches"
                } else {
                    "0/0"
                }
            }

            setOnLongClickListener { view ->
                val wv = view as? WebView ?: return@setOnLongClickListener false
                handleWebViewLongPress(wv)
            }

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUri = request?.url
                    val scheme = reqUri?.scheme
                    if (siteSettings.adBlockEnabled && (scheme == "http" || scheme == "https") && AdBlocker.isAdUrl(reqUri)) {
                        val tab = tabs.find { it.webView === view }
                        tab?.blockedAdsCount?.incrementAndGet()
                        return AdBlocker.createEmptyResponse()
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString() ?: return false
                    val tab = tabs.find { it.webView === view }
                    if (url.startsWith(INTERNAL_HOME_BASE)) {
                        if (view != null && tab != null) loadStartPage(view, tab)
                        return true
                    }
                    if (url.startsWith(INTERNAL_RETRY_URL)) {
                        val retry = tab?.failedUrl
                        if (!retry.isNullOrBlank()) {
                            loadUrlOrSearch(retry)
                        } else if (view != null && tab != null) {
                            loadStartPage(view, tab)
                        }
                        return true
                    }
                    if (siteSettings.httpsOnly && url.startsWith("http://")) {
                        view?.loadUrl(url.replaceFirst("http://", "https://"))
                        return true
                    }
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        return false
                    }
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        true
                    } catch (_: Exception) {
                        true
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    val tab = tabs.find { it.webView === view } ?: return
                    val isTranslateProxyUrl = url != null &&
                        (url.contains("translate.google.com") || url.contains(".translate.goog"))
                    if (!isTranslateProxyUrl) {
                        tab.isUsingWebProxy = false
                        tab.isTranslated = false
                    }
                    tab.isReaderMode = false
                    tab.blockedAdsCount.set(0)
                    if (url != null && url != INTERNAL_HOME_BASE && !url.startsWith("data:")) {
                        tab.url = url
                        tab.isOfflineErrorPage = false
                        if (siteSettings.adBlockEnabled && url.contains("youtube.com", ignoreCase = true)) {
                            AdBlocker.injectYouTubeEarlyBlocker(view)
                        }
                    }
                    if (tab === tabs.getOrNull(activeTabIndex)) {
                        if (url != null && url != INTERNAL_HOME_BASE && !url.startsWith("data:")) {
                            binding.nativeHomeScroll.visibility = View.GONE
                            binding.webViewContainer.visibility = View.VISIBLE
                        }
                        binding.progressBar.visibility = View.VISIBLE
                        updateNavButtons()
                        if (!binding.urlEditText.hasFocus()) {
                            val displayUrl = if (tab.url == DEFAULT_HOME_URL && !tab.isOfflineErrorPage) "" else tab.url
                            binding.urlEditText.setText(displayUrl)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val tab = tabs.find { it.webView === view } ?: return
                    if (url == INTERNAL_HOME_BASE || tab.url == DEFAULT_HOME_URL) {
                        if (tab === tabs.getOrNull(activeTabIndex)) {
                            binding.progressBar.visibility = View.GONE
                            updateNavButtons()
                        }
                        return
                    }
                    tab.title = view?.title?.takeIf { it.isNotBlank() } ?: (url ?: "Halaman")
                    if (url != null && !url.startsWith("data:")) tab.url = url
                    if (!tab.isIncognito && url != null && !tab.isOfflineErrorPage && !url.startsWith("data:")) {
                        storage.addHistory(url, tab.title)
                    }
                    if (siteSettings.adBlockEnabled) {
                        AdBlocker.injectCosmeticFilter(view)
                    }
                    if (siteSettings.preventAutoRefresh) {
                        view?.evaluateJavascript(
                            "(function(){if(window.__indoAntiRefresh)return;window.__indoAntiRefresh=true;var metas=document.querySelectorAll('meta[http-equiv=\"refresh\" i]');for(var i=0;i<metas.length;i++){metas[i].remove();}})();",
                            null
                        )
                    }
                    if (siteSettings.forceDarkWeb && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        view?.evaluateJavascript(
                            "(function(){if(!document.getElementById('__indo_dark_css')){var s=document.createElement('style');s.id='__indo_dark_css';s.textContent='html{filter:invert(1) hue-rotate(180deg);background:#121212;}img,video,picture,canvas{filter:invert(1) hue-rotate(180deg);}';(document.head||document.documentElement).appendChild(s);}})();",
                            null
                        )
                    }
                    if (siteSettings.autoTranslate && view != null && !tab.isUsingWebProxy && !tab.isTranslated && url != null && url.startsWith("http")) {
                        lifecycleScope.launch {
                            val res = translator.translatePageToIndonesian(view) {}
                            if (res is WebTranslator.Result.Success) {
                                tab.isTranslated = true
                            }
                        }
                    }
                    if (tab === tabs.getOrNull(activeTabIndex)) {
                        binding.progressBar.visibility = View.GONE
                        updateNavButtons()
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame != true) return
                    val failUrl = request.url?.toString() ?: return
                    if (failUrl.startsWith(INTERNAL_HOME_BASE) || failUrl.startsWith(INTERNAL_RETRY_URL)) return
                    val tab = tabs.find { it.webView === view } ?: return
                    tab.failedUrl = failUrl
                    tab.isOfflineErrorPage = true
                    val reason = error?.description?.toString() ?: "Koneksi terputus"
                    val offlineHtml = StartPageHelper.buildOfflinePageHtml(
                        failingUrl = failUrl,
                        reason = reason,
                        isDark = tab.isIncognito || siteSettings.forceDarkWeb,
                        autoRetry = siteSettings.autoRefreshOnline
                    )
                    view?.loadDataWithBaseURL(INTERNAL_HOME_BASE, offlineHtml, "text/html", "UTF-8", null)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (view === tabs.getOrNull(activeTabIndex)?.webView) {
                        binding.progressBar.progress = newProgress
                        if (newProgress == 100) binding.progressBar.visibility = View.GONE
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    super.onReceivedTitle(view, title)
                    val tab = tabs.find { it.webView === view } ?: return
                    if (!title.isNullOrBlank()) tab.title = title
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    return try {
                        val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        fileChooserLauncher.launch(intent)
                        true
                    } catch (_: Exception) {
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }

                override fun getDefaultVideoPoster(): Bitmap? {
                    return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null || customFullscreenView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customFullscreenView = view
                    customViewCallback = callback
                    binding.topBar.visibility = View.GONE
                    binding.bottomBar.visibility = View.GONE
                    binding.bottomDivider.visibility = View.GONE
                    binding.fullscreenContainer.addView(view)
                    binding.fullscreenContainer.visibility = View.VISIBLE
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    requestMediaAudioFocus()
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        hide(WindowInsetsCompat.Type.systemBars())
                        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    }
                }

                override fun onHideCustomView() {
                    exitFullscreenVideo()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun applySiteSettingsToWebView(webView: WebView, isIncognito: Boolean) {
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.isScrollbarFadingEnabled = true
        webView.scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        webView.isNestedScrollingEnabled = true
        webView.settings.apply {
            javaScriptEnabled = siteSettings.javaScriptEnabled
            domStorageEnabled = !isIncognito
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            offscreenPreRaster = true
            layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
            setNeedInitialFocus(false)
            blockNetworkImage = siteSettings.blockImages
            loadsImagesAutomatically = !siteSettings.blockImages
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            databaseEnabled = true
            setGeolocationEnabled(false)
            javaScriptCanOpenWindowsAutomatically = !siteSettings.blockPopups
            setSupportMultipleWindows(!siteSettings.blockPopups)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            userAgentString = if (siteSettings.desktopMode) {
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
            } else {
                null
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isAlgorithmicDarkeningAllowed = siteSettings.forceDarkWeb
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                forceDark = if (siteSettings.forceDarkWeb) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
            }
        }
        CookieManager.getInstance().setAcceptCookie(siteSettings.cookiesEnabled)
    }

    private fun setupControls() {
        binding.btnHome.setOnClickListener {
            currentTab.isUsingWebProxy = false
            currentTab.originalUrlBeforeProxy = null
            loadUrlOrSearch(currentHomeUrl())
        }

        fun submitUrlBar() {
            val input = binding.urlEditText.text.toString().trim()
            if (input.isNotEmpty()) {
                hideKeyboard()
                binding.urlEditText.clearFocus()
                binding.webViewContainer.requestFocus()
                loadUrlOrSearch(input)
            }
        }

        binding.urlEditText.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isAction) {
                submitUrlBar()
                true
            } else {
                false
            }
        }

        binding.urlEditText.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP) {
                submitUrlBar()
                true
            } else {
                false
            }
        }

        binding.btnTabs.setOnClickListener {
            showTabSwitcherDialog()
        }
        binding.btnTabs.setOnLongClickListener {
            val actions = arrayOf("Tab Baru", "Tab Samaran Baru", "Tutup Tab Ini")
            MaterialAlertDialogBuilder(this)
                .setTitle("Aksi Cepat Tab")
                .setItems(actions) { _, which ->
                    when (which) {
                        0 -> createNewTab(currentHomeUrl(), isIncognito = false)
                        1 -> createNewTab(currentHomeUrl(), isIncognito = true)
                        2 -> closeTab(activeTabIndex)
                    }
                }
                .show()
            true
        }
        binding.btnHome.setOnLongClickListener {
            showHomepageSettingsDialog()
            true
        }

        binding.btnMenu.setOnClickListener { anchor ->
            showChromeStyleMenu(anchor)
        }

        binding.btnNavBack.setOnClickListener {
            if (currentWebView.canGoBack()) currentWebView.goBack()
        }
        binding.btnNavForward.setOnClickListener {
            if (currentWebView.canGoForward()) currentWebView.goForward()
        }
        binding.btnNavNewTab.setOnClickListener {
            createNewTab(currentHomeUrl(), isIncognito = currentTab.isIncognito)
        }
        binding.btnNavRefresh.setOnClickListener {
            currentWebView.reload()
        }
        binding.btnNavRefresh.setOnLongClickListener {
            currentWebView.clearCache(true)
            currentWebView.reload()
            Toast.makeText(this, "Cache dibersihkan & halaman dimuat ulang", Toast.LENGTH_SHORT).show()
            true
        }
        binding.btnNavBack.setOnLongClickListener {
            showHistoryDialog()
            true
        }
        binding.btnNavForward.setOnLongClickListener {
            showRecentTabsDialog()
            true
        }
        binding.btnNavNewTab.setOnLongClickListener {
            createNewTab(currentHomeUrl(), isIncognito = true)
            Toast.makeText(this, "Membuka Tab Samaran baru", Toast.LENGTH_SHORT).show()
            true
        }
        binding.btnNavShare.setOnClickListener {
            shareCurrentPage()
        }

        fun submitNativeHomeSearch() {
            val query = binding.nativeHomeSearchInput.text.toString().trim()
            if (query.isNotEmpty()) {
                hideKeyboard()
                binding.nativeHomeSearchInput.setText("")
                loadUrlOrSearch(query)
            }
        }
        binding.nativeHomeSearchBtn.setOnClickListener { submitNativeHomeSearch() }
        binding.nativeHomeSearchInput.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isAction) {
                submitNativeHomeSearch()
                true
            } else {
                false
            }
        }
    }

    private fun updateNavButtons() {
        val wv = tabs.getOrNull(activeTabIndex)?.webView
        val canBack = wv?.canGoBack() == true
        val canFwd = wv?.canGoForward() == true
        binding.btnNavBack.isEnabled = canBack
        binding.btnNavBack.alpha = if (canBack) 1f else 0.35f
        binding.btnNavForward.isEnabled = canFwd
        binding.btnNavForward.alpha = if (canFwd) 1f else 0.35f
    }

    private fun updateTabUi() {
        val incognito = currentTab.isIncognito
        val isDarkUi = incognito || siteSettings.forceDarkWeb
        val barBg = if (isDarkUi) 0xFF202328.toInt() else 0xFFF6F8FC.toInt()
        val iconTint = if (isDarkUi) 0xFFE8EAED.toInt() else 0xFF444746.toInt()
        val dividerColor = if (isDarkUi) 0xFF32363E.toInt() else 0xFFE4E8F0.toInt()

        binding.btnTabs.text = tabs.size.toString()
        binding.btnTabs.setTextColor(iconTint)
        (binding.btnTabs.background?.mutate() as? android.graphics.drawable.GradientDrawable)
            ?.setStroke((2 * resources.displayMetrics.density).toInt(), iconTint)

        binding.btnHome.setColorFilter(iconTint)
        binding.btnMenu.setColorFilter(iconTint)
        binding.btnNavBack.setColorFilter(iconTint)
        binding.btnNavForward.setColorFilter(iconTint)
        binding.btnNavNewTab.setColorFilter(iconTint)
        binding.btnNavRefresh.setColorFilter(iconTint)
        binding.btnNavShare.setColorFilter(iconTint)

        binding.btnHome.visibility = if (siteSettings.showHomeButton) View.VISIBLE else View.GONE
        binding.incognitoBadge.visibility = if (incognito) View.VISIBLE else View.GONE
        binding.urlEditText.setText(if (currentTab.url == DEFAULT_HOME_URL) "" else currentTab.url)

        val urlBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 24f * resources.displayMetrics.density
            setColor(if (isDarkUi) 0xFF2E323A.toInt() else 0xFFFFFFFF.toInt())
            setStroke((1 * resources.displayMetrics.density).toInt(), if (isDarkUi) 0xFF3F4550.toInt() else 0xFFE1E6EF.toInt())
        }
        binding.urlEditText.background = urlBg
        binding.urlEditText.setTextColor(if (isDarkUi) 0xFFF1F3F4.toInt() else 0xFF1F1F1F.toInt())
        binding.urlEditText.setHintTextColor(if (isDarkUi) 0xFF9AA0A6.toInt() else 0xFF757575.toInt())

        binding.topBar.setBackgroundColor(barBg)
        binding.bottomBar.setBackgroundColor(barBg)
        binding.bottomDivider.setBackgroundColor(dividerColor)

        val isNativeHome = currentTab.url == DEFAULT_HOME_URL && !currentTab.isOfflineErrorPage
        binding.nativeHomeScroll.visibility = if (isNativeHome) View.VISIBLE else View.GONE
        binding.webViewContainer.visibility = if (isNativeHome) View.GONE else View.VISIBLE
        if (isNativeHome) {
            renderNativeHomeUi(incognito || siteSettings.forceDarkWeb)
        }

        @Suppress("DEPRECATION")
        window.statusBarColor = barBg
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !isDarkUi
        updateNavButtons()
    }

    private fun renderNativeHomeUi(isDark: Boolean) {
        val density = resources.displayMetrics.density
        val bg = if (isDark) 0xFF121417.toInt() else 0xFFF4F6FA.toInt()
        val cardBg = if (isDark) 0xFF1E2126.toInt() else 0xFFFFFFFF.toInt()
        val cardStroke = if (isDark) 0xFF32363E.toInt() else 0xFFE3E7EE.toInt()
        val textPrimary = if (isDark) 0xFFF1F3F4.toInt() else 0xFF1F1F1F.toInt()
        val textSub = if (isDark) 0xFF9AA0A6.toInt() else 0xFF5F6368.toInt()

        binding.nativeHomeScroll.setBackgroundColor(bg)
        binding.nativeHomeLogo.setTextColor(if (isDark) 0xFF8AB4F8.toInt() else 0xFF1A73E8.toInt())
        binding.nativeHomeSub.setTextColor(textSub)
        binding.nativeHomeQuickTitle.setTextColor(textSub)
        binding.nativeHomeBookmarkTitle.setTextColor(textSub)

        val searchBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 25f * density
            setColor(if (isDark) 0xFF282C34.toInt() else 0xFFFFFFFF.toInt())
            setStroke((1 * density).toInt(), cardStroke)
        }
        binding.nativeHomeSearchBox.background = searchBg
        binding.nativeHomeSearchInput.setTextColor(textPrimary)
        binding.nativeHomeSearchInput.setHintTextColor(textSub)

        fun buildTile(title: String, badgeText: String, badgeBg: Int, badgeFg: Int, targetUrl: String, isBookmark: Boolean = false): View {
            val tile = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                val padV = (14 * density).toInt()
                val padH = (8 * density).toInt()
                setPadding(padH, padV, padH, padV)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = 16f * density
                    setColor(cardBg)
                    setStroke((1 * density).toInt(), cardStroke)
                }
                isClickable = true
                isFocusable = true
                val outValue = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                foreground = androidx.core.content.ContextCompat.getDrawable(context, outValue.resourceId)
                layoutParams = android.widget.GridLayout.LayoutParams().apply {
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                    val m = (5 * density).toInt()
                    setMargins(m, m, m, m)
                }
                setOnClickListener { loadUrlOrSearch(targetUrl) }
                setOnLongClickListener {
                    val opts = mutableListOf("Buka di Tab Baru", "Buka di Tab Samaran", "Salin Tautan")
                    if (isBookmark) opts.add("Hapus dari Bookmark")
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(title)
                        .setItems(opts.toTypedArray()) { _, which ->
                            when (which) {
                                0 -> createNewTab(targetUrl, isIncognito = false)
                                1 -> createNewTab(targetUrl, isIncognito = true)
                                2 -> copyToClipboard("Tautan", targetUrl)
                                3 -> {
                                    storage.toggleBookmark(targetUrl, title)
                                    Toast.makeText(this@MainActivity, "Dihapus dari Bookmark", Toast.LENGTH_SHORT).show()
                                    renderNativeHomeUi(isDark)
                                }
                            }
                        }
                        .show()
                    true
                }
            }
            val badgeSize = (40 * density).toInt()
            val badge = TextView(this).apply {
                text = badgeText
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(badgeFg)
                gravity = android.view.Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(badgeBg)
                }
                layoutParams = android.widget.LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                    bottomMargin = (8 * density).toInt()
                }
            }
            val label = TextView(this).apply {
                text = title
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER
                setTextColor(textPrimary)
            }
            tile.addView(badge)
            tile.addView(label)
            return tile
        }

        binding.nativeHomeQuickGrid.removeAllViews()
        val quickLinks = listOf(
            Triple("Google", "https://www.google.com", "G"),
            Triple("YouTube", "https://m.youtube.com", "Y"),
            Triple("Wikipedia", "https://id.wikipedia.org", "W"),
            Triple("Kompas", "https://www.kompas.com", "K"),
            Triple("Detik", "https://www.detik.com", "D"),
            Triple("GitHub", "https://github.com", "GH")
        )
        quickLinks.forEach { (name, url, badge) ->
            val bBg = if (isDark) 0xFF28354A.toInt() else 0xFFE8F0FE.toInt()
            val bFg = if (isDark) 0xFF8AB4F8.toInt() else 0xFF1A73E8.toInt()
            binding.nativeHomeQuickGrid.addView(buildTile(name, badge, bBg, bFg, url))
        }

        val bookmarks = storage.getBookmarks()
        binding.nativeHomeBookmarkGrid.removeAllViews()
        if (bookmarks.isNotEmpty()) {
            binding.nativeHomeBookmarkTitle.visibility = View.VISIBLE
            binding.nativeHomeBookmarkGrid.visibility = View.VISIBLE
            val bmBg = if (isDark) 0xFF1F382B.toInt() else 0xFFE6F4EA.toInt()
            val bmFg = if (isDark) 0xFF81C995.toInt() else 0xFF137333.toInt()
            bookmarks.take(9).forEach { bm ->
                val initial = bm.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "★"
                binding.nativeHomeBookmarkGrid.addView(buildTile(bm.title, initial, bmBg, bmFg, bm.url, isBookmark = true))
            }
        } else {
            binding.nativeHomeBookmarkTitle.visibility = View.GONE
            binding.nativeHomeBookmarkGrid.visibility = View.GONE
        }
    }

    private fun showChromeStyleMenu(anchor: View) {
        val menuView = LayoutInflater.from(this).inflate(R.layout.popup_browser_menu, null)
        val density = resources.displayMetrics.density
        val maxMenuHeight = (resources.displayMetrics.heightPixels * 0.78f).toInt()
        menuView.measure(
            View.MeasureSpec.makeMeasureSpec((296 * density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxMenuHeight, View.MeasureSpec.AT_MOST)
        )
        val popupHeight = minOf(menuView.measuredHeight, maxMenuHeight)
        val popupWidth = (296 * density).toInt()
        val xOff = -(popupWidth - anchor.width).coerceAtLeast(0)
        val popup = PopupWindow(
            menuView,
            popupWidth,
            popupHeight,
            true
        ).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = 16f
            showAsDropDown(anchor, xOff, 8)
        }

        val btnBack = menuView.findViewById<ImageButton>(R.id.menuBtnBack)
        val btnForward = menuView.findViewById<ImageButton>(R.id.menuBtnForward)
        val btnBookmark = menuView.findViewById<ImageButton>(R.id.menuBtnBookmark)
        val btnDownloadPage = menuView.findViewById<ImageButton>(R.id.menuBtnDownload)
        val btnRefresh = menuView.findViewById<ImageButton>(R.id.menuBtnRefresh)

        btnBack.isEnabled = currentWebView.canGoBack()
        btnBack.alpha = if (btnBack.isEnabled) 1f else 0.35f
        btnBack.setOnClickListener {
            popup.dismiss()
            if (currentWebView.canGoBack()) currentWebView.goBack()
        }

        btnForward.isEnabled = currentWebView.canGoForward()
        btnForward.alpha = if (btnForward.isEnabled) 1f else 0.35f
        btnForward.setOnClickListener {
            popup.dismiss()
            if (currentWebView.canGoForward()) currentWebView.goForward()
        }

        val currentUrl = currentWebView.url ?: currentTab.url
        val isInternal = isInternalUrl(currentUrl)
        val bookmarked = !isInternal && storage.isBookmarked(currentUrl)
        btnBookmark.setImageResource(if (bookmarked) R.drawable.ic_star_filled else R.drawable.ic_star_outline)
        btnBookmark.setOnClickListener {
            if (isInternal) {
                Toast.makeText(this, "Halaman internal tidak dapat disimpan ke Bookmark", Toast.LENGTH_SHORT).show()
                popup.dismiss()
                return@setOnClickListener
            }
            val added = storage.toggleBookmark(currentUrl, currentTab.title)
            Toast.makeText(
                this,
                if (added) "Ditambahkan ke Bookmark" else "Dihapus dari Bookmark",
                Toast.LENGTH_SHORT
            ).show()
            popup.dismiss()
        }

        btnDownloadPage.setOnClickListener {
            popup.dismiss()
            handleMediaOrPageDownload(currentUrl)
        }

        btnRefresh.setOnClickListener {
            popup.dismiss()
            currentWebView.reload()
        }

        menuView.findViewById<View>(R.id.itemNewTab).setOnClickListener {
            popup.dismiss()
            createNewTab(currentHomeUrl(), isIncognito = false)
        }
        menuView.findViewById<View>(R.id.itemNewIncognito).setOnClickListener {
            popup.dismiss()
            createNewTab("https://www.google.com", isIncognito = true)
        }
        menuView.findViewById<View>(R.id.itemAddToGroup).setOnClickListener {
            popup.dismiss()
            showAddToGroupDialog()
        }
        menuView.findViewById<View>(R.id.itemHistory).setOnClickListener {
            popup.dismiss()
            showHistoryDialog()
        }
        menuView.findViewById<View>(R.id.itemClearData).setOnClickListener {
            popup.dismiss()
            showClearBrowsingDataDialog()
        }
        val adBlockLabel = menuView.findViewById<TextView>(R.id.labelAdBlock)
        adBlockLabel.text = if (siteSettings.adBlockEnabled) {
            "Blokir iklan (Aktif • ${currentTab.blockedAdsCount.get()})"
        } else {
            "Blokir iklan (Nonaktif)"
        }
        menuView.findViewById<View>(R.id.itemAdBlock).setOnClickListener {
            popup.dismiss()
            siteSettings.adBlockEnabled = !siteSettings.adBlockEnabled
            storage.saveSiteSettings(siteSettings)
            Toast.makeText(
                this,
                if (siteSettings.adBlockEnabled) "Blokir iklan diaktifkan" else "Blokir iklan dinonaktifkan",
                Toast.LENGTH_SHORT
            ).show()
            currentWebView.reload()
        }
        val forceDarkLabel = menuView.findViewById<TextView>(R.id.labelForceDark)
        forceDarkLabel.text = if (siteSettings.forceDarkWeb) "Mode gelap web (Aktif)" else "Mode gelap web (Nonaktif)"
        menuView.findViewById<View>(R.id.itemForceDark).setOnClickListener {
            popup.dismiss()
            siteSettings.forceDarkWeb = !siteSettings.forceDarkWeb
            storage.saveSiteSettings(siteSettings)
            tabs.forEach { tab ->
                tab.webView?.let { applySiteSettingsToWebView(it, tab.isIncognito) }
            }
            Toast.makeText(
                this,
                if (siteSettings.forceDarkWeb) "Mode gelap web diaktifkan" else "Mode gelap web dinonaktifkan",
                Toast.LENGTH_SHORT
            ).show()
            updateTabUi()
            currentWebView.reload()
        }

        val blockImagesLabel = menuView.findViewById<TextView>(R.id.labelBlockImages)
        blockImagesLabel.text = if (siteSettings.blockImages) {
            "Blokir gambar (Aktif)"
        } else {
            "Blokir gambar (Nonaktif)"
        }
        menuView.findViewById<View>(R.id.itemBlockImages).setOnClickListener {
            popup.dismiss()
            siteSettings.blockImages = !siteSettings.blockImages
            storage.saveSiteSettings(siteSettings)
            tabs.forEach { tab ->
                tab.webView?.let { applySiteSettingsToWebView(it, tab.isIncognito) }
            }
            Toast.makeText(
                this,
                if (siteSettings.blockImages) "Blokir gambar diaktifkan" else "Blokir gambar dinonaktifkan",
                Toast.LENGTH_SHORT
            ).show()
            currentWebView.reload()
        }
        menuView.findViewById<View>(R.id.itemSiteControls).setOnClickListener {
            popup.dismiss()
            showSiteControlsDialog()
        }
        menuView.findViewById<View>(R.id.itemDownloads).setOnClickListener {
            popup.dismiss()
            showDownloadsDialog()
        }
        menuView.findViewById<View>(R.id.itemBookmarks).setOnClickListener {
            popup.dismiss()
            showBookmarksDialog()
        }
        menuView.findViewById<View>(R.id.itemRecentTabs).setOnClickListener {
            popup.dismiss()
            showRecentTabsDialog()
        }
        menuView.findViewById<View>(R.id.itemShare).setOnClickListener {
            popup.dismiss()
            shareCurrentPage()
        }
        menuView.findViewById<View>(R.id.itemFindInPage).setOnClickListener {
            popup.dismiss()
            openFindInPage()
        }

        val translateLabel = menuView.findViewById<TextView>(R.id.labelTranslate)
        translateLabel.text = if (currentTab.isTranslated) "Kembalikan ke Bahasa Asli" else "Terjemahkan ke Indonesia..."
        menuView.findViewById<View>(R.id.itemTranslate).setOnClickListener {
            popup.dismiss()
            handleTranslateAction()
        }

        val readerLabel = menuView.findViewById<TextView>(R.id.labelReaderMode)
        readerLabel.text = if (currentTab.isReaderMode) "Keluar dari Mode Baca" else "Tampilkan Mode Baca"
        menuView.findViewById<View>(R.id.itemReaderMode).setOnClickListener {
            popup.dismiss()
            val targetEnable = !currentTab.isReaderMode
            ReaderModeHelper.toggleReaderMode(currentWebView, targetEnable) { active ->
                currentTab.isReaderMode = active
            }
        }

        val checkDesktop = menuView.findViewById<CheckBox>(R.id.checkDesktopMode)
        checkDesktop.isChecked = siteSettings.desktopMode
        menuView.findViewById<View>(R.id.itemDesktopMode).setOnClickListener {
            popup.dismiss()
            siteSettings.desktopMode = !siteSettings.desktopMode
            storage.saveSiteSettings(siteSettings)
            tabs.forEach { tab ->
                tab.webView?.let { applySiteSettingsToWebView(it, tab.isIncognito) }
            }
            Toast.makeText(
                this,
                if (siteSettings.desktopMode) "Situs desktop diaktifkan" else "Situs desktop dinonaktifkan",
                Toast.LENGTH_SHORT
            ).show()
            currentWebView.reload()
        }

        menuView.findViewById<View>(R.id.itemShortcut).setOnClickListener {
            popup.dismiss()
            createHomeScreenShortcut()
        }

        menuView.findViewById<View>(R.id.itemSettings).setOnClickListener {
            popup.dismiss()
            showSettingsDialog()
        }
    }

    // --- Helper Kartu UI Modern untuk Dialog ---
    private fun createRoundedCard(bgColor: Int, strokeColor: Int, radiusDp: Float = 14f): android.graphics.drawable.GradientDrawable {
        val d = resources.displayMetrics.density
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * d
            setColor(bgColor)
            setStroke((1 * d).toInt(), strokeColor)
        }
    }

    private fun buildBadgeView(label: String, bgColor: Int, textColor: Int, sizeDp: Int = 36): TextView {
        val d = resources.displayMetrics.density
        val sz = (sizeDp * d).toInt()
        return TextView(this).apply {
            text = label
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(textColor)
            gravity = android.view.Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 10f * d
                setColor(bgColor)
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = (12 * d).toInt()
            }
        }
    }

    private fun makeSmallDialogButton(label: String, bgColor: Int? = null, txtColor: Int? = null, onClick: () -> Unit): com.google.android.material.button.MaterialButton {
        val d = resources.displayMetrics.density
        return com.google.android.material.button.MaterialButton(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            minHeight = (32 * d).toInt()
            minimumHeight = (32 * d).toInt()
            minWidth = 0
            minimumWidth = 0
            setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
            cornerRadius = (16 * d).toInt()
            if (bgColor != null) setBackgroundColor(bgColor)
            if (txtColor != null) setTextColor(txtColor)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                (32 * d).toInt()
            ).apply {
                marginEnd = (6 * d).toInt()
            }
            setOnClickListener { onClick() }
        }
    }

    // --- Tab Switcher & Grup Tab ---
    private fun showTabSwitcherDialog() {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, (8 * d).toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Daftar Tab (${tabs.size})")
            .setView(scroll)
            .setPositiveButton("+ Tab Baru") { _, _ ->
                createNewTab(currentHomeUrl(), isIncognito = false)
            }
            .setNeutralButton("Tab Samaran") { _, _ ->
                createNewTab(currentHomeUrl(), isIncognito = true)
            }
            .setNegativeButton("Tutup", null)
            .create()

        tabs.forEachIndexed { idx, tab ->
            val isActive = idx == activeTabIndex
            val cardBg = when {
                tab.isIncognito -> 0xFF23272E.toInt()
                isActive -> 0xFFEBF3FE.toInt()
                else -> 0xFFF8FAFC.toInt()
            }
            val stroke = if (isActive) 0xFF1A73E8.toInt() else if (tab.isIncognito) 0xFF3A404B.toInt() else 0xFFE2E8F0.toInt()
            val titleColor = if (tab.isIncognito) 0xFFF1F3F4.toInt() else 0xFF1E293B.toInt()
            val subColor = if (tab.isIncognito) 0xFF9AA0A6.toInt() else 0xFF64748B.toInt()

            val card = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((12 * d).toInt(), (10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt())
                background = createRoundedCard(cardBg, stroke)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
                setOnClickListener {
                    dialog.dismiss()
                    switchToTab(idx)
                }
            }
            val badgeBg = if (tab.isIncognito) 0xFF3B3F46.toInt() else if (isActive) 0xFF1A73E8.toInt() else 0xFFE2E8F0.toInt()
            val badgeFg = if (tab.isIncognito || isActive) 0xFFFFFFFF.toInt() else 0xFF334155.toInt()
            val badgeTxt = if (tab.isIncognito) "S" else (idx + 1).toString()
            card.addView(buildBadgeView(badgeTxt, badgeBg, badgeFg, 34))

            val textCol = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val groupTag = tab.groupName?.let { " • $it" } ?: ""
            val activeTag = if (isActive) " (Aktif)" else ""
            textCol.addView(TextView(this).apply {
                text = "${tab.title}$activeTag"
                textSize = 13.5f
                setTypeface(null, if (isActive) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setTextColor(titleColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = "${tab.url}$groupTag"
                textSize = 11f
                setTextColor(subColor)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            card.addView(textCol)

            card.addView(ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                setColorFilter(subColor)
                layoutParams = android.widget.LinearLayout.LayoutParams((32 * d).toInt(), (32 * d).toInt())
                setOnClickListener {
                    dialog.dismiss()
                    closeTab(idx)
                }
            })
            container.addView(card)
        }
        dialog.show()
    }

    private fun showAddToGroupDialog() {
        val input = EditText(this).apply {
            hint = "Nama grup (misal: Kerja, Berita, Riset)"
            setText(currentTab.groupName ?: "")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Tambahkan Tab ke Grup Baru")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val name = input.text.toString().trim()
                currentTab.groupName = name.ifEmpty { null }
                Toast.makeText(
                    this,
                    if (name.isEmpty()) "Tab dihapus dari grup" else "Tab dimasukkan ke grup '$name'",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // --- Histori ---
    private fun showHistoryDialog() {
        val items = storage.getHistory()
        if (items.isEmpty()) {
            Toast.makeText(this, "Histori penjelajahan kosong", Toast.LENGTH_SHORT).show()
            return
        }
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val df = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, (8 * d).toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Histori (${items.size})")
            .setView(scroll)
            .setNeutralButton("Hapus Semua") { _, _ ->
                storage.clearHistory()
                Toast.makeText(this, "Histori dihapus", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Tutup", null)
            .create()

        items.take(60).forEach { item ->
            val card = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
                background = createRoundedCard(0xFFF8FAFC.toInt(), 0xFFE2E8F0.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
                setOnClickListener {
                    dialog.dismiss()
                    loadUrlOrSearch(item.url)
                }
                setOnLongClickListener {
                    showLinkImageContextDialog(item.url, null)
                    true
                }
            }
            val initial = item.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "W"
            card.addView(buildBadgeView(initial, 0xFFE8F0FE.toInt(), 0xFF1A73E8.toInt(), 34))
            val textCol = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = item.title
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(0xFF1E293B.toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = "${df.format(Date(item.timestamp))} • ${item.url}"
                textSize = 11f
                setTextColor(0xFF64748B.toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            card.addView(textCol)
            container.addView(card)
        }
        dialog.show()
    }

    // --- Hapus Data Penjelajahan ---
    private fun showClearBrowsingDataDialog() {
        val options = arrayOf("Histori penjelajahan", "Cookie dan data situs", "Gambar dan file cache")
        val checked = booleanArrayOf(true, true, true)

        MaterialAlertDialogBuilder(this)
            .setTitle("Hapus data penjelajahan")
            .setMultiChoiceItems(options, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Hapus Data") { _, _ ->
                if (checked[0]) storage.clearHistory()
                if (checked[1]) {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                    WebStorage.getInstance().deleteAllData()
                }
                if (checked[2]) {
                    tabs.forEach { it.webView?.clearCache(true) }
                }
                Toast.makeText(this, "Data penjelajahan berhasil dihapus", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // --- Setelan & Halaman Beranda (seperti Chrome) ---
    private fun showSettingsDialog() {
        val homeStatus = if (siteSettings.showHomeButton) {
            "Aktif (${siteSettings.homeUrl})"
        } else {
            "Nonaktif"
        }
        val autoRefreshLabel = if (siteSettings.autoRefreshOnline) "Aktif" else "Nonaktif"
        val preventLabel = if (siteSettings.preventAutoRefresh) "Aktif" else "Nonaktif"
        val items = arrayOf(
            "Halaman beranda\n$homeStatus",
            "Cegah halaman refresh otomatis ($preventLabel)",
            "Refresh otomatis saat online ($autoRefreshLabel)",
            "Kontrol situs (JavaScript, Cookie, Iklan, Gambar, HTTPS)",
            "Hapus data penjelajahan"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Setelan")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showHomepageSettingsDialog()
                    1 -> {
                        siteSettings.preventAutoRefresh = !siteSettings.preventAutoRefresh
                        storage.saveSiteSettings(siteSettings)
                        Toast.makeText(
                            this,
                            if (siteSettings.preventAutoRefresh) "Pencegahan refresh otomatis aktif" else "Pencegahan refresh otomatis nonaktif",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    2 -> {
                        siteSettings.autoRefreshOnline = !siteSettings.autoRefreshOnline
                        storage.saveSiteSettings(siteSettings)
                        Toast.makeText(
                            this,
                            if (siteSettings.autoRefreshOnline) "Refresh otomatis diaktifkan" else "Refresh otomatis dinonaktifkan",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    3 -> showSiteControlsDialog()
                    4 -> showClearBrowsingDataDialog()
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showHomepageSettingsDialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val switchShowHome = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Tampilkan tombol Beranda"
            isChecked = siteSettings.showHomeButton
        }
        val label = TextView(this).apply {
            text = "Alamat Halaman Beranda:"
            setPadding(0, (12 * density).toInt(), 0, (4 * density).toInt())
        }
        val inputUrl = EditText(this).apply {
            hint = DEFAULT_HOME_URL
            setText(siteSettings.homeUrl)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        layout.addView(switchShowHome)
        layout.addView(label)
        layout.addView(inputUrl)

        MaterialAlertDialogBuilder(this)
            .setTitle("Halaman Beranda")
            .setView(layout)
            .setPositiveButton("Simpan") { _, _ ->
                var entered = inputUrl.text.toString().trim()
                if (entered.isEmpty()) entered = DEFAULT_HOME_URL
                if (entered != DEFAULT_HOME_URL && !entered.startsWith("http://") && !entered.startsWith("https://")) {
                    entered = "https://$entered"
                }
                siteSettings.showHomeButton = switchShowHome.isChecked
                siteSettings.homeUrl = entered
                storage.saveSiteSettings(siteSettings)
                updateTabUi()
                Toast.makeText(this, "Halaman beranda disimpan", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Reset Default") { _, _ ->
                siteSettings.showHomeButton = true
                siteSettings.homeUrl = DEFAULT_HOME_URL
                storage.saveSiteSettings(siteSettings)
                updateTabUi()
                Toast.makeText(this, "Halaman beranda direset ke Beranda", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // --- Kontrol Situs ---
    private fun showSiteControlsDialog() {
        val options = arrayOf(
            "Aktifkan JavaScript",
            "Mode Situs Desktop",
            "Izinkan Cookie",
            "Blokir Pop-up",
            "Blokir Iklan",
            "Blokir Gambar",
            "Mode Gelap Web",
            "Terjemah Otomatis ke Indonesia",
            "Mode HTTPS-Only",
            "Refresh Otomatis saat Online",
            "Cegah Halaman Refresh Otomatis"
        )
        val checked = booleanArrayOf(
            siteSettings.javaScriptEnabled,
            siteSettings.desktopMode,
            siteSettings.cookiesEnabled,
            siteSettings.blockPopups,
            siteSettings.adBlockEnabled,
            siteSettings.blockImages,
            siteSettings.forceDarkWeb,
            siteSettings.autoTranslate,
            siteSettings.httpsOnly,
            siteSettings.autoRefreshOnline,
            siteSettings.preventAutoRefresh
        )

        MaterialAlertDialogBuilder(this)
            .setTitle("Kontrol Situs")
            .setMultiChoiceItems(options, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Terapkan") { _, _ ->
                siteSettings = siteSettings.copy(
                    javaScriptEnabled = checked[0],
                    desktopMode = checked[1],
                    cookiesEnabled = checked[2],
                    blockPopups = checked[3],
                    adBlockEnabled = checked[4],
                    blockImages = checked[5],
                    forceDarkWeb = checked[6],
                    autoTranslate = checked[7],
                    httpsOnly = checked[8],
                    autoRefreshOnline = checked[9],
                    preventAutoRefresh = checked[10]
                )
                storage.saveSiteSettings(siteSettings)
                tabs.forEach { tab ->
                    tab.webView?.let { applySiteSettingsToWebView(it, tab.isIncognito) }
                }
                updateTabUi()
                currentWebView.reload()
                Toast.makeText(this, "Pengaturan situs diterapkan", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // --- Download (Halaman, MP4, & Audio M4A) ---
    private fun handleMediaOrPageDownload(currentUrl: String) {
        if (!currentUrl.startsWith("http://") && !currentUrl.startsWith("https://")) {
            Toast.makeText(this, "URL tidak dapat diunduh", Toast.LENGTH_SHORT).show()
            return
        }
        val js = "(function(){var out={title:(document.title||'media').replace(' - YouTube','').trim(),options:[]};var seen={};var resTokens=['4320p','2160p','1440p','1080p','720p','540p','480p','360p','240p','144p','3840x2160','2560x1440','1920x1080','1280x720','854x480','640x360','426x240','fullhd','fhd','uhd','4k','2k','hd','sd'];function normRes(s){if(!s)return '';var t=String(s).trim().toLowerCase();var num=parseInt(t,10);if(String(num)===t&&num>=144&&num<=4320)return num+'p';for(var i=0;i<resTokens.length;i++){var tk=resTokens[i];if(t.indexOf(tk)!==-1){if(tk==='3840x2160'||tk==='uhd'||tk==='4k')return '2160p (4K)';if(tk==='2560x1440'||tk==='2k')return '1440p (2K)';if(tk==='1920x1080'||tk==='fullhd'||tk==='fhd')return '1080p';if(tk==='1280x720')return '720p';if(tk==='854x480')return '480p';if(tk==='640x360')return '360p';if(tk==='426x240')return '240p';if(tk==='hd')return 'HD';if(tk==='sd')return 'SD';return tk;}}return '';}function findRes(el,u){if(el){var attrs=['data-resolution','data-quality','data-res','data-label','label','size','res','title','aria-label'];for(var i=0;i<attrs.length;i++){var val=el.getAttribute&&el.getAttribute(attrs[i]);var r=normRes(val);if(r)return r;}var txt=(el.innerText||el.textContent||'').trim();if(txt&&txt.length<=40){var rt=normRes(txt);if(rt)return rt;}}if(u){var lu=String(u).toLowerCase();var r2=normRes(lu);if(r2)return r2;}return '';}function fmtSize(b){var n=parseInt(b,10);if(!n||n<=0)return '';if(n>=1048576)return (n/1048576).toFixed(1)+' MB';return Math.round(n/1024)+' KB';}function resRank(r){if(!r)return 0;var s=String(r).toLowerCase();if(s.indexOf('4320')!==-1)return 4320;if(s.indexOf('2160')!==-1||s.indexOf('4k')!==-1)return 2160;if(s.indexOf('1440')!==-1||s.indexOf('2k')!==-1)return 1440;if(s.indexOf('1080')!==-1)return 1080;if(s.indexOf('720')!==-1||s==='hd')return 720;if(s.indexOf('540')!==-1)return 540;if(s.indexOf('480')!==-1||s==='sd')return 480;if(s.indexOf('360')!==-1)return 360;if(s.indexOf('240')!==-1)return 240;if(s.indexOf('144')!==-1)return 144;return 1;}function addOpt(label,ext,u,tag,kind,rank){if(!u||u.indexOf('http')!==0||seen[u]||out.options.length>=25)return;seen[u]=1;out.options.push({label:label,ext:ext,url:u,tag:tag||'',kind:kind||3,rank:rank||0});}function guessExt(u,def){var p=u.split('?')[0].split('#')[0].toLowerCase();var exts=['mp4','mp3','m4a','webm','ogg','wav','flac','aac'];for(var k=0;k<exts.length;k++){if(p.endsWith('.'+exts[k]))return exts[k];}return def;}var pr=window.__indoLastPlayerResp||window.ytInitialPlayerResponse;if(pr&&pr.streamingData){if(pr.videoDetails&&pr.videoDetails.title){out.title=pr.videoDetails.title;}var sd=pr.streamingData;var fmts=(sd.formats||[]).concat(sd.adaptiveFormats||[]);for(var i=0;i<fmts.length;i++){var f=fmts[i];if(!f||!f.url)continue;var mt=(f.mimeType||'').toLowerCase();var sz=fmtSize(f.contentLength);if(mt.indexOf('audio/mp4')===0){var br=f.bitrate?Math.round(f.bitrate/1000):0;var kbps=br?br+' kbps':'M4A';var lbl='Audio M4A • '+kbps+(sz?' • '+sz:'');addOpt(lbl,'m4a',f.url,br?br+'kbps':'audio',2,br);}else if(mt.indexOf('video/mp4')===0&&f.audioQuality){var ql=f.qualityLabel||(f.height?f.height+'p':'');var fps=(f.fps&&f.fps>=50)?(' '+f.fps+'fps'):'';var tag=ql?ql.replace(' ',''):(f.height?f.height+'p':'mp4');var lbl='Video MP4'+(ql?' • '+ql+fps:' • MP4')+(sz?' • '+sz:'');addOpt(lbl,'mp4',f.url,tag,1,resRank(ql||(f.height?f.height+'p':'')));}}}var vids=document.querySelectorAll('video');var anonVid=0;for(var i=0;i<vids.length;i++){var v=vids[i];var vDim=(v.videoWidth>0&&v.videoHeight>0)?(v.videoHeight+'p ('+v.videoWidth+'x'+v.videoHeight+')'):'';var vTag=(v.videoHeight>0)?(v.videoHeight+'p'):'';if(v.currentSrc){var ex=guessExt(v.currentSrc,'mp4');var r=findRes(v,v.currentSrc)||vDim;var tg=vTag||findRes(v,v.currentSrc);if(!r){anonVid++;r='Pilihan #'+anonVid;}addOpt('Video '+ex.toUpperCase()+' • '+r,ex,v.currentSrc,tg,1,resRank(r));}if(v.src){var ex=guessExt(v.src,'mp4');var r=findRes(v,v.src)||vDim;var tg=vTag||findRes(v,v.src);if(!r){anonVid++;r='Pilihan #'+anonVid;}addOpt('Video '+ex.toUpperCase()+' • '+r,ex,v.src,tg,1,resRank(r));}var vs=v.querySelectorAll('source[src]');for(var j=0;j<vs.length;j++){var s=vs[j].src;var ex=guessExt(s,'mp4');var r=findRes(vs[j],s)||vDim;var tg=findRes(vs[j],s)||vTag;if(!r){anonVid++;r='Pilihan #'+anonVid;}addOpt('Video '+ex.toUpperCase()+' • '+r,ex,s,tg,1,resRank(r));}}var auds=document.querySelectorAll('audio');var anonAud=0;for(var i=0;i<auds.length;i++){var a=auds[i];if(a.currentSrc){var ex=guessExt(a.currentSrc,'mp3');anonAud++;addOpt('Audio '+ex.toUpperCase()+' • Pilihan #'+anonAud,ex,a.currentSrc,'',2,0);}if(a.src){var ex=guessExt(a.src,'mp3');anonAud++;addOpt('Audio '+ex.toUpperCase()+' • Pilihan #'+anonAud,ex,a.src,'',2,0);}var as=a.querySelectorAll('source[src]');for(var j=0;j<as.length;j++){var s=as[j].src;var ex=guessExt(s,'mp3');var lblAttr=as[j].getAttribute('label')||as[j].getAttribute('title')||'';anonAud++;addOpt('Audio '+ex.toUpperCase()+' • '+(lblAttr||'Pilihan #'+anonAud),ex,s,'',2,0);}}var links=document.querySelectorAll('a[href]');for(var i=0;i<links.length;i++){var h=links[i].href;if(!h||h.indexOf('http')!==0)continue;var hp=h.split('?')[0].split('#')[0].toLowerCase();var exts=['mp4','mp3','m4a','webm','ogg','wav','flac','aac','apk','zip','rar','7z','pdf','doc','docx','xls','xlsx','ppt','pptx','txt','csv','json','iso','exe','bin','jpg','jpeg','png','webp','gif'];for(var k=0;k<exts.length;k++){if(hp.endsWith('.'+exts[k])){var e=exts[k];var isAud=(e==='mp3'||e==='m4a'||e==='ogg'||e==='wav'||e==='flac'||e==='aac');var isVid=(e==='mp4'||e==='webm');var isImg=(e==='jpg'||e==='jpeg'||e==='png'||e==='webp'||e==='gif');var cat=isAud?'Audio ':isVid?'Video ':isImg?'Gambar ':'File ';var r=(isVid?findRes(links[i],h):'');var nm=(links[i].innerText||links[i].getAttribute('title')||links[i].getAttribute('aria-label')||'').trim();var lbl=cat+e.toUpperCase()+(r?' • '+r:'')+(nm&&nm.toLowerCase().indexOf((r||'__').toLowerCase())===-1?' • '+nm.substring(0,22):'');addOpt(lbl,e,h,r,isVid?1:isAud?2:3,resRank(r));break;}}}out.options.sort(function(a,b){if(a.kind!==b.kind)return a.kind-b.kind;return b.rank-a.rank;});return JSON.stringify(out);})();"
        currentWebView.evaluateJavascript(js) { raw ->
            try {
                val cleaned = raw?.trim() ?: "{}"
                val jsonStr = org.json.JSONTokener(cleaned).nextValue() as? String ?: cleaned
                val obj = org.json.JSONObject(jsonStr)
                val title = obj.optString("title", "media")
                    .replace(Regex("[^A-Za-z0-9 _.-]"), "_")
                    .trim()
                    .take(60)
                    .ifBlank { "media_${System.currentTimeMillis()}" }
                val arr = obj.optJSONArray("options")
                if (arr != null && arr.length() > 0) {
                    val labels = ArrayList<String>(arr.length() + 1)
                    val items = ArrayList<org.json.JSONObject>(arr.length())
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        labels.add(item.getString("label"))
                        items.add(item)
                    }
                    labels.add("Simpan Halaman HTML")
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Unduh Media: $title")
                        .setItems(labels.toTypedArray()) { _, which ->
                            if (which < items.size) {
                                val item = items[which]
                                val ext = item.getString("ext")
                                val streamUrl = item.getString("url")
                                val rawTag = item.optString("tag", "")
                                val safeTag = sanitizeFileName(rawTag).replace(" ", "_").replace("(", "").replace(")", "").take(16)
                                requestNotificationPermissionIfNeeded()
                                val fileName = if (rawTag.isNotBlank()) "${title}_${safeTag}.$ext" else "$title.$ext"
                                downloader.startNew(fileName, streamUrl, currentWebView.settings.userAgentString, referer = currentUrl)
                                Toast.makeText(this, "Mengunduh $fileName...", Toast.LENGTH_SHORT).show()
                            } else {
                                saveCurrentPageOrDownload(currentUrl)
                            }
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                } else if (currentUrl.contains("youtube.com", ignoreCase = true) && currentUrl.contains("watch")) {
                    Toast.makeText(
                        this,
                        "Stream langsung terenkripsi pada video ini; menyimpan halaman...",
                        Toast.LENGTH_SHORT
                    ).show()
                    saveCurrentPageOrDownload(currentUrl)
                } else {
                    saveCurrentPageOrDownload(currentUrl)
                }
            } catch (_: Exception) {
                saveCurrentPageOrDownload(currentUrl)
            }
        }
    }

    private fun saveCurrentPageOrDownload(url: String) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            startSystemDownload(url, currentWebView.settings.userAgentString, null, "text/html")
        } else {
            Toast.makeText(this, "URL tidak dapat diunduh", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun sanitizeFileName(name: String): String {
        val badChars = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        val cleaned = buildString(name.length) {
            for (c in name.trim()) {
                append(if (c in badChars) '_' else c)
            }
        }
        return cleaned.ifBlank { "unduhan_${System.currentTimeMillis()}.bin" }
    }

    private fun resolveDownloadFileName(url: String, contentDisposition: String?, mimeType: String?): String {
        if (!contentDisposition.isNullOrBlank()) {
            val lowerDisp = contentDisposition.lowercase()
            if (lowerDisp.contains("filename*=utf-8''")) {
                val idx = lowerDisp.indexOf("filename*=utf-8''") + "filename*=utf-8''".length
                val part = contentDisposition.substring(idx).substringBefore(';').trim()
                val decoded = runCatching { java.net.URLDecoder.decode(part, "UTF-8") }.getOrNull()
                if (!decoded.isNullOrBlank()) return sanitizeFileName(decoded)
            }
            if (lowerDisp.contains("filename=")) {
                val idx = lowerDisp.indexOf("filename=") + "filename=".length
                val part = contentDisposition.substring(idx).substringBefore(';').trim().trim('"')
                if (part.isNotBlank()) return sanitizeFileName(part)
            }
        }
        val pathName = runCatching {
            Uri.parse(url).lastPathSegment?.substringBefore('?')?.substringBefore('#')
        }.getOrNull()
        if (!pathName.isNullOrBlank() && pathName.contains('.') && pathName.length <= 120) {
            return sanitizeFileName(pathName)
        }
        return sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, mimeType))
    }

    private fun startSystemDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        requestNotificationPermissionIfNeeded()
        val fileName = resolveDownloadFileName(url, contentDisposition, mimeType)
        if (url.startsWith("data:")) {
            downloader.saveBase64Download(fileName, url, mimeType)
            Toast.makeText(this, "Menyimpan $fileName ke Download...", Toast.LENGTH_SHORT).show()
            return
        }
        if (url.startsWith("blob:")) {
            val safeName = org.json.JSONObject.quote(fileName)
            val safeUrl = org.json.JSONObject.quote(url)
            val js = "(function(){fetch($safeUrl).then(function(r){return r.blob();}).then(function(b){var rd=new FileReader();rd.onloadend=function(){if(window.IndoBlobBridge){window.IndoBlobBridge.onBlobDownloaded(rd.result,$safeName,b.type||'');}};rd.readAsDataURL(b);});})();"
            currentWebView.evaluateJavascript(js, null)
            return
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "Tipe tautan unduhan ini tidak didukung", Toast.LENGTH_SHORT).show()
            return
        }
        downloader.startNew(fileName, url, userAgent, referer = tabs.getOrNull(activeTabIndex)?.url)
        Toast.makeText(this, "Mengunduh $fileName (mendukung jeda & lanjutkan)", Toast.LENGTH_SHORT).show()
    }

    private fun openDownloadedFile(uriString: String, fileName: String) {
        try {
            val uri = Uri.parse(uriString)
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Buka $fileName"))
        } catch (_: Exception) {
            openSystemDownloadsFolder()
        }
    }

    private fun shareDownloadedFile(uriString: String, fileName: String) {
        try {
            val uri = Uri.parse(uriString)
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Bagikan $fileName"))
        } catch (_: Exception) {
            Toast.makeText(this, "Gagal membagikan file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSystemDownloadsFolder() {
        try {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Aplikasi pengelola unduhan tidak ditemukan", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "?"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.getDefault(), "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.getDefault(), "%.2f MB", mb)
    }

    private fun showDownloadsDialog() {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, (8 * d).toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }

        fun renderList() {
            container.removeAllViews()
            val items = downloader.getAll()
            if (items.isEmpty()) {
                val emptyBox = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                    setPadding(pad, (28 * d).toInt(), pad, (28 * d).toInt())
                    background = createRoundedCard(0xFFF8FAFC.toInt(), 0xFFE2E8F0.toInt())
                }
                emptyBox.addView(TextView(this).apply {
                    text = "Belum ada unduhan"
                    textSize = 15f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(0xFF334155.toInt())
                })
                emptyBox.addView(TextView(this).apply {
                    text = "File yang Anda unduh akan muncul di sini dan tersimpan di folder Download."
                    textSize = 12f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(0xFF64748B.toInt())
                    setPadding(0, (6 * d).toInt(), 0, 0)
                })
                container.addView(emptyBox)
                return
            }

            val ua = currentWebView.settings.userAgentString
            for (item in items) {
                val ext = item.fileName.substringAfterLast('.', "FILE").uppercase().take(4)
                val (badgeBg, badgeFg) = when (ext) {
                    "MP4", "WEBM", "MKV" -> 0xFFEDE9FE.toInt() to 0xFF6D28D9.toInt()
                    "MP3", "M4A", "WAV", "OGG", "AAC", "FLAC" -> 0xFFDCFCE7.toInt() to 0xFF15803D.toInt()
                    "JPG", "JPEG", "PNG", "WEBP", "GIF" -> 0xFFFCE7F3.toInt() to 0xFFBE185D.toInt()
                    "PDF", "DOC", "DOCX", "XLS", "XLSX", "PPT", "TXT", "CSV", "JSON" -> 0xFFFEE2E2.toInt() to 0xFFB91C1C.toInt()
                    "ZIP", "APK", "RAR", "7Z", "ISO", "EXE", "BIN" -> 0xFFFEF3C7.toInt() to 0xFFB45309.toInt()
                    else -> 0xFFE0F2FE.toInt() to 0xFF0369A1.toInt()
                }
                val (statusLabel, statusColor) = when (item.status) {
                    DownloadStatus.DOWNLOADING -> "Mengunduh" to 0xFF1A73E8.toInt()
                    DownloadStatus.PAUSED -> "Dijeda" to 0xFFD97706.toInt()
                    DownloadStatus.COMPLETED -> "Selesai" to 0xFF16A34A.toInt()
                    DownloadStatus.FAILED -> "Gagal" to 0xFFDC2626.toInt()
                }

                val card = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding((12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
                    background = createRoundedCard(0xFFF8FAFC.toInt(), 0xFFE2E8F0.toInt())
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (10 * d).toInt() }
                }

                val topRow = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                topRow.addView(buildBadgeView(ext, badgeBg, badgeFg, 40))

                val infoCol = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(this).apply {
                    text = item.fileName
                    textSize = 13.5f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(0xFF1E293B.toInt())
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                })
                val progressText = if (item.totalBytes > 0) {
                    val pct = ((item.downloadedBytes * 100) / item.totalBytes).coerceIn(0, 100)
                    "$statusLabel • ${formatBytes(item.downloadedBytes)} / ${formatBytes(item.totalBytes)} ($pct%)"
                } else {
                    "$statusLabel • ${formatBytes(item.downloadedBytes)}"
                }
                infoCol.addView(TextView(this).apply {
                    text = progressText
                    textSize = 11.5f
                    setTextColor(statusColor)
                })
                topRow.addView(infoCol)
                card.addView(topRow)

                if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.PAUSED) {
                    card.addView(android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (6 * d).toInt()
                        ).apply {
                            topMargin = (10 * d).toInt()
                            bottomMargin = (4 * d).toInt()
                        }
                        max = 100
                        isIndeterminate = item.totalBytes <= 0L
                        if (item.totalBytes > 0L) {
                            progress = ((item.downloadedBytes * 100) / item.totalBytes).toInt().coerceIn(0, 100)
                        }
                    })
                }

                val btnRow = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    setPadding(0, (8 * d).toInt(), 0, 0)
                }
                if (item.status == DownloadStatus.DOWNLOADING) {
                    btnRow.addView(makeSmallDialogButton("Jeda", 0xFFF59E0B.toInt(), 0xFFFFFFFF.toInt()) {
                        downloader.pause(item.id)
                    })
                } else if (item.status == DownloadStatus.PAUSED || item.status == DownloadStatus.FAILED) {
                    btnRow.addView(makeSmallDialogButton("Lanjutkan", 0xFF1A73E8.toInt(), 0xFFFFFFFF.toInt()) {
                        downloader.resume(item.id, ua)
                    })
                } else if (item.status == DownloadStatus.COMPLETED && item.localPath.startsWith("content://")) {
                    btnRow.addView(makeSmallDialogButton("Buka", 0xFF1A73E8.toInt(), 0xFFFFFFFF.toInt()) {
                        openDownloadedFile(item.localPath, item.fileName)
                    })
                    btnRow.addView(makeSmallDialogButton("Bagikan", 0xFFE2E8F0.toInt(), 0xFF1E293B.toInt()) {
                        shareDownloadedFile(item.localPath, item.fileName)
                    })
                }
                btnRow.addView(makeSmallDialogButton("Hapus", 0xFFFEE2E2.toInt(), 0xFFB91C1C.toInt()) {
                    downloader.remove(item.id)
                })
                card.addView(btnRow)
                container.addView(card)
            }
        }

        renderList()
        downloader.onUpdate = {
            if (!isFinishing && !isDestroyed) renderList()
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Download")
            .setView(scroll)
            .setPositiveButton("Folder Download") { _, _ ->
                openSystemDownloadsFolder()
            }
            .setNeutralButton("Bersihkan Selesai") { _, _ ->
                downloader.clearFinished()
            }
            .setNegativeButton("Tutup", null)
            .setOnDismissListener {
                downloader.onUpdate = null
            }
            .show()
    }

    // --- Bookmark ---
    private fun showBookmarksDialog() {
        val items = storage.getBookmarks()
        if (items.isEmpty()) {
            Toast.makeText(this, "Belum ada bookmark tersimpan", Toast.LENGTH_SHORT).show()
            return
        }
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, (8 * d).toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Bookmark (${items.size})")
            .setView(scroll)
            .setNegativeButton("Tutup", null)
            .create()

        items.forEach { item ->
            val card = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((12 * d).toInt(), (10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt())
                background = createRoundedCard(0xFFF8FAFC.toInt(), 0xFFE2E8F0.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
                setOnClickListener {
                    dialog.dismiss()
                    loadUrlOrSearch(item.url)
                }
                setOnLongClickListener {
                    showLinkImageContextDialog(item.url, null)
                    true
                }
            }
            val initial = item.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "★"
            card.addView(buildBadgeView(initial, 0xFFE6F4EA.toInt(), 0xFF137333.toInt(), 34))
            val textCol = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = item.title
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(0xFF1E293B.toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = item.url
                textSize = 11f
                setTextColor(0xFF64748B.toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            card.addView(textCol)
            card.addView(ImageButton(this).apply {
                setImageResource(R.drawable.ic_delete)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                setColorFilter(0xFF94A3B8.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams((32 * d).toInt(), (32 * d).toInt())
                setOnClickListener {
                    storage.toggleBookmark(item.url, item.title)
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "Bookmark dihapus", Toast.LENGTH_SHORT).show()
                    if (currentTab.url == DEFAULT_HOME_URL) renderNativeHomeUi(currentTab.isIncognito || siteSettings.forceDarkWeb)
                }
            })
            container.addView(card)
        }
        dialog.show()
    }

    // --- Tab Terbaru ---
    private fun showRecentTabsDialog() {
        val items = storage.getClosedTabs()
        if (items.isEmpty()) {
            Toast.makeText(this, "Tidak ada tab yang baru ditutup", Toast.LENGTH_SHORT).show()
            return
        }
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, (8 * d).toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Tab Baru Ditutup (${items.size})")
            .setView(scroll)
            .setNegativeButton("Tutup", null)
            .create()

        items.forEach { item ->
            val card = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
                background = createRoundedCard(0xFFF8FAFC.toInt(), 0xFFE2E8F0.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
                setOnClickListener {
                    dialog.dismiss()
                    createNewTab(item.url, isIncognito = false)
                }
                setOnLongClickListener {
                    showLinkImageContextDialog(item.url, null)
                    true
                }
            }
            card.addView(buildBadgeView("↺", 0xFFF1F5F9.toInt(), 0xFF334155.toInt(), 34))
            val textCol = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = item.title
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(0xFF1E293B.toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = item.url
                textSize = 11f
                setTextColor(0xFF64748B.toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            card.addView(textCol)
            container.addView(card)
        }
        dialog.show()
    }

    // --- Bagikan ---
    private fun shareCurrentPage() {
        val url = currentWebView.url ?: currentTab.url
        if (isInternalUrl(url)) {
            Toast.makeText(this, "Halaman internal tidak dapat dibagikan", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, currentTab.title)
            putExtra(Intent.EXTRA_TEXT, url)
        }
        startActivity(Intent.createChooser(intent, "Bagikan halaman melalui"))
    }

    // --- Cari di Halaman ---
    private fun setupFindInPageBar() {
        binding.findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString() ?: ""
                if (query.isEmpty()) {
                    currentWebView.clearMatches()
                    binding.findCountText.text = "0/0"
                } else {
                    currentWebView.findAllAsync(query)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnFindPrev.setOnClickListener { if (!binding.findInput.text.isNullOrEmpty()) currentWebView.findNext(false) }
        binding.btnFindNext.setOnClickListener { if (!binding.findInput.text.isNullOrEmpty()) currentWebView.findNext(true) }
        binding.btnFindClose.setOnClickListener {
            binding.findBar.visibility = View.GONE
            binding.findInput.setText("")
            currentWebView.clearMatches()
            hideKeyboard()
        }
    }

    private fun openFindInPage() {
        binding.findBar.visibility = View.VISIBLE
        binding.findInput.requestFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(binding.findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    // --- Terjemahan ke Indonesia ---
    private fun handleTranslateAction() {
        val url = currentWebView.url ?: return
        if (currentTab.isUsingWebProxy) {
            val restoreUrl = currentTab.originalUrlBeforeProxy ?: currentHomeUrl()
            currentTab.isUsingWebProxy = false
            currentTab.isTranslated = false
            currentTab.originalUrlBeforeProxy = null
            currentWebView.loadUrl(restoreUrl)
            return
        }

        if (currentTab.isTranslated) {
            lifecycleScope.launch {
                translator.restoreOriginalPage(currentWebView)
                currentTab.isTranslated = false
                Toast.makeText(this@MainActivity, "Teks asli dikembalikan", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val options = arrayOf(
            "Terjemahkan Langsung (On-Device ML Kit)",
            "Buka via Google Translate Web"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Terjemahkan ke Bahasa Indonesia")
            .setItems(options) { _, which ->
                if (which == 0) {
                    runOnDeviceTranslation(url)
                } else {
                    openViaGoogleTranslateProxy(url)
                }
            }
            .show()
    }

    private fun runOnDeviceTranslation(url: String) {
        binding.translateStatusChip.visibility = View.VISIBLE
        binding.translateStatusChip.text = "Menerjemahkan ke Indonesia..."
        lifecycleScope.launch {
            val result = translator.translatePageToIndonesian(currentWebView) { status ->
                binding.translateStatusChip.text = status
            }
            binding.translateStatusChip.visibility = View.GONE

            when (result) {
                is WebTranslator.Result.Success -> {
                    currentTab.isTranslated = true
                    Toast.makeText(
                        this@MainActivity,
                        "Diterjemahkan ke Indonesia (${result.translatedCount} bagian)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                is WebTranslator.Result.AlreadyIndonesian -> {
                    Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
                }
                is WebTranslator.Result.Error -> {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Terjemahan On-Device Gagal")
                        .setMessage("${result.message}\n\nGunakan Google Translate Web sebagai alternatif?")
                        .setPositiveButton("Ya, Buka Terjemahan") { _, _ ->
                            openViaGoogleTranslateProxy(url)
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                }
            }
        }
    }

    private fun openViaGoogleTranslateProxy(url: String) {
        currentTab.originalUrlBeforeProxy = url
        currentTab.isUsingWebProxy = true
        currentTab.isTranslated = true
        val encoded = URLEncoder.encode(url, "UTF-8")
        currentWebView.loadUrl("https://translate.google.com/translate?sl=auto&tl=id&u=$encoded")
    }

    // --- Buat Pintasan di Layar Utama ---
    private fun createHomeScreenShortcut() {
        val url = currentWebView.url ?: currentTab.url
        if (url.isBlank()) {
            Toast.makeText(this, "Halaman belum dimuat", Toast.LENGTH_SHORT).show()
            return
        }
        val title = currentTab.title.ifBlank { "Pintasan Web" }
        if (ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            val shortcutIntent = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = Uri.parse(url)
            }
            val pinShortcutInfo = ShortcutInfoCompat.Builder(this, "shortcut_${url.hashCode()}")
                .setShortLabel(title.take(20))
                .setLongLabel(title.take(40))
                .setIcon(IconCompat.createWithResource(this, R.drawable.ic_home))
                .setIntent(shortcutIntent)
                .build()
            ShortcutManagerCompat.requestPinShortcut(this, pinShortcutInfo, null)
            Toast.makeText(this, "Membuat pintasan untuk '$title'", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Launcher perangkat tidak mendukung pintasan otomatis", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadUrlOrSearch(input: String) {
        currentTab.isUsingWebProxy = false
        currentTab.originalUrlBeforeProxy = null
        currentTab.isOfflineErrorPage = false
        currentTab.failedUrl = null
        if (input == DEFAULT_HOME_URL || input == INTERNAL_HOME_BASE) {
            loadStartPage(currentWebView, currentTab)
            return
        }
        var target = when {
            input.startsWith("http://") || input.startsWith("https://") -> input
            Patterns.WEB_URL.matcher(input).matches() -> "https://$input"
            else -> "https://www.google.com/search?q=${URLEncoder.encode(input, "UTF-8")}"
        }
        if (siteSettings.httpsOnly && target.startsWith("http://")) {
            target = target.replaceFirst("http://", "https://")
        }
        binding.nativeHomeScroll.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        currentTab.url = target
        currentWebView.loadUrl(target)
    }

    private fun requestMediaAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonMediaAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (audioFocusRequest as? AudioFocusRequest)?.let { am.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(null)
        }
    }

    private fun exitFullscreenVideo() {
        if (customFullscreenView != null) {
            binding.fullscreenContainer.removeAllViews()
            binding.fullscreenContainer.visibility = View.GONE
            binding.topBar.visibility = View.VISIBLE
            binding.bottomBar.visibility = View.VISIBLE
            binding.bottomDivider.visibility = View.VISIBLE
            customFullscreenView = null
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            abandonMediaAudioFocus()
            WindowCompat.getInsetsController(window, window.decorView)
                .show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customFullscreenView != null -> {
                        exitFullscreenVideo()
                    }
                    binding.findBar.visibility == View.VISIBLE -> {
                        binding.btnFindClose.performClick()
                    }
                    currentTab.isReaderMode -> {
                        ReaderModeHelper.toggleReaderMode(currentWebView, false) {
                            currentTab.isReaderMode = false
                        }
                    }
                    currentTab.url != DEFAULT_HOME_URL && currentWebView.canGoBack() -> currentWebView.goBack()
                    currentTab.url != DEFAULT_HOME_URL && currentHomeUrl() == DEFAULT_HOME_URL -> {
                        loadStartPage(currentWebView, currentTab)
                    }
                    else -> {
                        moveTaskToBack(true)
                    }
                }
            }
        })
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label disalin", Toast.LENGTH_SHORT).show()
    }

    private fun handleWebViewLongPress(webView: WebView): Boolean {
        val hit = webView.hitTestResult
        val extra = hit.extra
        return when (hit.type) {
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                val handler = Handler(Looper.getMainLooper()) { msg ->
                    val linkUrl = msg.data.getString("url")
                    val imgUrl = msg.data.getString("src") ?: extra
                    showLinkImageContextDialog(linkUrl, imgUrl)
                    true
                }
                val msg = Message.obtain(handler)
                webView.requestFocusNodeHref(msg)
                true
            }
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                if (extra.isNullOrBlank()) return false
                showLinkImageContextDialog(linkUrl = extra, imageUrl = null)
                true
            }
            WebView.HitTestResult.IMAGE_TYPE -> {
                if (extra.isNullOrBlank()) return false
                showLinkImageContextDialog(linkUrl = null, imageUrl = extra)
                true
            }
            WebView.HitTestResult.EMAIL_TYPE -> {
                if (extra.isNullOrBlank()) return false
                val items = arrayOf("Kirim Email", "Salin Alamat Email")
                MaterialAlertDialogBuilder(this)
                    .setTitle(extra)
                    .setItems(items) { _, which ->
                        if (which == 0) {
                            runCatching { startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$extra"))) }
                        } else {
                            copyToClipboard("Email", extra)
                        }
                    }
                    .show()
                true
            }
            WebView.HitTestResult.PHONE_TYPE -> {
                if (extra.isNullOrBlank()) return false
                val items = arrayOf("Panggil Nomor", "Salin Nomor")
                MaterialAlertDialogBuilder(this)
                    .setTitle(extra)
                    .setItems(items) { _, which ->
                        if (which == 0) {
                            runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$extra"))) }
                        } else {
                            copyToClipboard("Nomor telepon", extra)
                        }
                    }
                    .show()
                true
            }
            else -> false
        }
    }

    private fun showLinkImageContextDialog(linkUrl: String?, imageUrl: String?) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (!linkUrl.isNullOrBlank()) {
            actions.add("Buka di Tab Baru" to { createNewTab(linkUrl, isIncognito = false) })
            actions.add("Buka di Tab Samaran" to { createNewTab(linkUrl, isIncognito = true) })
            actions.add("Salin Tautan" to { copyToClipboard("Tautan", linkUrl) })
            actions.add("Bagikan Tautan" to {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, linkUrl)
                }
                startActivity(Intent.createChooser(intent, "Bagikan tautan"))
            })
            if (linkUrl.startsWith("http://") || linkUrl.startsWith("https://")) {
                actions.add("Unduh Tautan" to {
                    startSystemDownload(linkUrl, currentWebView.settings.userAgentString, null, null)
                })
            }
        }
        if (!imageUrl.isNullOrBlank()) {
            actions.add("Buka Gambar di Tab Baru" to { createNewTab(imageUrl, isIncognito = currentTab.isIncognito) })
            if (imageUrl.startsWith("http://") || imageUrl.startsWith("https://") || imageUrl.startsWith("data:")) {
                actions.add("Unduh Gambar" to {
                    startSystemDownload(imageUrl, currentWebView.settings.userAgentString, null, "image/jpeg")
                })
            }
            actions.add("Salin Tautan Gambar" to { copyToClipboard("Tautan gambar", imageUrl) })
        }
        if (actions.isEmpty()) return
        val title = (linkUrl ?: imageUrl ?: "Opsi").take(60)
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second.invoke()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.urlEditText.windowToken, 0)
    }

    override fun onPause() {
        storage.saveTabSession(tabs, activeTabIndex)
        tabs.getOrNull(activeTabIndex)?.webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        val tab = tabs.getOrNull(activeTabIndex)
        tab?.webView?.onResume()
        if (siteSettings.autoRefreshOnline && tab != null && tab.isOfflineErrorPage && !tab.failedUrl.isNullOrBlank()) {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val hasNet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            if (hasNet) {
                val retry = tab.failedUrl!!
                tab.isOfflineErrorPage = false
                tab.failedUrl = null
                loadUrlOrSearch(retry)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            tabs.forEachIndexed { idx, tab ->
                if (idx != activeTabIndex) {
                    tab.webView?.clearCache(false)
                }
            }
        }
    }

    override fun onDestroy() {
        if (customFullscreenView != null) exitFullscreenVideo()
        abandonMediaAudioFocus()
        networkCallback?.let { cb ->
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        downloader.close()
        translator.close()
        binding.webViewContainer.removeAllViews()
        tabs.forEach {
            it.webView?.stopLoading()
            it.webView?.destroy()
        }
        super.onDestroy()
    }
}

package com.indobrowser.app

import android.webkit.WebView
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    var title: String = "Tab Baru",
    var url: String = "",
    val isIncognito: Boolean = false,
    var groupName: String? = null,
    var isTranslated: Boolean = false,
    var isUsingWebProxy: Boolean = false,
    var originalUrlBeforeProxy: String? = null,
    var isReaderMode: Boolean = false,
    val blockedAdsCount: AtomicInteger = AtomicInteger(0),
    var failedUrl: String? = null,
    var isOfflineErrorPage: Boolean = false,
    var webView: WebView? = null
)

data class HistoryItem(
    val url: String,
    val title: String,
    val timestamp: Long = System.currentTimeMillis()
)

data class BookmarkItem(
    val url: String,
    val title: String,
    val timestamp: Long = System.currentTimeMillis()
)

enum class DownloadStatus {
    DOWNLOADING, PAUSED, COMPLETED, FAILED
}

data class DownloadEntry(
    val id: String = UUID.randomUUID().toString(),
    var fileName: String,
    val url: String,
    var localPath: String = "",
    var downloadedBytes: Long = 0L,
    var totalBytes: Long = -1L,
    var status: DownloadStatus = DownloadStatus.DOWNLOADING,
    val timestamp: Long = System.currentTimeMillis()
)

data class ClosedTabItem(
    val url: String,
    val title: String,
    val timestamp: Long = System.currentTimeMillis()
)

data class SiteSettings(
    var javaScriptEnabled: Boolean = true,
    var desktopMode: Boolean = false,
    var cookiesEnabled: Boolean = true,
    var blockPopups: Boolean = true,
    var adBlockEnabled: Boolean = true,
    var blockImages: Boolean = false,
    var forceDarkWeb: Boolean = false,
    var autoTranslate: Boolean = false,
    var httpsOnly: Boolean = false,
    var homeUrl: String = "indobrowser://home",
    var showHomeButton: Boolean = true,
    var autoRefreshOnline: Boolean = true,
    var preventAutoRefresh: Boolean = true
)

data class SavedTabInfo(
    val url: String,
    val title: String,
    val groupName: String? = null
)

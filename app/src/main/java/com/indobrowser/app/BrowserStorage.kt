package com.indobrowser.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class BrowserStorage(context: Context) {

    private val prefs = context.getSharedPreferences("indo_browser_prefs", Context.MODE_PRIVATE)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val lock = Any()

    private var historyCache: MutableList<HistoryItem>? = null
    private var bookmarksCache: MutableList<BookmarkItem>? = null
    private var closedTabsCache: MutableList<ClosedTabItem>? = null

    // --- Histori ---
    fun getHistory(): MutableList<HistoryItem> = synchronized(lock) {
        val cached = historyCache
        if (cached != null) return cached.toMutableList()
        val raw = prefs.getString("history", "[]") ?: "[]"
        val loaded = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "")
                    if (url.isBlank()) continue
                    add(
                        HistoryItem(
                            url = url,
                            title = obj.optString("title", url),
                            timestamp = obj.optLong("timestamp", 0L)
                        )
                    )
                }
            }.toMutableList()
        }.getOrDefault(mutableListOf())
        historyCache = loaded
        loaded.toMutableList()
    }

    fun addHistory(url: String, title: String) {
        if (url.isBlank() || url.startsWith("about:") || url.startsWith("data:")) return
        val snapshot = synchronized(lock) {
            if (historyCache == null) getHistory()
            val list = historyCache!!
            list.removeAll { it.url == url }
            list.add(0, HistoryItem(url, title.ifBlank { url }))
            if (list.size > 150) list.subList(150, list.size).clear()
            list.toList()
        }
        ioExecutor.execute { saveHistory(snapshot) }
    }

    fun clearHistory() {
        synchronized(lock) {
            historyCache = mutableListOf()
        }
        ioExecutor.execute { prefs.edit().putString("history", "[]").apply() }
    }

    private fun saveHistory(list: List<HistoryItem>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().apply {
                put("url", it.url)
                put("title", it.title)
                put("timestamp", it.timestamp)
            })
        }
        prefs.edit().putString("history", arr.toString()).apply()
    }

    // --- Bookmark ---
    fun getBookmarks(): MutableList<BookmarkItem> = synchronized(lock) {
        val cached = bookmarksCache
        if (cached != null) return cached.toMutableList()
        val raw = prefs.getString("bookmarks", "[]") ?: "[]"
        val loaded = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "")
                    if (url.isBlank()) continue
                    add(
                        BookmarkItem(
                            url = url,
                            title = obj.optString("title", url),
                            timestamp = obj.optLong("timestamp", 0L)
                        )
                    )
                }
            }.toMutableList()
        }.getOrDefault(mutableListOf())
        bookmarksCache = loaded
        loaded.toMutableList()
    }

    fun isBookmarked(url: String): Boolean = synchronized(lock) {
        if (bookmarksCache == null) getBookmarks()
        bookmarksCache!!.any { it.url == url }
    }

    fun toggleBookmark(url: String, title: String): Boolean {
        val (added, snapshot) = synchronized(lock) {
            if (bookmarksCache == null) getBookmarks()
            val list = bookmarksCache!!
            val existing = list.indexOfFirst { it.url == url }
            val isAdded = if (existing >= 0) {
                list.removeAt(existing)
                false
            } else {
                list.add(0, BookmarkItem(url, title.ifBlank { url }))
                true
            }
            isAdded to list.toList()
        }
        ioExecutor.execute { saveBookmarks(snapshot) }
        return added
    }

    private fun saveBookmarks(list: List<BookmarkItem>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().apply {
                put("url", it.url)
                put("title", it.title)
                put("timestamp", it.timestamp)
            })
        }
        prefs.edit().putString("bookmarks", arr.toString()).apply()
    }

    // --- Tab Terbaru (Closed Tabs) ---
    fun getClosedTabs(): MutableList<ClosedTabItem> = synchronized(lock) {
        val cached = closedTabsCache
        if (cached != null) return cached.toMutableList()
        val raw = prefs.getString("closed_tabs", "[]") ?: "[]"
        val loaded = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "")
                    if (url.isBlank()) continue
                    add(
                        ClosedTabItem(
                            url = url,
                            title = obj.optString("title", url),
                            timestamp = obj.optLong("timestamp", 0L)
                        )
                    )
                }
            }.toMutableList()
        }.getOrDefault(mutableListOf())
        closedTabsCache = loaded
        loaded.toMutableList()
    }

    fun addClosedTab(url: String, title: String) {
        if (url.isBlank() || url.startsWith("about:")) return
        val snapshot = synchronized(lock) {
            if (closedTabsCache == null) getClosedTabs()
            val list = closedTabsCache!!
            list.removeAll { it.url == url }
            list.add(0, ClosedTabItem(url, title.ifBlank { url }))
            if (list.size > 30) list.subList(30, list.size).clear()
            list.toList()
        }
        ioExecutor.execute {
            val arr = JSONArray()
            snapshot.forEach {
                arr.put(JSONObject().apply {
                    put("url", it.url)
                    put("title", it.title)
                    put("timestamp", it.timestamp)
                })
            }
            prefs.edit().putString("closed_tabs", arr.toString()).apply()
        }
    }

    // --- Download ---
    fun getDownloads(): MutableList<DownloadEntry> = synchronized(lock) {
        val raw = prefs.getString("downloads", "[]") ?: "[]"
        runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val fileName = obj.optString("fileName", "")
                    val url = obj.optString("url", "")
                    if (fileName.isBlank() || url.isBlank()) continue
                    val statusStr = obj.optString("status", DownloadStatus.COMPLETED.name)
                    val parsedStatus = runCatching { DownloadStatus.valueOf(statusStr) }
                        .getOrDefault(DownloadStatus.FAILED)
                    add(
                        DownloadEntry(
                            id = obj.optString("id", java.util.UUID.randomUUID().toString()),
                            fileName = fileName,
                            url = url,
                            localPath = obj.optString("localPath", ""),
                            downloadedBytes = obj.optLong("downloadedBytes", 0L),
                            totalBytes = obj.optLong("totalBytes", -1L),
                            status = if (parsedStatus == DownloadStatus.DOWNLOADING) DownloadStatus.PAUSED else parsedStatus,
                            timestamp = obj.optLong("timestamp", 0L)
                        )
                    )
                }
            }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    fun saveDownloads(list: List<DownloadEntry>) {
        val snapshot = list.take(100).map { it.copy() }
        ioExecutor.execute {
            synchronized(lock) {
                val arr = JSONArray()
                snapshot.forEach {
                    arr.put(JSONObject().apply {
                        put("id", it.id)
                        put("fileName", it.fileName)
                        put("url", it.url)
                        put("localPath", it.localPath)
                        put("downloadedBytes", it.downloadedBytes)
                        put("totalBytes", it.totalBytes)
                        put("status", it.status.name)
                        put("timestamp", it.timestamp)
                    })
                }
                prefs.edit().putString("downloads", arr.toString()).apply()
            }
        }
    }

    fun clearDownloads() {
        ioExecutor.execute {
            synchronized(lock) {
                prefs.edit().putString("downloads", "[]").apply()
            }
        }
    }

    // --- Kontrol Situs ---
    fun getSiteSettings(): SiteSettings {
        return SiteSettings(
            javaScriptEnabled = prefs.getBoolean("js_enabled", true),
            desktopMode = prefs.getBoolean("desktop_mode", false),
            cookiesEnabled = prefs.getBoolean("cookies_enabled", true),
            blockPopups = prefs.getBoolean("block_popups", true),
            adBlockEnabled = prefs.getBoolean("adblock_enabled", true),
            blockImages = prefs.getBoolean("block_images", false),
            forceDarkWeb = prefs.getBoolean("force_dark_web", false),
            autoTranslate = prefs.getBoolean("auto_translate", false),
            httpsOnly = prefs.getBoolean("https_only", false),
            homeUrl = prefs.getString("home_url", "indobrowser://home") ?: "indobrowser://home",
            showHomeButton = prefs.getBoolean("show_home_button", true),
            autoRefreshOnline = prefs.getBoolean("auto_refresh_online", true),
            preventAutoRefresh = prefs.getBoolean("prevent_auto_refresh", true)
        )
    }

    fun saveSiteSettings(settings: SiteSettings) {
        prefs.edit()
            .putBoolean("js_enabled", settings.javaScriptEnabled)
            .putBoolean("desktop_mode", settings.desktopMode)
            .putBoolean("cookies_enabled", settings.cookiesEnabled)
            .putBoolean("block_popups", settings.blockPopups)
            .putBoolean("adblock_enabled", settings.adBlockEnabled)
            .putBoolean("block_images", settings.blockImages)
            .putBoolean("force_dark_web", settings.forceDarkWeb)
            .putBoolean("auto_translate", settings.autoTranslate)
            .putBoolean("https_only", settings.httpsOnly)
            .putString("home_url", settings.homeUrl)
            .putBoolean("show_home_button", settings.showHomeButton)
            .putBoolean("auto_refresh_online", settings.autoRefreshOnline)
            .putBoolean("prevent_auto_refresh", settings.preventAutoRefresh)
            .apply()
    }

    // --- Sesi Tab Otomatis ---
    fun saveTabSession(tabs: List<BrowserTab>, activeIndex: Int) {
        val normalTabs = tabs.filter { !it.isIncognito && it.url.isNotBlank() }
        val arr = JSONArray()
        normalTabs.forEach {
            arr.put(JSONObject().apply {
                put("url", it.url)
                put("title", it.title)
                put("groupName", it.groupName ?: "")
            })
        }
        val activeUrl = tabs.getOrNull(activeIndex)?.takeIf { !it.isIncognito }?.url ?: ""
        prefs.edit()
            .putString("saved_tabs", arr.toString())
            .putString("saved_active_url", activeUrl)
            .apply()
    }

    fun getSavedTabSession(): Pair<List<SavedTabInfo>, String?> = synchronized(lock) {
        val raw = prefs.getString("saved_tabs", "[]") ?: "[]"
        val list = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "")
                    if (url.isBlank()) continue
                    val grp = obj.optString("groupName", "").ifBlank { null }
                    add(
                        SavedTabInfo(
                            url = url,
                            title = obj.optString("title", url),
                            groupName = grp
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
        val activeUrl = prefs.getString("saved_active_url", null)
        list to activeUrl
    }
}

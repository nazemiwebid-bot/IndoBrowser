package com.indobrowser.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Pengelola unduhan internal dengan dukungan Jeda (Pause) dan Lanjutkan (Resume)
 * menggunakan HTTP Range Request.
 */
class ResumableDownloader(
    private val context: Context,
    private val storage: BrowserStorage
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val entries = storage.getDownloads().toMutableList()

    var onUpdate: (() -> Unit)? = null

    companion object {
        private const val CHANNEL_ID = "indobrowser_downloads"
        private const val MAX_BASE64_LENGTH = 35 * 1024 * 1024
    }

    init {
        ensureNotificationChannel()
    }

    private fun ensureNotificationChannel() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Unduhan IndoBrowser",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menampilkan progres dan status unduhan file"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun canNotify(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun showProgressNotification(entry: DownloadEntry, finished: Boolean = false, failed: Boolean = false) {
        if (!canNotify()) return
        val snapshot = synchronized(entries) { entry.copy() }
        val notifId = snapshot.id.hashCode()
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(snapshot.fileName)
            .setOnlyAlertOnce(true)
        when {
            finished -> {
                builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentText("Unduhan selesai • Tersimpan di Download")
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setAutoCancel(true)
            }
            failed -> {
                builder.setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentText("Unduhan gagal")
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setAutoCancel(true)
            }
            else -> {
                val indeterminate = snapshot.totalBytes <= 0L
                val pct = if (!indeterminate) ((snapshot.downloadedBytes * 100) / snapshot.totalBytes).toInt().coerceIn(0, 100) else 0
                builder.setContentText(if (indeterminate) "Mengunduh..." else "Mengunduh $pct%")
                    .setProgress(100, pct, indeterminate)
                    .setOngoing(true)
            }
        }
        runCatching { NotificationManagerCompat.from(context).notify(notifId, builder.build()) }
    }

    private fun cancelNotification(id: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(id.hashCode()) }
    }

    fun getAll(): List<DownloadEntry> = synchronized(entries) { entries.map { it.copy() } }

    fun saveBase64Download(fileName: String, base64Data: String, mimeTypeHint: String?) {
        scope.launch {
            val cleanBase64 = base64Data.substringAfter("base64,", base64Data)
            if (cleanBase64.length > MAX_BASE64_LENGTH) {
                val failedEntry = DownloadEntry(
                    fileName = fileName,
                    url = "blob://local",
                    status = DownloadStatus.FAILED
                )
                synchronized(entries) {
                    entries.add(0, failedEntry)
                    storage.saveDownloads(entries)
                }
                showProgressNotification(failedEntry, failed = true)
                notifyUi()
                return@launch
            }
            try {
                val bytes = Base64.decode(cleanBase64, Base64.DEFAULT)
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                if (!dir.exists()) dir.mkdirs()
                val tempFile = createUniqueFile(dir, fileName)
                tempFile.writeBytes(bytes)
                val publicUri = exportToPublicDownloads(tempFile, tempFile.name, mimeTypeHint)
                val entry = DownloadEntry(
                    fileName = tempFile.name,
                    url = "blob://local",
                    localPath = publicUri ?: tempFile.absolutePath,
                    downloadedBytes = bytes.size.toLong(),
                    totalBytes = bytes.size.toLong(),
                    status = DownloadStatus.COMPLETED
                )
                synchronized(entries) {
                    entries.add(0, entry)
                    storage.saveDownloads(entries)
                }
                showProgressNotification(entry, finished = true)
                notifyUi()
            } catch (_: OutOfMemoryError) {
                val failedEntry = DownloadEntry(
                    fileName = fileName,
                    url = "blob://local",
                    status = DownloadStatus.FAILED
                )
                synchronized(entries) {
                    entries.add(0, failedEntry)
                    storage.saveDownloads(entries)
                }
                showProgressNotification(failedEntry, failed = true)
                notifyUi()
            } catch (_: Exception) {
                val failedEntry = DownloadEntry(
                    fileName = fileName,
                    url = "blob://local",
                    status = DownloadStatus.FAILED
                )
                synchronized(entries) {
                    entries.add(0, failedEntry)
                    storage.saveDownloads(entries)
                }
                showProgressNotification(failedEntry, failed = true)
                notifyUi()
            }
        }
    }

    private fun createUniqueFile(dir: File, fileName: String): File {
        var uniqueName = fileName
        var targetFile = File(dir, uniqueName)
        var counter = 1
        while (targetFile.exists()) {
            val dot = fileName.lastIndexOf('.')
            uniqueName = if (dot > 0) {
                "${fileName.substring(0, dot)} ($counter)${fileName.substring(dot)}"
            } else {
                "$fileName ($counter)"
            }
            targetFile = File(dir, uniqueName)
            counter++
        }
        return targetFile
    }

    fun startNew(fileName: String, url: String, userAgent: String? = null, referer: String? = null): DownloadEntry {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        if (!dir.exists()) dir.mkdirs()

        val targetFile = createUniqueFile(dir, fileName)
        val entry = DownloadEntry(
            fileName = targetFile.name,
            url = url,
            localPath = targetFile.absolutePath,
            status = DownloadStatus.DOWNLOADING
        )
        synchronized(entries) {
            entries.add(0, entry)
            storage.saveDownloads(entries)
        }
        launchDownloadJob(entry, userAgent, referer)
        return entry
    }

    fun pause(id: String) {
        activeJobs.remove(id)?.cancel()
        synchronized(entries) {
            val item = entries.find { it.id == id } ?: return
            if (item.status == DownloadStatus.DOWNLOADING) {
                item.status = DownloadStatus.PAUSED
                storage.saveDownloads(entries)
            }
        }
        cancelNotification(id)
        notifyUi()
    }

    fun resume(id: String, userAgent: String? = null) {
        val item = synchronized(entries) {
            val found = entries.find { it.id == id } ?: return
            if (found.status == DownloadStatus.DOWNLOADING || found.status == DownloadStatus.COMPLETED) return
            if (found.url == "blob://local" || found.localPath.startsWith("content://")) {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                if (!dir.exists()) dir.mkdirs()
                if (found.url == "blob://local") return
                found.localPath = createUniqueFile(dir, found.fileName).absolutePath
                found.downloadedBytes = 0L
                found.totalBytes = -1L
            }
            found.status = DownloadStatus.DOWNLOADING
            storage.saveDownloads(entries)
            found
        }
        notifyUi()
        launchDownloadJob(item, userAgent)
    }

    fun remove(id: String) {
        activeJobs.remove(id)?.cancel()
        val pathToDelete = synchronized(entries) {
            val idx = entries.indexOfFirst { it.id == id }
            if (idx < 0) return@synchronized null
            val removed = entries.removeAt(idx)
            storage.saveDownloads(entries)
            removed.localPath
        }
        if (!pathToDelete.isNullOrBlank()) {
            scope.launch {
                runCatching {
                    if (pathToDelete.startsWith("content://")) {
                        context.contentResolver.delete(Uri.parse(pathToDelete), null, null)
                    } else {
                        File(pathToDelete).delete()
                    }
                }
            }
        }
        cancelNotification(id)
        notifyUi()
    }

    fun clearFinished() {
        synchronized(entries) {
            entries.removeAll { it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.FAILED }
            storage.saveDownloads(entries)
        }
        notifyUi()
    }

    private fun launchDownloadJob(entry: DownloadEntry, userAgent: String?, referer: String? = null) {
        activeJobs.remove(entry.id)?.cancel()
        val job = scope.launch {
            var conn: HttpURLConnection? = null
            try {
                val (startUrl, localPathSnapshot, currentFileName) = synchronized(entries) {
                    Triple(entry.url, entry.localPath, entry.fileName)
                }
                if (localPathSnapshot.startsWith("content://")) {
                    throw IllegalStateException("Path unduhan sudah dipindahkan ke MediaStore")
                }

                val file = File(localPathSnapshot)
                file.parentFile?.mkdirs()
                var existingBytes = if (file.exists()) file.length() else 0L
                synchronized(entries) { entry.downloadedBytes = existingBytes }

                conn = openConnectionWithRedirects(startUrl, userAgent, existingBytes, referer)
                var code = conn.responseCode

                // Jika server membalas 416 Range Not Satisfiable, ulangi dari awal (0 byte)
                if (code == 416 && existingBytes > 0L) {
                    conn.disconnect()
                    runCatching { file.delete() }
                    existingBytes = 0L
                    synchronized(entries) {
                        entry.downloadedBytes = 0L
                        entry.totalBytes = -1L
                    }
                    conn = openConnectionWithRedirects(startUrl, userAgent, 0L, referer)
                    code = conn.responseCode
                }

                val isPartial = (code == HttpURLConnection.HTTP_PARTIAL)
                if (code !in 200..299 && code != 206) {
                    throw IllegalStateException("HTTP $code")
                }

                val serverDisp = conn.getHeaderField("Content-Disposition")
                if (!serverDisp.isNullOrBlank() && (currentFileName.endsWith(".bin", true) || !currentFileName.contains('.'))) {
                    val lowerDisp = serverDisp.lowercase()
                    val rawServerName = when {
                        lowerDisp.contains("filename*=utf-8''") -> {
                            val idx = lowerDisp.indexOf("filename*=utf-8''") + "filename*=utf-8''".length
                            val part = serverDisp.substring(idx).substringBefore(';').trim()
                            runCatching { java.net.URLDecoder.decode(part, "UTF-8") }.getOrNull()
                        }
                        lowerDisp.contains("filename=") -> {
                            val idx = lowerDisp.indexOf("filename=") + "filename=".length
                            serverDisp.substring(idx).substringBefore(';').trim().trim('"')
                        }
                        else -> null
                    }
                    if (!rawServerName.isNullOrBlank()) {
                        val badChars = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
                        val safe = buildString(rawServerName.length) {
                            for (c in rawServerName.trim()) {
                                append(if (c in badChars) '_' else c)
                            }
                        }
                        if (safe.isNotBlank()) {
                            synchronized(entries) { entry.fileName = safe }
                        }
                    }
                }

                val contentLen = conn.contentLengthLong
                synchronized(entries) {
                    if (isPartial) {
                        if (entry.totalBytes <= 0L && contentLen > 0L) {
                            entry.totalBytes = existingBytes + contentLen
                        }
                    } else {
                        entry.downloadedBytes = 0L
                        entry.totalBytes = contentLen
                    }
                }

                val buffer = ByteArray(131072)
                var totalReadThisSession = if (isPartial) existingBytes else 0L
                var lastUiUpdate = 0L
                var lastDiskSave = 0L

                BufferedInputStream(conn.inputStream, 131072).use { input ->
                    BufferedOutputStream(FileOutputStream(file, isPartial), 131072).use { output ->
                        while (isActive) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            totalReadThisSession += read

                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate > 800L) {
                                lastUiUpdate = now
                                synchronized(entries) {
                                    entry.downloadedBytes = totalReadThisSession
                                    if (now - lastDiskSave > 3000L) {
                                        lastDiskSave = now
                                        storage.saveDownloads(entries)
                                    }
                                }
                                showProgressNotification(entry)
                                notifyUi()
                            }
                        }
                        output.flush()
                    }
                }

                if (isActive) {
                    val finalFileName = synchronized(entries) {
                        entry.downloadedBytes = totalReadThisSession
                        if (entry.totalBytes <= 0L) entry.totalBytes = totalReadThisSession
                        entry.fileName
                    }
                    val publicUri = exportToPublicDownloads(file, finalFileName, conn.contentType)
                    synchronized(entries) {
                        if (publicUri != null) {
                            entry.localPath = publicUri
                        }
                        entry.status = DownloadStatus.COMPLETED
                        storage.saveDownloads(entries)
                    }
                    showProgressNotification(entry, finished = true)
                    notifyUi()
                } else {
                    synchronized(entries) {
                        entry.downloadedBytes = totalReadThisSession
                        if (entry.status == DownloadStatus.DOWNLOADING) {
                            entry.status = DownloadStatus.PAUSED
                        }
                        storage.saveDownloads(entries)
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                synchronized(entries) {
                    if (entry.status == DownloadStatus.DOWNLOADING) {
                        entry.status = DownloadStatus.PAUSED
                    }
                    storage.saveDownloads(entries)
                }
                notifyUi()
            } catch (_: Exception) {
                synchronized(entries) {
                    entry.status = DownloadStatus.FAILED
                    storage.saveDownloads(entries)
                }
                showProgressNotification(entry, failed = true)
                notifyUi()
            } finally {
                conn?.disconnect()
                activeJobs.remove(entry.id)
            }
        }
        activeJobs[entry.id] = job
    }

    private fun openConnectionWithRedirects(startUrl: String, userAgent: String?, existingBytes: Long, referer: String? = null): HttpURLConnection {
        var currentUrl = startUrl
        repeat(5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 20000
                instanceFollowRedirects = false
                if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
                val cookie = CookieManager.getInstance().getCookie(currentUrl)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                if (existingBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }
            conn.connect()
            val code = conn.responseCode
            if (code in 300..308 && code != 304) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (!location.isNullOrBlank()) {
                    currentUrl = URL(URL(currentUrl), location).toString()
                    return@repeat
                }
            }
            return conn
        }
        throw IllegalStateException("Terlalu banyak pengalihan URL")
    }

    private fun exportToPublicDownloads(sourceFile: File, displayName: String, mimeHint: String? = null): String? {
        if (!sourceFile.exists() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = context.contentResolver
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: mimeHint?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var itemUri: Uri? = null
        return try {
            itemUri = resolver.insert(collection, values) ?: return null
            val outStream = resolver.openOutputStream(itemUri)
            if (outStream == null) {
                runCatching { resolver.delete(itemUri, null, null) }
                return null
            }
            outStream.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out, 131072)
                }
            }
            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, doneValues, null, null)
            runCatching { sourceFile.delete() }
            itemUri.toString()
        } catch (_: Exception) {
            itemUri?.let { runCatching { resolver.delete(it, null, null) } }
            null
        }
    }

    private fun notifyUi() {
        val cb = onUpdate ?: return
        scope.launch(Dispatchers.Main) { cb() }
    }

    fun close() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        scope.cancel()
    }
}

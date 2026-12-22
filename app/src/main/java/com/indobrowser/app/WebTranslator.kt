package com.indobrowser.app

import android.webkit.WebView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicBoolean

class WebTranslator {

    private var currentTranslator: Translator? = null
    private var currentSourceLang: String? = null
    private val languageIdentifier by lazy { LanguageIdentification.getClient() }
    private val translateMutex = Mutex()

    sealed class Result {
        data class Success(val translatedCount: Int, val sourceLanguage: String) : Result()
        data class AlreadyIndonesian(val message: String = "Halaman sudah berbahasa Indonesia") : Result()
        data class Error(val message: String) : Result()
    }

    suspend fun translatePageToIndonesian(
        webView: WebView,
        onProgress: (String) -> Unit
    ): Result = translateMutex.withLock {
        onProgress("Membaca teks halaman...")
        val nodes = extractTextNodes(webView)
        if (nodes.isEmpty()) {
            return@withLock Result.Error("Tidak ada teks yang dapat diterjemahkan di halaman ini.")
        }

        val sampleText = nodes.take(15).joinToString(" ") { it.text }.take(1000)
        val detectedCode = detectLanguage(sampleText)
            ?: return@withLock Result.Error("Bahasa halaman tidak dapat dideteksi secara otomatis.")

        if (detectedCode == TranslateLanguage.INDONESIAN) {
            return@withLock Result.AlreadyIndonesian()
        }

        val sourceLang = TranslateLanguage.fromLanguageTag(detectedCode)
            ?: return@withLock Result.Error("Bahasa '$detectedCode' belum didukung untuk terjemahan on-device.")

        onProgress("Menyiapkan kamus ($sourceLang -> id)...")
        val translator = getOrCreateTranslator(sourceLang)

        try {
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).await()
        } catch (e: Exception) {
            return@withLock Result.Error("Gagal mengunduh model bahasa ($sourceLang): ${e.localizedMessage}")
        }

        onProgress("Menerjemahkan ${nodes.size} bagian teks...")
        val translatedMap = withContext(Dispatchers.Default) {
            val uniqueTexts = nodes.map { it.text }.distinct()
            val textCache = HashMap<String, String>(uniqueTexts.size)
            coroutineScope {
                for (chunk in uniqueTexts.chunked(5)) {
                    val pairs = chunk.map { text ->
                        async {
                            try {
                                text to translator.translate(text).await()
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }.awaitAll()
                    for (pair in pairs) {
                        if (pair != null) textCache[pair.first] = pair.second
                    }
                }
            }
            val result = ArrayList<Pair<Int, String>>(nodes.size)
            for (node in nodes) {
                val tr = textCache[node.text]
                if (tr != null) result.add(node.id to tr)
            }
            result
        }

        onProgress("Menerapkan terjemahan...")
        applyTranslations(webView, translatedMap)
        return@withLock Result.Success(translatedMap.size, sourceLang)
    }

    suspend fun restoreOriginalPage(webView: WebView) {
        withContext(Dispatchers.Main) {
            val js = """
                (function() {
                    if (!window.__indoOrigTexts || !window.__indoOrigNodes) return 0;
                    var count = 0;
                    for (var i = 0; i < window.__indoOrigNodes.length; i++) {
                        var item = window.__indoOrigNodes[i];
                        if (item && item.node && item.orig !== undefined) {
                            item.node.nodeValue = item.orig;
                            count++;
                        }
                    }
                    window.__indoTranslated = false;
                    return count;
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        }
    }

    private data class TextNode(val id: Int, val text: String)

    private suspend fun extractTextNodes(webView: WebView): List<TextNode> =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val completed = AtomicBoolean(false)
                fun finish(list: List<TextNode>) {
                    if (completed.compareAndSet(false, true) && cont.isActive) {
                        cont.resumeWith(kotlin.Result.success(list))
                    }
                }
                cont.invokeOnCancellation { completed.set(true) }

                val js = """
                    (function() {
                        if (!document.body) return "[]";
                        window.__indoOrigNodes = [];
                        window.__indoOrigTexts = true;
                        var skipTags = { 'SCRIPT': 1, 'STYLE': 1, 'NOSCRIPT': 1, 'CODE': 1, 'PRE': 1, 'TEXTAREA': 1 };
                        var walker = document.createTreeWalker(
                            document.body,
                            NodeFilter.SHOW_TEXT,
                            {
                                acceptNode: function(node) {
                                    if (!node.parentElement) return NodeFilter.FILTER_REJECT;
                                    if (skipTags[node.parentElement.tagName]) return NodeFilter.FILTER_REJECT;
                                    var trimmed = node.nodeValue.trim();
                                    if (trimmed.length < 2) return NodeFilter.FILTER_REJECT;
                                    if (/^[\d\s.,!?;:'"()\-/%]+$/.test(trimmed)) return NodeFilter.FILTER_REJECT;
                                    return NodeFilter.FILTER_ACCEPT;
                                }
                            }
                        );
                        var out = [];
                        var n;
                        var idx = 0;
                        while ((n = walker.nextNode()) && idx < 450) {
                            window.__indoOrigNodes.push({ node: n, orig: n.nodeValue });
                            out.push({ id: idx, text: n.nodeValue.trim() });
                            idx++;
                        }
                        return JSON.stringify(out);
                    })();
                """.trimIndent()

                try {
                    webView.evaluateJavascript(js) { raw ->
                        try {
                            val cleaned = raw?.trim() ?: "[]"
                            if (cleaned == "null" || cleaned.isEmpty()) {
                                finish(emptyList())
                                return@evaluateJavascript
                            }
                            val jsonString = JSONTokener(cleaned).nextValue() as? String ?: cleaned
                            val arr = JSONArray(jsonString)
                            val list = ArrayList<TextNode>(arr.length())
                            for (i in 0 until arr.length()) {
                                val obj = arr.getJSONObject(i)
                                list.add(TextNode(obj.getInt("id"), obj.getString("text")))
                            }
                            finish(list)
                        } catch (_: Exception) {
                            finish(emptyList())
                        }
                    }
                } catch (_: Exception) {
                    finish(emptyList())
                }
            }
        }

    private suspend fun applyTranslations(webView: WebView, translations: List<Pair<Int, String>>) {
        val jsonArray = JSONArray()
        for ((id, text) in translations) {
            val obj = JSONObject()
            obj.put("id", id)
            obj.put("text", text)
            jsonArray.put(obj)
        }
        val payload = JSONObject.quote(jsonArray.toString())

        withContext(Dispatchers.Main) {
            val js = """
                (function() {
                    if (!window.__indoOrigNodes) return;
                    var items = JSON.parse($payload);
                    for (var i = 0; i < items.length; i++) {
                        var entry = items[i];
                        var target = window.__indoOrigNodes[entry.id];
                        if (target && target.node) {
                            var orig = target.orig;
                            var lead = orig.match(/^\s*/)[0];
                            var trail = orig.match(/\s*$/)[0];
                            target.node.nodeValue = lead + entry.text + trail;
                        }
                    }
                    window.__indoTranslated = true;
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        }
    }

    private suspend fun detectLanguage(text: String): String? {
        return try {
            val code = languageIdentifier.identifyLanguage(text).await()
            if (code == "und") null else code
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateTranslator(sourceLang: String): Translator {
        if (currentTranslator != null && currentSourceLang == sourceLang) {
            return currentTranslator!!
        }
        currentTranslator?.close()
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceLang)
            .setTargetLanguage(TranslateLanguage.INDONESIAN)
            .build()
        return Translation.getClient(options).also {
            currentTranslator = it
            currentSourceLang = sourceLang
        }
    }

    fun close() {
        currentTranslator?.close()
        currentTranslator = null
        runCatching { languageIdentifier.close() }
    }
}

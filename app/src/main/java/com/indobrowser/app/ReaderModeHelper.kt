package com.indobrowser.app

import android.webkit.WebView

/**
 * Mengaktifkan atau menonaktifkan Mode Baca (Reader Mode) yang bersih dan bebas gangguan
 * langsung di dalam WebView tanpa mengubah URL.
 */
object ReaderModeHelper {

    fun toggleReaderMode(webView: WebView, enable: Boolean, onDone: (Boolean) -> Unit) {
        if (!enable) {
            val jsRestore = """
                (function() {
                    var overlay = document.getElementById('__indo_reader_overlay');
                    if (overlay) overlay.remove();
                    document.body.style.overflow = '';
                    return false;
                })();
            """.trimIndent()
            webView.evaluateJavascript(jsRestore) { onDone(false) }
            return
        }

        val jsEnable = """
            (function() {
                if (document.getElementById('__indo_reader_overlay')) return true;
                var title = document.title || 'Mode Baca';
                var container = document.querySelector('article, main, [role="main"], .post-content, .article-content') || document.body;
                var paragraphs = container.querySelectorAll('h1, h2, h3, p, li, blockquote');
                var htmlParts = [];
                for (var i = 0; i < paragraphs.length; i++) {
                    var el = paragraphs[i];
                    var txt = el.innerText ? el.innerText.trim() : '';
                    if (txt.length < 15 && !el.tagName.startsWith('H')) continue;
                    var tag = el.tagName.toLowerCase();
                    if (tag === 'li') tag = 'p';
                    htmlParts.push('<' + tag + '>' + txt.replace(/</g, '&lt;').replace(/>/g, '&gt;') + '</' + tag + '>');
                }
                if (htmlParts.length === 0) {
                    htmlParts.push('<p>' + (document.body.innerText || '').substring(0, 8000).replace(/\n+/g, '</p><p>') + '</p>');
                }
                var overlay = document.createElement('div');
                overlay.id = '__indo_reader_overlay';
                overlay.style.cssText = 'position:fixed;inset:0;z-index:2147483647;background:#FAF7F2;color:#1F1F1F;overflow-y:auto;padding:24px 20px 60px;font-family:Georgia,serif;line-height:1.7;font-size:18px;';
                overlay.innerHTML = '<div style="max-width:680px;margin:0 auto;">' +
                    '<div style="font-family:sans-serif;font-size:12px;color:#666;margin-bottom:8px;text-transform:uppercase;letter-spacing:1px;">Mode Baca</div>' +
                    '<h1 style="font-size:26px;line-height:1.3;margin:0 0 20px;font-family:sans-serif;">' + title.replace(/</g, '&lt;') + '</h1>' +
                    htmlParts.join('') +
                    '</div>';
                document.body.appendChild(overlay);
                document.body.style.overflow = 'hidden';
                return true;
            })();
        """.trimIndent()
        webView.evaluateJavascript(jsEnable) { onDone(true) }
    }
}

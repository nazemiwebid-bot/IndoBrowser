package com.indobrowser.app

/**
 * Menghasilkan halaman error koneksi terputus yang rapi dengan tombol Coba Lagi
 * dan escaping HTML lengkap untuk mencegah XSS / atribut rusak.
 */
object StartPageHelper {

    private fun escapeHtml(value: String): String {
        return buildString(value.length) {
            for (c in value) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(c)
                }
            }
        }
    }

    fun buildOfflinePageHtml(failingUrl: String, reason: String, isDark: Boolean, autoRetry: Boolean = true): String {
        val bg = if (isDark) "#181A1D" else "#F8F9FA"
        val cardBg = if (isDark) "#1E2126" else "#FFFFFF"
        val textPrimary = if (isDark) "#F1F3F4" else "#202124"
        val textSub = if (isDark) "#9AA0A6" else "#5F6368"
        val safeUrl = escapeHtml(failingUrl)
        val safeReason = escapeHtml(reason)
        return """
        <!DOCTYPE html>
        <html lang="id">
        <head>
            <meta charset="UTF-8" />
            <meta name="viewport" content="width=device-width, initial-scale=1.0" />
            <style>
                body {
                    margin: 0;
                    padding: 36px 20px;
                    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                    background: $bg;
                    color: $textPrimary;
                    display: flex;
                    justify-content: center;
                }
                .card {
                    max-width: 440px;
                    width: 100%;
                    background: $cardBg;
                    border-radius: 20px;
                    padding: 28px 22px;
                    text-align: center;
                    box-shadow: 0 4px 16px rgba(0,0,0,0.08);
                }
                .icon { font-size: 46px; margin-bottom: 12px; }
                h2 { margin: 0 0 8px; font-size: 20px; }
                p { margin: 0 0 14px; font-size: 14px; color: $textSub; line-height: 1.5; }
                .url {
                    font-size: 12px;
                    color: $textSub;
                    word-break: break-all;
                    margin-bottom: 20px;
                }
                .btn {
                    display: inline-block;
                    padding: 11px 22px;
                    border-radius: 22px;
                    text-decoration: none;
                    font-size: 14px;
                    font-weight: 600;
                    margin: 4px;
                }
                .primary { background: #1A73E8; color: #fff; }
                .secondary { background: rgba(128,128,128,0.16); color: $textPrimary; }
            </style>
        </head>
        <body>
            <div class="card">
                <div class="icon">📡</div>
                <h2>Koneksi Internet Terputus</h2>
                <p>Halaman tidak dapat dimuat karena jaringan terputus atau tidak stabil. ${if (autoRetry) "Aplikasi akan mencoba memuat ulang otomatis saat internet tersambung kembali." else "Refresh otomatis dinonaktifkan. Ketuk Coba Lagi saat internet sudah stabil."}</p>
                <div class="url">$safeUrl<br/>($safeReason)</div>
                <a class="btn primary" href="https://indobrowser.retry/">Coba Lagi</a>
                <a class="btn secondary" href="https://indobrowser.home/">Beranda</a>
            </div>
        </body>
        </html>
        """.trimIndent()
    }
}

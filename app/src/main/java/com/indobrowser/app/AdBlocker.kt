package com.indobrowser.app

import android.net.Uri
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.io.ByteArrayInputStream

/**
 * Pemblokir iklan & pelacak bawaan untuk WebView.
 * Memblokir permintaan jaringan ke domain iklan/pelacak dan menyembunyikan kontainer iklan kosong.
 */
object AdBlocker {

    private val blockedHosts = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "adnxs.com",
        "adsrvr.org",
        "advertising.com",
        "taboola.com",
        "outbrain.com",
        "criteo.com",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "casalemedia.com",
        "scorecardresearch.com",
        "quantserve.com",
        "moatads.com",
        "amazon-adsystem.com",
        "mgid.com",
        "popads.net",
        "propellerads.com",
        "adsterra.com",
        "revcontent.com",
        "zedo.com",
        "media.net",
        "exponential.com",
        "bidswitch.net",
        "smartadserver.com",
        "yieldmo.com",
        "google-analytics.com",
        "googletagmanager.com",
        "connect.facebook.net",
        "analytics.tiktok.com",
        "hotjar.com",
        "clarity.ms",
        "segment.io",
        "mixpanel.com",
        "chartbeat.com",
        "newrelic.com",
        "nr-data.net",
        "onesignal.com",
        "izooto.com",
        "pushengage.com",
        "mc.yandex.ru",
        "2mdn.net"
    )

    private val EMPTY_BYTES = ByteArray(0)

    fun isAdUrl(url: Uri?): Boolean {
        val rawHost = url?.host?.lowercase() ?: return false
        if (rawHost == "googlevideo.com" || rawHost.endsWith(".googlevideo.com")) {
            val query = url.encodedQuery?.lowercase() ?: ""
            if (query.contains("oad=") || query.contains("adformat=") || query.contains("ctier=l")) {
                return true
            }
        }
        if (rawHost == "youtube.com" || rawHost.endsWith(".youtube.com") || rawHost == "youtube-nocookie.com" || rawHost.endsWith(".youtube-nocookie.com")) {
            val path = url.path?.lowercase() ?: ""
            if (path.contains("/pagead/") ||
                path.contains("/api/stats/ads") ||
                path.contains("/ptracking") ||
                path.contains("/get_midroll_info") ||
                path.contains("/pcs/activeview") ||
                path.contains("/ad_data_204")
            ) {
                return true
            }
        }
        var host = rawHost
        if (blockedHosts.contains(host)) return true
        var dotIdx = host.indexOf('.')
        while (dotIdx != -1) {
            host = host.substring(dotIdx + 1)
            if (blockedHosts.contains(host)) return true
            dotIdx = host.indexOf('.')
        }
        return false
    }

    fun createEmptyResponse(): WebResourceResponse {
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
    }

    fun injectYouTubeEarlyBlocker(webView: WebView?) {
        val js = """
            (function() {
                var h = (location.hostname || '').toLowerCase();
                var isYt = (h === 'youtube.com' || h.endsWith('.youtube.com'));
                if (!isYt || window.__indoYtHook) return;
                window.__indoYtHook = true;
                function stripAds(obj) {
                    if (obj && typeof obj === 'object') {
                        if ('adPlacements' in obj) obj.adPlacements = [];
                        if ('playerAds' in obj) obj.playerAds = [];
                        if ('adSlots' in obj) obj.adSlots = [];
                        if ('adBreakHeartbeatParams' in obj) delete obj.adBreakHeartbeatParams;
                        if ('streamingData' in obj && obj.videoDetails) {
                            window.__indoLastPlayerResp = obj;
                        }
                    }
                    return obj;
                }
                var origParse = JSON.parse;
                JSON.parse = function() {
                    return stripAds(origParse.apply(this, arguments));
                };
                if (window.Response && Response.prototype && Response.prototype.json) {
                    var origJson = Response.prototype.json;
                    Response.prototype.json = function() {
                        return origJson.apply(this, arguments).then(stripAds);
                    };
                }
                if (window.ytInitialPlayerResponse) {
                    stripAds(window.ytInitialPlayerResponse);
                }
            })();
        """.trimIndent()
        webView?.evaluateJavascript(js, null)
    }

    fun injectCosmeticFilter(webView: WebView?) {
        val js = """
            (function() {
                if (!document.getElementById('__indo_adblock_css')) {
                    var style = document.createElement('style');
                    style.id = '__indo_adblock_css';
                    style.textContent = 'ins.adsbygoogle, [id^="div-gpt-ad"], .adsbygoogle, .ad-banner, .ad-container, .advertisement, [data-ad-slot], ytd-ad-slot-renderer, ytd-banner-promo-renderer, ytd-promoted-sparkles-web-renderer, ytd-display-ad-renderer, ytm-promoted-sparkles-web-renderer, ytd-companion-slot-renderer, ytm-companion-slot-renderer, #player-ads, .ytp-ad-module, .ytp-ad-overlay-container, .ytp-ad-text-overlay, ytm-reel-shelf-renderer, ytd-reel-shelf-renderer, ytd-rich-shelf-renderer[is-shorts], ytd-mini-guide-entry-renderer[aria-label="Shorts"], #cinematics, ytm-cinematic-container, .ytp-cinematic-lighting { display: none !important; }';
                    (document.head || document.documentElement).appendChild(style);
                }
                var h = (location.hostname || '').toLowerCase();
                var isYt = (h === 'youtube.com' || h.endsWith('.youtube.com'));
                if (isYt && !window.__indoYtHook && window.ytInitialPlayerResponse) {
                    if ('adPlacements' in window.ytInitialPlayerResponse) window.ytInitialPlayerResponse.adPlacements = [];
                    if ('playerAds' in window.ytInitialPlayerResponse) window.ytInitialPlayerResponse.playerAds = [];
                    if ('adSlots' in window.ytInitialPlayerResponse) window.ytInitialPlayerResponse.adSlots = [];
                }
                if (isYt && !window.__indoYtBlocker) {
                    window.__indoYtBlocker = true;
                    var timer = null;
                    var cleanYt = function() {
                        timer = null;
                        if (document.hidden) return;
                        var shortsLinks = document.querySelectorAll('a[href^="/shorts"]:not([data-indo-hid]), ytm-pivot-bar-item-renderer:not([data-indo-hid])');
                        for (var i = 0; i < shortsLinks.length; i++) {
                            var el = shortsLinks[i];
                            el.setAttribute('data-indo-hid', '1');
                            if (el.tagName === 'YTM-PIVOT-BAR-ITEM-RENDERER') {
                                if ((el.innerText || '').trim().toLowerCase() === 'shorts') {
                                    el.style.display = 'none';
                                }
                            } else {
                                var shelf = el.closest('ytd-rich-section-renderer, ytm-reel-shelf-renderer, ytd-reel-shelf-renderer, ytd-guide-entry-renderer');
                                if (shelf) shelf.style.display = 'none';
                            }
                        }
                    };
                    var scheduleClean = function() {
                        if (timer || document.hidden) return;
                        timer = setTimeout(cleanYt, 1200);
                    };
                    var obs = new MutationObserver(scheduleClean);
                    if (document.body) {
                        obs.observe(document.body, { childList: true, subtree: true });
                    }
                    cleanYt();
                }
            })();
        """.trimIndent()
        webView?.evaluateJavascript(js, null)
    }
}

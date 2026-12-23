package com.lagradost.cloudstream3.ui.browser

import java.net.URI

/**
 * Three-layer ad blocker for the Video Sniffer Browser.
 *
 * Ported from `omarC/shared/src/main/kotlin/com/cloudstream/shared/webview/AdBlocker.kt`:
 * 1. Network-level domain blocking (`shouldBlockRequest`)
 * 2. CSS ad-container hiding (`AD_BLOCK_CSS`)
 * 3. JS popup / overlay / redirect neutralization (`AD_BLOCK_JS`)
 */
object SnifferAdBlocker {

    /**
     * Hosts whose player refuses to load the stream when it detects an ad blocker.
     * Ad blocking is automatically paused on these hosts so streams can load.
     */
    private val ADBLOCK_SENSITIVE_HOSTS = listOf("upns.online", "upnshare")

    fun isAdblockSensitive(url: String): Boolean {
        val lower = url.lowercase()
        return ADBLOCK_SENSITIVE_HOSTS.any { lower.contains(it) }
    }

    private val BLOCKED_DOMAINS = setOf(
        // Ad networks
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adnxs.com", "adsrvr.org", "adcolony.com", "adform.net",
        "pubmatic.com", "openx.net", "criteo.com", "criteo.net",
        "rubiconproject.com", "smartadserver.com", "amazon-adsystem.com",
        "moatads.com", "serving-sys.com", "medianet.com",

        // Popunder / redirect ad networks
        "propellerads.com", "propellerpops.com", "popcash.net",
        "juicyads.com", "trafficjunky.net", "exoclick.com",
        "adsterra.com", "hilltopads.net", "a-ads.com",
        "clickadu.com", "pushground.com", "richpush.co",
        "monetag.com", "profitablegatecpm.com", "luugy.com",

        // Tracking / analytics
        "google-analytics.com", "googletagmanager.com",
        "facebook.net", "connect.facebook.com",
        "hotjar.com", "mixpanel.com", "segment.io",
        "chartbeat.net", "quantserve.com", "scorecardresearch.com",

        // Crypto miners
        "coinhive.com", "coin-hive.com", "cryptoloot.pro",

        // Common streaming-site ad networks
        "pubfuture.com", "revenuehits.com", "yllix.com",
        "bidvertiser.com", "popads.net", "popmyads.com",
        "ad-maven.com", "admaven.com",

        // Malware / scam / redirect hijacks
        "malware-check.top", "virus-alert.top",
        "oyo4d.com", "071kk.com", "browsecoherentunrefined.com",
        "fleraprt.com", "tzegilo.com", "pyppo.com"
    )

    fun shouldBlockRequest(url: String): Boolean {
        val lowerUrl = url.lowercase()
        if (lowerUrl.startsWith("data:") || lowerUrl.contains("favicon.ico")) return false
        return try {
            val host = URI(url).host?.lowercase() ?: return false
            BLOCKED_DOMAINS.any { blocked ->
                host == blocked || host.endsWith(".$blocked")
            }
        } catch (_: Exception) {
            false
        }
    }

    val AD_BLOCK_CSS = """
        (function() {
            if (document.getElementById('cs-sniffer-adblock-css')) return;
            var style = document.createElement('style');
            style.id = 'cs-sniffer-adblock-css';
            style.textContent = `
                [class*="ad-container"], [class*="ad-wrapper"], [class*="ad-banner"],
                [class*="ads-container"], [class*="ads-wrapper"],
                [id*="ad-container"], [id*="ad-wrapper"], [id*="ad-banner"],
                [class*="popup-ad"], [class*="popunder"], [class*="popup-overlay"],
                .ad-overlay, .ads-overlay,
                div[data-ad], div[data-ads],
                iframe[src*="ads"], iframe[src*="doubleclick"],
                a[href*="ad.doubleclick"], a[href*="clickadu"],
                .sticky-ad, .floating-ad, .banner-ad {
                    display: none !important;
                    visibility: hidden !important;
                    height: 0 !important;
                    width: 0 !important;
                    overflow: hidden !important;
                }
            `;
            (document.head || document.documentElement).appendChild(style);
        })();
    """.trimIndent()

    val AD_BLOCK_JS = """
        (function() {
            if (window.__csSnifferAdBlockInstalled) return;
            window.__csSnifferAdBlockInstalled = true;

            // Note: do NOT stub window.open to null — WebChromeClient.onCreateWindow +
            // handleNavigationPolicy intercepts all popups safely (blocking ad domains while
            // letting legitimate watch-button popups like CimaLight/CimaNow prompt the user).
            window.alert = function() {};
            window.confirm = function() { return false; };
            window.prompt = function() { return null; };

            window.addEventListener('beforeunload', function(e) {
                e.stopImmediatePropagation();
            }, true);

            var AD_HINT = /(^|[-_.\s])(ads?|advert|banner|popup|promo|sponsor|interstitial|preroll)([-_.\s]|$)/i;
            var AD_BRAND = /(adsbygoogle|googlesyndication|doubleclick|taboola|outbrain|propeller|popunder|adnxs|adform|zergnet|mgid)/i;
            var ERROR_HINT = /(deleted|not found|no longer available|removed|unavailable|missing|expired|404)/i;

            function looksLikeAd(el) {
                var id = el.id || '';
                var cls = (typeof el.className === 'string') ? el.className : '';
                if (AD_HINT.test(id) || AD_HINT.test(cls)) return true;
                if (AD_BRAND.test(id) || AD_BRAND.test(cls)) return true;
                var f = el.querySelector('iframe[src]');
                if (f) {
                    try {
                        var h = new URL(f.src, location.href).hostname;
                        if (h && h !== location.hostname && (el.textContent || '').trim().length < 40) return true;
                    } catch(e) {}
                }
                return false;
            }

            function protectedOverlay(el) {
                if (el.querySelector('video') || el.querySelector('audio')) return true;
                if (el.closest('.jw-wrapper') || el.closest('.plyr') || el.closest('.video-js')) return true;
                if (el.closest('[class*="player"]') || el.closest('[id*="player"]')) return true;
                var txt = (el.textContent || '');
                if (txt.length < 400 && ERROR_HINT.test(txt)) return true;
                return false;
            }

            setInterval(function() {
                document.querySelectorAll('div, aside, section').forEach(function(el) {
                    try {
                        if (el.dataset && el.dataset.csAdHidden === '1') return;
                        var style = window.getComputedStyle(el);
                        var pos = style.position;
                        var zIndex = parseInt(style.zIndex) || 0;
                        if ((pos !== 'fixed' && pos !== 'absolute') || zIndex <= 5000) return;
                        if (protectedOverlay(el) || !looksLikeAd(el)) return;

                        el.style.setProperty('visibility', 'hidden', 'important');
                        el.style.setProperty('pointer-events', 'none', 'important');
                        if (el.dataset) el.dataset.csAdHidden = '1';
                    } catch(err) {}
                });
            }, 2000);
        })();
    """.trimIndent()
}

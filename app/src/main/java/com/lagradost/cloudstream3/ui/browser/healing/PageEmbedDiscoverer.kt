package com.lagradost.cloudstream3.ui.browser.healing

/**
 * Pure structural, provider-agnostic JavaScript snippets used by [SelfHealingLinkPipeline]
 * to inspect rendered DOMs without hardcoding any provider domain or theme-specific class names.
 */
object PageEmbedDiscoverer {

    /** Mutes any autoplay media inside the headless WebView so audio never leaks. */
    const val MUTE_MEDIA_JS = """
        (function() {
            try {
                if (window.__csHeadlessMuted) return;
                window.__csHeadlessMuted = true;
                var muteAll = function() {
                    document.querySelectorAll('video, audio').forEach(function(el) {
                        try { el.muted = true; el.volume = 0; } catch(e) {}
                    });
                };
                var origPlay = HTMLMediaElement.prototype.play;
                HTMLMediaElement.prototype.play = function() {
                    try { this.muted = true; this.volume = 0; } catch(e) {}
                    return origPlay.apply(this, arguments);
                };
                muteAll();
                setInterval(muteAll, 600);
            } catch(e) {}
        })();
    """

    /**
     * Scans the rendered DOM for standard embedded video players (iframes, lazy data-src iframes,
     * data-embed* server attributes, and direct `<video>` / `<source>` elements).
     */
    const val DISCOVER_EMBEDS_JS = """
        (function() {
            try {
                var seen = window.__csHeadlessEmbeds || (window.__csHeadlessEmbeds = {});
                var report = function(raw) {
                    if (!raw || typeof raw !== 'string') return;
                    var u = raw.trim();
                    if (!u || u === 'about:blank' || u.indexOf('javascript:') === 0 || u.indexOf('data:') === 0) return;
                    if (u.indexOf('//') === 0) u = location.protocol + u;
                    if (u.indexOf('http://') !== 0 && u.indexOf('https://') !== 0) return;
                    if (seen[u]) return;
                    seen[u] = true;
                    try { SnifferBridge.onEmbedFound(u, location.href); } catch(e) {}
                };
                document.querySelectorAll('iframe').forEach(function(f) {
                    report(f.getAttribute('src'));
                    report(f.getAttribute('data-src'));
                    report(f.getAttribute('data-lazy-src'));
                    report(f.getAttribute('data-litespeed-src'));
                    report(f.getAttribute('data-embed'));
                    report(f.getAttribute('data-embed-url'));
                });
                var attrs = [
                    'data-embed-url', 'data-embed', 'data-url', 'data-video',
                    'data-link', 'data-server', 'data-player', 'data-watch',
                    'data-iframe', 'data-src'
                ];
                var sel = attrs.map(function(a) { return '[' + a + ']'; }).join(',');
                document.querySelectorAll(sel).forEach(function(el) {
                    if (el.tagName === 'IMG' || el.tagName === 'SCRIPT' || el.tagName === 'LINK') return;
                    attrs.forEach(function(attr) {
                        var v = el.getAttribute(attr);
                        if (v && (v.indexOf('http://') === 0 || v.indexOf('https://') === 0 || v.indexOf('//') === 0)) {
                            report(v);
                        }
                    });
                });
                document.querySelectorAll('video, source').forEach(function(el) {
                    var s = el.currentSrc || el.src || el.getAttribute('src') || el.getAttribute('data-src');
                    if (s) {
                        try { SnifferBridge.onSourceFound(s, 'DOM', location.href); } catch(e) {}
                    }
                });
            } catch(e) {}
        })();
    """

    /**
     * Pure structural navigation heuristic (zero provider/theme-specific selectors):
     * 1. Clicks a same-page server tab if one exists.
     * 2. Otherwise scores candidate links/buttons by universal player semantics:
     *    - Located inside a generic player container (`[id*="player"]`, `[class*="player"]`, `[id*="video-wrapper"]`)
     *    - Wraps a play icon or playback control (`[class*="play"]`, `[data-control*="play"]`)
     *    - Prominent Watch/Play CTA URL or label (`play.php`, `/play`, `Watch Now`, `Play Now`, `مشاهدة`, `شاهد`)
     *    While strictly excluding navigation/related-item grids, download/share/report/login links,
     *    and links pointing to a different video ID.
     */
    const val NAVIGATE_PLAYER_BRIDGE_JS = """
        (function() {
            try {
                var curUrl = location.href;
                var curVidMatch = curUrl.match(/[?&](?:vid|id|v)=([^&]+)/i);
                var curVid = curVidMatch ? curVidMatch[1] : null;
                var isBadContainer = function(el) {
                    return !!el.closest(
                        'nav, header, footer, aside, ' +
                        '[class*="related" i], [class*="similar" i], [class*="carousel" i], ' +
                        '[class*="comment" i], [id*="grid" i], [class*="grid" i]'
                    );
                };
                var isBadLink = function(el) {
                    var cls = (el.className || '').toString().toLowerCase();
                    if (cls.indexOf('ad') !== -1 && cls.indexOf('load') === -1 && cls.indexOf('head') === -1 && cls.indexOf('play') === -1) return true;
                    var href = (el.getAttribute('href') || '').toLowerCase();
                    var txt = (el.innerText || el.textContent || '').trim().toLowerCase();
                    if (href.indexOf('download') !== -1 || href.indexOf('share') !== -1 || href.indexOf('report') !== -1 ||
                        href.indexOf('login') !== -1 || href.indexOf('register') !== -1 ||
                        href.indexOf('doubleclick') !== -1 || href.indexOf('googlesyndication') !== -1 ||
                        href.indexOf('javascript:void') === 0 || href === '#') return true;
                    if (txt.indexOf('تحميل') !== -1 || txt.indexOf('download') !== -1) return true;
                    return false;
                };

                // 1. Prefer same-page server tabs first
                var serverSelectors = [
                    '[data-embed-url]', '[data-embed]', '[data-server]', '[data-watch]', '[data-player]',
                    '[class*="server" i] li', '[id*="server" i] li'
                ];
                for (var i = 0; i < serverSelectors.length; i++) {
                    var nodes = document.querySelectorAll(serverSelectors[i]);
                    for (var j = 0; j < nodes.length; j++) {
                        var el = nodes[j];
                        if (!el || el.offsetParent === null || isBadContainer(el) || isBadLink(el)) continue;
                        if (el.getAttribute('target') === '_blank') continue;
                        try {
                            SnifferBridge.onLog('Clicked server tab: ' + serverSelectors[i]);
                            el.click();
                            return;
                        } catch(e) {}
                    }
                }

                // 2. Score structural player-box links & Watch/Play CTAs for the SAME video
                var bestEl = null;
                var bestScore = 0;
                var bestHref = '';
                var bestLabel = '';
                var links = Array.prototype.slice.call(document.querySelectorAll('a[href], button'));
                for (var k = 0; k < links.length; k++) {
                    var el2 = links[k];
                    if (!el2 || el2.offsetParent === null || isBadContainer(el2) || isBadLink(el2)) continue;
                    var rawHref = (el2.getAttribute('href') || '').trim();
                    var absHref = el2.href || rawHref;
                    var lowerHref = absHref.toLowerCase();
                    var text = (el2.innerText || el2.textContent || '').trim();
                    var lowerText = text.toLowerCase();
                    if (curVid && /[?&](?:vid|id|v)=/i.test(absHref) && absHref.indexOf(curVid) === -1) continue;

                    var score = 0;
                    var inPlayerBox = !!el2.closest('[id*="player" i], [class*="player" i], [id*="video-wrapper" i]');
                    var hasPlayIcon = !!el2.querySelector('[class*="play" i], [data-control*="play" i]');
                    if (inPlayerBox && rawHref) score += 90;
                    if (hasPlayIcon && rawHref) score += 80;
                    if (lowerHref.indexOf('play.php') !== -1 || lowerHref.indexOf('/play') !== -1) score += 100;
                    if (el2.matches('[class*="watch-btn" i], [class*="btn-watch" i], [id*="watch-now" i], [class*="play-btn" i]')) score += 60;
                    if (text.indexOf('مشاهدة') !== -1 || text.indexOf('شاهد') !== -1 ||
                        lowerText.indexOf('watch now') !== -1 || lowerText.indexOf('play now') !== -1) score += 50;
                    if (score > 0 && curVid && lowerHref.indexOf(curVid.toLowerCase()) !== -1) score += 20;

                    if (score > bestScore) {
                        bestScore = score;
                        bestEl = el2;
                        bestHref = absHref;
                        bestLabel = absHref || text.slice(0, 30);
                    }
                }

                if (bestEl) {
                    if (bestHref && (bestHref.indexOf('http://') === 0 || bestHref.indexOf('https://') === 0)) {
                        SnifferBridge.onLog('Navigating player bridge (score=' + bestScore + '): ' + bestLabel.slice(0, 100));
                        SnifferBridge.onNavigateBridge(bestHref, curUrl);
                        return;
                    }
                    try {
                        SnifferBridge.onLog('Clicked watch CTA (score=' + bestScore + '): ' + bestLabel.slice(0, 100));
                        bestEl.click();
                        return;
                    } catch(e) {}
                }
                SnifferBridge.onLog('No player bridge or server tab matched on ' + curUrl);
            } catch(e) {}
        })();
    """
}

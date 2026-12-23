package com.lagradost.cloudstream3.ui.browser

/**
 * JavaScript snippets injected into pages loaded inside [VideoSnifferBrowserDialog].
 *
 * Adapted from `omarC/shared` (`VideoSnifferEngine` fingerprint spoofing + `VideoSnifferJs`
 * Shadow-DOM-aware source extraction), plus passive `fetch` / `XMLHttpRequest` / `<video>` hooks
 * so real streams are caught without hijacking the user's interactive browsing.
 */
object SnifferJsHooks {

    /**
     * Injected on `onPageStarted`: masks WebView automation tells and neutralizes `DisableDevtool`.
     */
    val FINGERPRINT_SPOOF_JS = """
        (function() {
            if (typeof window.object__info === 'undefined') {
                window.object__info = {};
            }
            try {
                Object.defineProperty(navigator, 'webdriver', { get: function() { return false; } });
            } catch(e) {}
            if (navigator.userAgent.indexOf("Windows") !== -1) {
                try { Object.defineProperty(navigator, 'platform', { get: function() { return 'Win32'; } }); } catch(e) {}
                try { Object.defineProperty(navigator, 'maxTouchPoints', { get: function() { return 0; } }); } catch(e) {}
            }
            try {
                if (typeof window.chrome === 'undefined') {
                    window.chrome = { runtime: {}, app: { isInstalled: false }, csi: function(){}, loadTimes: function(){} };
                }
            } catch(e) {}
            try {
                if (!navigator.plugins || navigator.plugins.length === 0) {
                    var fakePlugins = Object.create(null);
                    var pluginList = [
                        { name: 'PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' },
                        { name: 'Chrome PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' },
                        { name: 'Chromium PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' }
                    ];
                    for (var pi = 0; pi < pluginList.length; pi++) fakePlugins[pi] = pluginList[pi];
                    fakePlugins.length = pluginList.length;
                    fakePlugins.item = function(i) { return this[i] || null; };
                    fakePlugins.namedItem = function(n) { for (var i=0;i<this.length;i++) if (this[i].name===n) return this[i]; return null; };
                    fakePlugins.refresh = function() {};
                    Object.defineProperty(navigator, 'plugins', { get: function() { return fakePlugins; } });
                }
            } catch(e) {}
            try {
                if (!navigator.mimeTypes || navigator.mimeTypes.length === 0) {
                    var fakeMimes = Object.create(null);
                    fakeMimes[0] = { type: 'application/pdf', suffixes: 'pdf', description: '' };
                    fakeMimes.length = 1;
                    fakeMimes.item = function(i) { return this[i] || null; };
                    fakeMimes.namedItem = function(t) { return this[0].type === t ? this[0] : null; };
                    Object.defineProperty(navigator, 'mimeTypes', { get: function() { return fakeMimes; } });
                }
            } catch(e) {}
            try {
                if (!navigator.languages || navigator.languages.length === 0) {
                    Object.defineProperty(navigator, 'languages', { get: function() { return ['en-US', 'en']; } });
                }
            } catch(e) {}
            try {
                var originalDisableDevtool;
                Object.defineProperty(window, 'DisableDevtool', {
                    get: function() {
                        return function(options) {
                            options = options || {};
                            options.ignore = function() { return true; };
                            options.url = "";
                            options.timeOutUrl = "";
                            options.ondevtoolopen = function() {};
                            if (originalDisableDevtool) {
                                try { return originalDisableDevtool(options); } catch(err) {}
                            }
                        };
                    },
                    set: function(val) { originalDisableDevtool = val; },
                    configurable: true
                });
            } catch(e) {}
        })();
    """.trimIndent()

    /**
     * Passive video source sniffer injected on `onPageFinished`.
     *
     * Scans Shadow DOM `<video>` / `<source>`, JWPlayer, Video.js, HLS.js, and hooks
     * `fetch` / `XMLHttpRequest` to report any real media URL to `SnifferBridge.onSourceFound`.
     * Never simulates clicks or interferes with user navigation.
     */
    val PASSIVE_SNIFFER_JS = """
        (function() {
            if (window.__csPassiveSnifferInstalled) return 'ALREADY';
            window.__csPassiveSnifferInstalled = true;

            var reported = Object.create(null);

            function resolveUrl(u) {
                if (!u || typeof u !== 'string') return '';
                try { return new URL(u, window.location.href).href; } catch(e) { return u; }
            }

            function report(url, label) {
                var abs = resolveUrl(url);
                if (!abs || abs.length < 12) return;
                if (abs.indexOf('http://') !== 0 && abs.indexOf('https://') !== 0) return;
                if (reported[abs]) return;
                reported[abs] = true;
                if (typeof SnifferBridge !== 'undefined' && SnifferBridge.onSourceFound) {
                    try { SnifferBridge.onSourceFound(abs, label || 'JS', window.location.href); } catch(e) {}
                }
            }

            function looksLikeMedia(u) {
                if (!u || typeof u !== 'string') return false;
                var l = u.toLowerCase();
                return l.indexOf('.m3u8') !== -1 || l.indexOf('.mp4') !== -1 ||
                       l.indexOf('.mkv') !== -1 || l.indexOf('.webm') !== -1 ||
                       l.indexOf('/hls') !== -1 || l.indexOf('.vtt') !== -1 ||
                       l.indexOf('.srt') !== -1;
            }

            // Shadow-DOM-aware query
            function deepQueryAll(selector, root, out, depth) {
                out = out || [];
                root = root || document;
                depth = depth || 0;
                if (depth > 8) return out;
                try {
                    var found = root.querySelectorAll(selector);
                    for (var i = 0; i < found.length; i++) out.push(found[i]);
                } catch(e) {}
                try {
                    var all = root.querySelectorAll('*');
                    for (var j = 0; j < all.length; j++) {
                        if (all[j].shadowRoot) deepQueryAll(selector, all[j].shadowRoot, out, depth + 1);
                    }
                } catch(e) {}
                return out;
            }

            // Hook XMLHttpRequest.open + response Content-Type / #EXTM3U detection
            try {
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    try {
                        this.__csSniffUrl = url;
                        if (looksLikeMedia(url)) report(url, 'XHR');
                    } catch(e) {}
                    return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                    try {
                        this.addEventListener('load', function() {
                            try {
                                var ct = (this.getResponseHeader('content-type') || '').toLowerCase();
                                var finalUrl = this.responseURL || this.__csSniffUrl || '';
                                if (ct.indexOf('mpegurl') !== -1 || ct.indexOf('video/') !== -1) {
                                    report(finalUrl, 'XHR-CT');
                                } else if ((!this.responseType || this.responseType === 'text') &&
                                    typeof this.responseText === 'string' &&
                                    this.responseText.length > 10 &&
                                    this.responseText.trim().indexOf('#EXTM3U') === 0) {
                                    report(finalUrl, 'M3U8');
                                }
                            } catch(e) {}
                        });
                    } catch(e) {}
                    return origSend.apply(this, arguments);
                };
            } catch(e) {}

            // Hook window.fetch + response Content-Type detection
            try {
                if (typeof window.fetch === 'function') {
                    var origFetch = window.fetch;
                    window.fetch = function(input) {
                        var reqUrl = '';
                        try {
                            reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                            if (looksLikeMedia(reqUrl)) report(reqUrl, 'Fetch');
                        } catch(e) {}
                        var p = origFetch.apply(this, arguments);
                        try {
                            if (p && typeof p.then === 'function') {
                                p.then(function(res) {
                                    try {
                                        if (!res || !res.headers) return;
                                        var ct = (res.headers.get('content-type') || '').toLowerCase();
                                        var finalUrl = res.url || reqUrl;
                                        if (ct.indexOf('mpegurl') !== -1 || ct.indexOf('video/') !== -1) {
                                            report(finalUrl, 'Fetch-CT');
                                        }
                                    } catch(e) {}
                                }).catch(function() {});
                            }
                        } catch(e) {}
                        return p;
                    };
                }
            } catch(e) {}

            function scanDom() {
                // 1. <video>, <source>, <track>
                deepQueryAll('video').forEach(function(v) {
                    if (v.currentSrc) report(v.currentSrc, 'Video');
                    if (v.src) report(v.src, 'Video');
                    deepQueryAll('source', v).forEach(function(s) {
                        if (s.src) report(s.src, s.type || 'Source');
                    });
                    deepQueryAll('track', v).forEach(function(t) {
                        if (t.src) report(t.src, t.label || t.srclang || 'Subtitle');
                    });
                    if (v.hls && v.hls.url) report(v.hls.url, 'HLS.js');
                });

                // 2. JWPlayer
                try {
                    if (typeof jwplayer !== 'undefined') {
                        var p = jwplayer();
                        if (p && p.getPlaylistItem) {
                            var item = p.getPlaylistItem();
                            if (item && item.sources) {
                                item.sources.forEach(function(s) {
                                    if (s.file) report(s.file, s.label || 'JWPlayer');
                                });
                            }
                            if (item && item.tracks) {
                                item.tracks.forEach(function(t) {
                                    if (t.file) report(t.file, t.label || 'Subtitle');
                                });
                            }
                        }
                    }
                } catch(e) {}

                // 3. Video.js / Global HLS
                try {
                    if (window.videojs && window.videojs.players) {
                        Object.values(window.videojs.players).forEach(function(p) {
                            if (p && p.src && p.src()) report(p.src(), 'Video.js');
                        });
                    }
                    if (window.hls && window.hls.url) report(window.hls.url, 'HLS.js');
                } catch(e) {}
            }

            try {
                if (document.body) {
                    var obs = new MutationObserver(function() { scanDom(); });
                    obs.observe(document.body, {
                        childList: true, subtree: true,
                        attributes: true, attributeFilter: ['src']
                    });
                }
            } catch(e) {}

            scanDom();
            setInterval(scanDom, 2500);
            return 'OK';
        })();
    """.trimIndent()

    /** Pauses all in-page HTML5 videos so audio does not overlap with CloudStream's player. */
    val PAUSE_ALL_MEDIA_JS = """
        (function() {
            try {
                document.querySelectorAll('video, audio').forEach(function(m) {
                    try { m.pause(); } catch(e) {}
                });
            } catch(e) {}
        })();
    """.trimIndent()
}

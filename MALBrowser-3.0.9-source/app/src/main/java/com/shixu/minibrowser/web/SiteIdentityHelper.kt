package com.shixu.minibrowser.web

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.cefrium.CefriumBrowser
import com.caverock.androidsvg.SVG
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object SiteIdentityHelper {

    data class PageMeta(
        val bestTitle: String,
        val rawTitle: String,
        val iconUrls: List<String>,
        val name: String = "",
        val shortName: String = "",
        val startUrl: String? = null,
        val scope: String? = null
    ) {
        val iconUrl: String?
            get() = iconUrls.firstOrNull()
    }

    private data class ManifestMeta(
        val titleCandidates: List<String>,
        val iconUrls: List<String>
    )

    /**
     * Read identity data from the loaded DOM, then (when present) enrich it from
     * the PWA manifest. The callback can run twice: once immediately with DOM data
     * and once with higher-quality manifest data.
     */
    fun requestPageMeta(webView: WebView, pageUrl: String, onResult: (PageMeta) -> Unit) {
        val script = """
            (function(){
              function text(sel, attr){
                var node = document.querySelector(sel);
                if (!node) return '';
                if (attr) return String(node.getAttribute(attr) || '').trim();
                return String(node.textContent || '').trim();
              }
              function abs(url){
                try { return url ? new URL(url, document.baseURI).href : ''; } catch(e) { return ''; }
              }
              function maxSize(value){
                if (!value || value === 'any') return 0;
                var best = 0;
                String(value).split(/\s+/).forEach(function(part){
                  var m = part.match(/^(\d+)x(\d+)$/i);
                  if (m) best = Math.max(best, parseInt(m[1] || '0',10), parseInt(m[2] || '0',10));
                });
                return best;
              }

              var title = String(document.title || '').slice(0,512).trim();
              var appName = text('meta[name="application-name"]', 'content');
              var appleTitle = text('meta[name="apple-mobile-web-app-title"]', 'content');
              var ogSite = text('meta[property="og:site_name"]', 'content');
              var ogTitle = text('meta[property="og:title"]', 'content');
              var twitterTitle = text('meta[name="twitter:title"]', 'content');
              var h1 = text('h1', null);
              var manifestUrl = abs(text('link[rel~="manifest"]', 'href'));

              var icons = [];
              var iconBytes = 0;
              Array.prototype.slice.call(document.querySelectorAll('link[rel]')).forEach(function(node){
                var rel = String(node.getAttribute('rel') || '').toLowerCase();
                if (rel.indexOf('icon') < 0) return;
                var href = abs(node.getAttribute('href'));
                if (!href || href.length > 196608 || icons.length >= 12 || iconBytes + href.length > 262144) return;
                iconBytes += href.length;
                var score = maxSize(node.getAttribute('sizes'));
                if (rel.indexOf('apple-touch-icon') >= 0) score += 10000;
                else if (rel.indexOf('shortcut') >= 0) score += 2000;
                else score += 5000;
                icons.push({u:href,s:score});
              });
              icons.sort(function(a,b){ return b.s-a.s; });

              var iconUrls = [];
              icons.forEach(function(item){ if (iconUrls.indexOf(item.u) < 0) iconUrls.push(item.u); });

              var origin = '';
              try { origin = location.origin; } catch(e) {}
              if (origin) {
                [
                  '/apple-touch-icon.png',
                  '/favicon-192.png',
                  '/favicon.png',
                  '/favicon.ico'
                ].forEach(function(path){
                  var u = origin + path;
                  if (iconUrls.indexOf(u) < 0) iconUrls.push(u);
                });
              }

              var payload = {
                title: title,
                candidates: [title, ogTitle, appName, appleTitle, twitterTitle, ogSite, h1],
                iconUrls: iconUrls,
                manifestUrl: manifestUrl
              };
              return JSON.stringify(payload);
            })();
        """.trimIndent()

        webView.evaluateJavascript(script) { raw ->
            val decoded = decodeJsResult(raw).orEmpty()
            val json = runCatching { JSONObject(decoded) }.getOrNull()
            if (json == null) {
                onResult(
                    PageMeta(
                        cleanDisplayName(null, pageUrl),
                        "",
                        defaultIconCandidates(pageUrl)
                    )
                )
                return@evaluateJavascript
            }

            val rawTitle = json.optString("title").trim()
            val domCandidates = json.optJSONArray("candidates").toStringList()
            val domIcons = (json.optJSONArray("iconUrls").toStringList() + defaultIconCandidates(pageUrl)).distinct()
            val domMeta = PageMeta(
                bestTitle = chooseBestTitle(domCandidates, pageUrl),
                rawTitle = cleanDisplayName(rawTitle, pageUrl),
                iconUrls = domIcons
            )
            onResult(domMeta)

            val manifestUrl = json.optString("manifestUrl").trim().takeIf { it.isNotBlank() } ?: return@evaluateJavascript
            if (Uri.parse(manifestUrl).host.orEmpty().let { it.endsWith(".mal.invalid") || it.endsWith("-mal.invalid") }) return@evaluateJavascript
            val userAgent = runCatching { webView.settings.userAgentString }.getOrNull().orEmpty()
            val cookie = runCatching { CookieManager.getInstance().getCookie(manifestUrl) }.getOrNull()

            Thread {
                val manifest = fetchManifest(manifestUrl, userAgent, cookie, pageUrl) ?: return@Thread
                val enrichedTitle = chooseBestTitle(domCandidates + manifest.titleCandidates, pageUrl)
                val enrichedIcons = (manifest.iconUrls + domIcons).distinct()
                val enriched = PageMeta(enrichedTitle, domMeta.rawTitle, enrichedIcons)
                if (enriched != domMeta) {
                    Handler(Looper.getMainLooper()).post { onResult(enriched) }
                }
            }.start()
        }
    }

    /**
     * Collects metadata inside the active Chromium document. Fetching the manifest from
     * the page context preserves the browser's origin, cookies and local-site content server.
     */
    fun requestChromiumPageMeta(
        browser: CefriumBrowser,
        pageUrl: String,
        onResult: (PageMeta?) -> Unit
    ) {
        if (browser.isClosed()) {
            onResult(null)
            return
        }
        val resultKey = JSONObject.quote("malChromiumMeta_" + System.nanoTime())
        val script = """
            (function(){
              var key = $resultKey;
              window[key] = null;
              var done = false;
              var timer = setTimeout(function(){ finish(null); }, 2600);
              var payload = {
                title: String(document.title || '').slice(0,512).trim(),
                appName: '',
                appleTitle: '',
                ogSite: '',
                ogTitle: '',
                twitterTitle: '',
                h1: '',
                name: '',
                shortName: '',
                startUrl: '',
                scope: '',
                candidates: [],
                iconUrls: []
              };
              function text(selector, attr) {
                var node = document.querySelector(selector);
                if (!node) return '';
                return String(attr ? node.getAttribute(attr) || '' : node.textContent || '').trim();
              }
              function absolute(value, base) {
                try { return value ? new URL(value, base || document.baseURI).href : ''; }
                catch(e) { return ''; }
              }
              function sizeScore(value) {
                var best = 0;
                String(value || '').split(/\s+/).forEach(function(part){
                  var match = part.match(/^(\d+)x(\d+)$/i);
                  if (match) best = Math.max(best, parseInt(match[1],10) || 0, parseInt(match[2],10) || 0);
                });
                return Math.min(best, 4096);
              }
              function addIcon(url, score) {
                if (!url || url.length > 196608 || payload.iconUrls.length >= 24) return;
                payload.iconUrls.push({url:url,score:score});
              }
              function finish(manifest) {
                if (done) return;
                done = true;
                clearTimeout(timer);
                if (manifest && typeof manifest === 'object') {
                  payload.name = String(manifest.name || '').trim();
                  payload.shortName = String(manifest.short_name || '').trim();
                  payload.startUrl = absolute(manifest.start_url || '', payload.manifestUrl);
                  payload.scope = absolute(manifest.scope || '', payload.manifestUrl);
                  (Array.isArray(manifest.icons) ? manifest.icons : []).slice(0,64).forEach(function(icon){
                    if (!icon || typeof icon !== 'object') return;
                    var purpose = String(icon.purpose || 'any').toLowerCase().split(/\s+/);
                    var score = 30000 + sizeScore(icon.sizes);
                    if (purpose.indexOf('any') >= 0) score += 300;
                    else if (purpose.indexOf('maskable') >= 0) score += 200;
                    addIcon(absolute(icon.src || '', payload.manifestUrl), score);
                  });
                }
                payload.candidates = [
                  payload.title, payload.shortName, payload.name, payload.appleTitle,
                  payload.appName, payload.ogTitle, payload.ogSite, payload.twitterTitle, payload.h1
                ];
                var seen = {};
                payload.iconUrls = payload.iconUrls
                  .sort(function(a,b){ return b.score-a.score; })
                  .map(function(item){ return item.url; })
                  .filter(function(url){ if (seen[url]) return false; seen[url]=true; return true; });
                window[key] = JSON.stringify(payload);
              }
              payload.appName = text('meta[name="application-name"]','content');
              payload.appleTitle = text('meta[name="apple-mobile-web-app-title"]','content');
              payload.ogSite = text('meta[property="og:site_name"]','content');
              payload.ogTitle = text('meta[property="og:title"]','content');
              payload.twitterTitle = text('meta[name="twitter:title"]','content');
              payload.h1 = text('h1', null);
              payload.manifestUrl = absolute(text('link[rel~="manifest"]','href'));
              Array.prototype.slice.call(document.querySelectorAll('link[rel]')).forEach(function(node){
                var rel = String(node.getAttribute('rel') || '').toLowerCase().split(/\s+/);
                if (!rel.some(function(value){ return value.indexOf('icon') >= 0; })) return;
                var score = sizeScore(node.getAttribute('sizes'));
                if (rel.some(function(value){ return value.indexOf('apple-touch-icon') >= 0; })) score += 20000;
                else if (rel.indexOf('shortcut') >= 0) score += 12000;
                else score += 10000;
                addIcon(absolute(node.getAttribute('href') || ''), score);
              });
              try {
                if (location.origin && location.origin !== 'null') {
                  ['/apple-touch-icon.png','/favicon-192.png','/favicon.png','/favicon.ico'].forEach(function(path){
                    addIcon(absolute(path), 1000);
                  });
                }
              } catch(e) {}
              if (!payload.manifestUrl) { finish(null); return; }
              fetch(payload.manifestUrl, {credentials:'include', cache:'no-store'})
                .then(function(response){ if (!response.ok) throw new Error('manifest ' + response.status); return response.json(); })
                .then(function(manifest){ finish(manifest); })
                .catch(function(){ finish(null); });
            })();
        """.trimIndent()
        val handler = Handler(Looper.getMainLooper())
        var polls = 0
        fun collect() {
            if (browser.isClosed() || browser.url != pageUrl) {
                onResult(null)
                return
            }
            val read = "(function(){var value=window[$resultKey];if(typeof value==='string')delete window[$resultKey];return value;})()"
            browser.evaluateJavaScript(read) { raw ->
                val decoded = decodeJsResult(raw)
                if (decoded == null) {
                    if (++polls >= 36) {
                        onResult(null)
                    } else {
                        handler.postDelayed({ collect() }, 100L)
                    }
                    return@evaluateJavaScript
                }
                val json = runCatching { JSONObject(decoded) }.getOrNull()
                if (json == null) {
                    onResult(null)
                    return@evaluateJavaScript
                }
                val candidates = json.optJSONArray("candidates").toStringList()
                val icons = (json.optJSONArray("iconUrls").toStringList() + defaultIconCandidates(pageUrl)).distinct()
                val rawTitle = json.optString("title").trim()
                onResult(
                    PageMeta(
                        bestTitle = chooseBestTitle(candidates, pageUrl),
                        rawTitle = rawTitle,
                        iconUrls = icons,
                        name = json.optString("name").trim(),
                        shortName = json.optString("shortName").trim(),
                        startUrl = json.optString("startUrl").takeIf(String::isNotBlank),
                        scope = json.optString("scope").takeIf(String::isNotBlank)
                    )
                )
            }
        }
        browser.evaluateJavaScript(script) { collect() }
    }

    /**
     * Uses Chromium's image loader first (including formats Android BitmapFactory cannot
     * decode), then rasterizes candidates in the document for SVG/data-URI and local icons.
     */
    fun fetchBestBitmapForChromium(
        browser: CefriumBrowser,
        pageUrl: String,
        urls: List<String>,
        onResult: (Bitmap?) -> Unit
    ) {
        val candidates = urls.map(String::trim)
            .filter { it.isNotBlank() && it.length <= 196608 }
            .distinct()
            .take(16)
        if (candidates.isEmpty()) {
            onResult(null)
            return
        }
        val delivered = AtomicBoolean(false)
        fun finish(bitmap: Bitmap?, terminal: Boolean = false) {
            if (bitmap != null && bitmap.width > 0 && bitmap.height > 0) {
                if (delivered.compareAndSet(false, true)) onResult(bitmap)
            } else if (terminal || browser.isClosed() || browser.url != pageUrl) {
                if (delivered.compareAndSet(false, true)) onResult(null)
            }
        }

        val chromiumRasterCandidates = candidates.filter { candidate ->
            candidate.startsWith("data:", true) ||
                isLocalPageAsset(candidate) ||
                (isSvgCandidate(candidate) && !isRemoteHttpUrl(candidate))
        }

        fun finishAfterImageLoaders() {
            if (browser.isClosed() || browser.url != pageUrl) {
                finish(null, terminal = true)
            } else if (chromiumRasterCandidates.isNotEmpty()) {
                rasterizeChromiumCandidates(browser, pageUrl, chromiumRasterCandidates) {
                    finish(it, terminal = true)
                }
            } else {
                finish(null, terminal = true)
            }
        }

        var index = 0
        fun tryNext() {
            if (delivered.get()) return
            if (browser.isClosed() || browser.url != pageUrl) {
                finish(null, terminal = true)
                return
            }
            if (index >= candidates.size) {
                finishAfterImageLoaders()
                return
            }
            val candidate = candidates[index++]

            if (isSvgDataUri(candidate)) {
                rasterizeChromiumCandidates(browser, pageUrl, listOf(candidate)) { bitmap ->
                    if (bitmap != null) finish(bitmap)
                    else rasterizeInlineSvg(browser.getSurfaceContainer().context, candidate) { isolated ->
                        if (isolated != null) finish(isolated) else tryNext()
                    }
                }
                return
            }

            if (candidate.startsWith("data:image/", true)) {
                val decoded = decodeDataUrl(candidate)
                if (decoded != null) {
                    finish(decoded)
                    return
                }
            }

            // Remote raster icons are fetched natively with the page referer/cookies.
            // This avoids relying on CEF's image-download callback for cross-origin CDNs.
            if (isRemoteHttpUrl(candidate) && !isSvgCandidate(candidate)) {
                fetchBestBitmapAsync(listOf(candidate), userAgent = null, referer = pageUrl) { bitmap ->
                    if (bitmap != null) {
                        finish(bitmap)
                    } else {
                        runCatching {
                            browser.downloadImage(candidate, 192) { _, browserBitmap ->
                                if (browserBitmap != null) finish(browserBitmap) else tryNext()
                            }
                        }.onFailure { tryNext() }
                    }
                }
                return
            }

            runCatching {
                browser.downloadImage(candidate, 192) { _, bitmap ->
                    if (bitmap != null) finish(bitmap) else tryNext()
                }
            }.onFailure { tryNext() }
        }
        tryNext()
    }

    private fun rasterizeChromiumCandidates(
        browser: CefriumBrowser,
        pageUrl: String,
        urls: List<String>,
        onResult: (Bitmap?) -> Unit
    ) {
        val resultKey = JSONObject.quote("malChromiumIcon_" + System.nanoTime())
        val encodedUrls = JSONArray().apply { urls.forEach { put(it) } }.toString()
        val script = """
            (function(){
              var key = $resultKey;
              var urls = $encodedUrls;
              window[key] = null;
              var finished = false;
              function done(value) {
                if (finished) return;
                finished = true;
                window[key] = value || '';
              }
              function normalizeImageUrl(value) {
                if (!/^data:image\/svg\+xml/i.test(value)) return value;
                var comma = value.indexOf(',');
                if (comma < 0 || /;base64/i.test(value.slice(0,comma))) return value;
                var body = value.slice(comma + 1);
                try { body = decodeURIComponent(body.replace(/%(?![0-9a-f]{2})/ig, '%25')); } catch(error) {}
                return value.slice(0,comma + 1) + encodeURIComponent(body);
              }
              function tryAt(index) {
                if (index >= urls.length) { done(''); return; }
                var image = new Image();
                var timer = setTimeout(function(){ cleanup(); tryAt(index + 1); }, 1800);
                function cleanup() {
                  clearTimeout(timer);
                  image.onload = null;
                  image.onerror = null;
                }
                image.onload = function() {
                  try {
                    cleanup();
                    var width = image.naturalWidth || image.width || 192;
                    var height = image.naturalHeight || image.height || 192;
                    var size = 192;
                    var canvas = document.createElement('canvas');
                    canvas.width = size;
                    canvas.height = size;
                    var context = canvas.getContext('2d');
                    if (!context) throw new Error('canvas unavailable');
                    var scale = Math.min(size / Math.max(1,width), size / Math.max(1,height));
                    var drawWidth = Math.max(1, Math.round(width * scale));
                    var drawHeight = Math.max(1, Math.round(height * scale));
                    context.clearRect(0,0,size,size);
                    context.drawImage(image, Math.round((size-drawWidth)/2), Math.round((size-drawHeight)/2), drawWidth, drawHeight);
                    done(canvas.toDataURL('image/png'));
                  } catch(error) {
                    tryAt(index + 1);
                  }
                };
                image.onerror = function(){ cleanup(); tryAt(index + 1); };
                image.src = normalizeImageUrl(urls[index]);
              }
              tryAt(0);
            })();
        """.trimIndent()
        val handler = Handler(Looper.getMainLooper())
        var polls = 0
        fun collect() {
            if (browser.isClosed() || browser.url != pageUrl) {
                onResult(null)
                return
            }
            val read = "(function(){var value=window[$resultKey];if(typeof value==='string')delete window[$resultKey];return value;})()"
            browser.evaluateJavaScript(read) { raw ->
                val value = decodeJsResult(raw)
                if (value == null) {
                    if (++polls >= 60) onResult(null)
                    else handler.postDelayed({ collect() }, 100L)
                } else {
                    onResult(value.takeIf { it.isNotBlank() && it.length <= 512000 }?.let(::decodeDataUrl))
                }
            }
        }
        browser.evaluateJavaScript(script) { collect() }
    }

    fun fetchBitmapAsync(url: String, onResult: (Bitmap?) -> Unit) {
        fetchBestBitmapAsync(listOf(url), null, null, onResult)
    }

    /**
     * Resolve a page icon using both native HTTP decoding and the live WebView.
     * The WebView path is important for SVG favicons (very common on Vite/Netlify),
     * which Android BitmapFactory cannot decode directly.
     */
    fun fetchBestBitmapForPage(
        webView: WebView,
        urls: List<String>,
        referer: String? = null,
        onResult: (Bitmap?) -> Unit
    ) {
        val candidates = urls.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(16)
        val leadingSvg = candidates.firstOrNull()?.takeIf(::isSvgDataUri)
        if (leadingSvg == null) {
            fetchPageIconCandidates(webView, candidates, referer, onResult)
        } else {
            rasterizeInlineSvg(webView.context, leadingSvg) { bitmap ->
                if (bitmap != null) onResult(bitmap)
                else fetchPageIconCandidates(webView, candidates.drop(1), referer, onResult)
            }
        }
    }

    private fun fetchPageIconCandidates(
        webView: WebView,
        candidates: List<String>,
        referer: String?,
        onResult: (Bitmap?) -> Unit
    ) {
        // Local-site URLs are intentionally not fetched with HttpURLConnection. Rasterize
        // them inside the page origin instead, including PNG/JPEG/WebP/ICO as well as SVG.
        val pageRasterCandidates = candidates.filter {
            isSvgCandidate(it) || isLocalPageAsset(it)
        }.distinct().take(16)
        val remaining = AtomicInteger(if (pageRasterCandidates.isNotEmpty()) 2 else 1)
        val delivered = AtomicBoolean(false)

        fun finish(bitmap: Bitmap?) {
            if (bitmap != null && delivered.compareAndSet(false, true)) {
                onResult(bitmap)
                return
            }
            if (remaining.decrementAndGet() == 0 && delivered.compareAndSet(false, true)) {
                onResult(null)
            }
        }

        // Inline SVGs can contain <text> and emoji. Let the page's Chromium renderer
        // rasterize them instead of accepting AndroidSVG's possibly incomplete text output.
        val nativeCandidates = candidates.filterNot(::isSvgDataUri)
        fetchBestBitmapAsync(
            urls = nativeCandidates,
            userAgent = runCatching { webView.settings.userAgentString }.getOrNull(),
            referer = referer
        ) { finish(it) }

        if (pageRasterCandidates.isNotEmpty()) {
            rasterizePageImageCandidates(webView, pageRasterCandidates) { finish(it) }
        }
    }

    /** Try multiple icon URLs in order and return the first decodable bitmap. */
    fun fetchBestBitmapAsync(
        urls: List<String>,
        userAgent: String? = null,
        referer: String? = null,
        onResult: (Bitmap?) -> Unit
    ) {
        val candidates = urls.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(12)
        Thread {
            var result: Bitmap? = null
            for (url in candidates) {
                result = runCatching { fetchBitmap(url, userAgent, referer) }.getOrNull()
                if (result != null && result.width > 0 && result.height > 0) break
            }
            Handler(Looper.getMainLooper()).post { onResult(result) }
        }.start()
    }

    /**
     * Decode an embedded SVG as an image in a blank document. This supports browser font and
     * emoji rendering before the imported site opens or runs its own scripts.
     */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    internal fun rasterizeInlineSvg(context: Context, url: String, onResult: (Bitmap?) -> Unit) {
        if (!isSvgDataUri(url) || url.length > 512_000) {
            onResult(null)
            return
        }
        val web = runCatching { WebView(context.applicationContext) }.getOrNull()
        if (web == null) {
            onResult(null)
            return
        }
        val handler = Handler(Looper.getMainLooper())
        var finished = false
        fun finish(bitmap: Bitmap?) {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            handler.post {
                runCatching { web.destroy() }
                onResult(bitmap)
            }
        }

        runCatching {
            web.settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
            }
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, pageUrl: String?) {
                    if (finished) return
                    rasterizePageImageCandidates(view, listOf(url), isCancelled = { finished }) { finish(it) }
                }
            }
            handler.postDelayed({ finish(null) }, 4_000L)
            web.loadDataWithBaseURL(null, "<!doctype html><meta charset=utf-8>", "text/html", "UTF-8", null)
        }.onFailure { finish(null) }
    }

    private fun rasterizePageImageCandidates(
        webView: WebView,
        urls: List<String>,
        isCancelled: () -> Boolean = { false },
        onResult: (Bitmap?) -> Unit
    ) {
        if (urls.isEmpty()) {
            onResult(null)
            return
        }
        val page = webView.url
        val resultKey = JSONObject.quote("malIcon_" + System.nanoTime())
        val array = JSONArray().apply { urls.forEach { put(it) } }.toString()
        val script = """
            (function(){
              var urls = $array;
              window[$resultKey] = null;
              var finished = false;
              function done(value){ if (finished) return; finished = true; window[$resultKey] = value || ''; }
              function normalizeImageUrl(value){
                if (!/^data:image\/svg\+xml/i.test(value)) return value;
                var comma = value.indexOf(',');
                if (comma < 0 || /;base64/i.test(value.slice(0,comma))) return value;
                var body = value.slice(comma + 1);
                try { body = decodeURIComponent(body.replace(/%(?![0-9a-f]{2})/ig, '%25')); } catch(e) {}
                return value.slice(0,comma + 1) + encodeURIComponent(body);
              }
              function tryAt(index){
                if (index >= urls.length) { done(''); return; }
                var img = new Image();
                var timer = setTimeout(function(){ cleanup(); tryAt(index + 1); }, 1800);
                function cleanup(){ clearTimeout(timer); img.onload = null; img.onerror = null; }
                img.onload = function(){
                  try {
                    cleanup();
                    var w = img.naturalWidth || img.width || 192;
                    var h = img.naturalHeight || img.height || 192;
                    var size = 192;
                    var canvas = document.createElement('canvas');
                    canvas.width = size; canvas.height = size;
                    var ctx = canvas.getContext('2d');
                    ctx.clearRect(0,0,size,size);
                    var scale = Math.min(size / Math.max(1,w), size / Math.max(1,h));
                    var dw = Math.max(1, Math.round(w * scale));
                    var dh = Math.max(1, Math.round(h * scale));
                    ctx.drawImage(img, Math.round((size-dw)/2), Math.round((size-dh)/2), dw, dh);
                    done(canvas.toDataURL('image/png'));
                  } catch(e) { tryAt(index + 1); }
                };
                img.onerror = function(){ cleanup(); tryAt(index + 1); };
                try {
                  var target = new URL(urls[index], document.baseURI);
                  if (target.protocol !== 'data:' && target.origin !== location.origin) img.crossOrigin = 'anonymous';
                } catch(e) {}
                img.src = normalizeImageUrl(urls[index]);
              }
              tryAt(0);
            })();
        """.trimIndent()
        val handler = Handler(Looper.getMainLooper())
        fun collect(remaining: Int) {
            if (isCancelled()) return
            if (remaining <= 0 || webView.url != page) { onResult(null); return }
            val read = "(function(){var v=window[$resultKey];if(typeof v==='string')delete window[$resultKey];return v;})()"
            webView.evaluateJavascript(read) { raw ->
                if (raw == null || raw == "null") handler.postDelayed({ collect(remaining - 1) }, 160)
                else onResult(decodeJsResult(raw)?.takeIf { it.length <= 300000 }?.let(::decodeDataUrl))
            }
        }
        webView.evaluateJavascript(script) { collect(48) }
    }

    fun createFallbackIcon(context: Context, label: String, url: String): Bitmap {
        val size = (48 * context.resources.displayMetrics.density).toInt().coerceAtLeast(96)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val background = paint(Color.parseColor(pickBackground(url)))
        val inset = size * 0.06f
        canvas.drawRoundRect(RectF(inset, inset, size - inset, size - inset), size * 0.26f, size * 0.26f, background)

        val text = firstGlyph(label, url)
        val textPaint = paint(Color.WHITE).apply {
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
            textSize = size * 0.40f
            isFakeBoldText = true
        }
        val x = size / 2f
        val y = size / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(text, x, y, textPaint)
        return bitmap
    }

    fun cleanDisplayName(raw: String?, url: String): String {
        val fallback = hostDisplayName(url)
        val candidate = raw.orEmpty().trim()
            .replace(Regex("\\s*[|｜·•]\\s*[^|｜·•]{1,30}$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return when {
            candidate.isBlank() || isGenericTitle(candidate, url) -> fallback
            candidate.length > 40 -> candidate.take(40).trim()
            else -> candidate
        }
    }

    private fun chooseBestTitle(candidates: List<String>, url: String): String {
        val fallback = hostDisplayName(url)
        for (raw in candidates) {
            val value = raw.trim().replace(Regex("\\s+"), " ")
            if (value.isBlank() || isGenericTitle(value, url)) continue
            val cleaned = cleanDisplayName(value, url)
            if (cleaned.isNotBlank() && !isGenericTitle(cleaned, url)) return cleaned
        }
        return fallback
    }

    private fun hostDisplayName(url: String): String {
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
            .removePrefix("www.")
        if (host.isBlank()) return "网页"

        // For hosted sites such as xxx.netlify.app, use the project subdomain
        // rather than the hosting provider name.
        val label = when {
            host.endsWith(".netlify.app", ignoreCase = true) -> host.dropLast(".netlify.app".length).substringBefore('.')
            host.endsWith(".vercel.app", ignoreCase = true) -> host.dropLast(".vercel.app".length).substringBefore('.')
            host.endsWith(".pages.dev", ignoreCase = true) -> host.dropLast(".pages.dev".length).substringBefore('.')
            host.endsWith(".github.io", ignoreCase = true) -> host.dropLast(".github.io".length).substringBefore('.')
            else -> host.substringBefore('.').removeSuffix("-mal")
        }
        return humanize(label).ifBlank { "网页" }
    }

    private fun humanize(raw: String): String {
        val normalized = raw.replace(Regex("[-_]+"), " ").replace(Regex("\\s+"), " ").trim()
        if (normalized.isBlank()) return ""
        return normalized.split(' ').joinToString(" ") { part ->
            if (part.any { it.isUpperCase() } || part.any { it.isDigit() }) part
            else part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }

    private fun isGenericTitle(value: String, url: String): Boolean {
        val normalized = value.trim().lowercase().replace(Regex("\\s+"), " ")
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("").lowercase()
        val generic = setOf(
            "home", "homepage", "index", "untitled", "document", "website", "web app",
            "react app", "vite + react", "vite react", "next.js", "nextjs", "nuxt app",
            "vue app", "svelte app", "netlify app", "new tab", "网页"
        )
        return normalized in generic || normalized == host || normalized == "www.$host"
    }

    private fun fetchManifest(manifestUrl: String, userAgent: String?, cookie: String?, referer: String?): ManifestMeta? {
        val text = httpGetText(manifestUrl, userAgent, cookie, referer) ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val titles = listOf(json.optString("short_name"), json.optString("name")).filter { it.isNotBlank() }

        val icons = mutableListOf<Pair<Int, String>>()
        val array = json.optJSONArray("icons")
        if (array != null) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val src = item.optString("src").trim()
                if (src.isBlank()) continue
                val resolved = resolveUrl(manifestUrl, src) ?: continue
                val score = iconSizeScore(item.optString("sizes")) +
                    if (item.optString("purpose").contains("maskable", ignoreCase = true)) 500 else 0
                icons += score to resolved
            }
        }
        return ManifestMeta(
            titleCandidates = titles,
            iconUrls = icons.sortedByDescending { it.first }.map { it.second }.distinct()
        )
    }

    private fun iconSizeScore(sizes: String): Int {
        var best = 0
        Regex("(\\d+)x(\\d+)", RegexOption.IGNORE_CASE).findAll(sizes).forEach { match ->
            best = maxOf(best, match.groupValues[1].toIntOrNull() ?: 0, match.groupValues[2].toIntOrNull() ?: 0)
        }
        return best
    }

    private fun defaultIconCandidates(pageUrl: String): List<String> {
        val uri = runCatching { Uri.parse(pageUrl) }.getOrNull() ?: return emptyList()
        val scheme = uri.scheme ?: return emptyList()
        val authority = uri.encodedAuthority ?: return emptyList()
        val origin = "$scheme://$authority"
        return listOf(
            "$origin/apple-touch-icon.png",
            "$origin/favicon-192.png",
            "$origin/favicon.svg",
            "$origin/favicon.png",
            "$origin/favicon.ico"
        )
    }


    internal fun isSvgDataUri(url: String): Boolean =
        url.startsWith("data:", true) &&
            url.substringBefore(',').contains("image/svg", true)

    private fun isRemoteHttpUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host.orEmpty().lowercase()
        return (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
            host.isNotBlank() && !host.endsWith(".mal.invalid") && !host.endsWith("-mal.invalid")
    }

    private fun isSvgCandidate(url: String): Boolean {
        if (isSvgDataUri(url)) return true
        return Regex("\\.svg(?:[?#].*)?$", RegexOption.IGNORE_CASE).containsMatchIn(url)
    }

    private fun isLocalPageAsset(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host.orEmpty().lowercase()
        return uri.scheme.equals("file", true) ||
            host.endsWith(".mal.invalid") || host.endsWith("-mal.invalid")
    }

    private fun fetchBitmap(url: String, userAgent: String?, referer: String?): Bitmap? {
        if (url.startsWith("data:", ignoreCase = true)) return decodeDataUrl(url)
        if (isSvgCandidate(url)) return null

        if (Uri.parse(url).host.orEmpty().let { it.endsWith(".mal.invalid") || it.endsWith("-mal.invalid") }) return null
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 2500
            readTimeout = 3500
            setRequestProperty("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
        }
        connection.connect()
        if (connection.responseCode !in 200..299) {
            connection.disconnect()
            return null
        }
        val contentType = connection.contentType.orEmpty().lowercase()
        if (contentType.contains("svg")) {
            connection.disconnect()
            return null
        }
        return try {
            connection.inputStream.use { SmallImage.limited(it, 2 * 1024 * 1024)?.let(SmallImage::decode) }
        } finally { connection.disconnect() }
    }

    fun decodeSvgFile(file: java.io.File): Bitmap? = runCatching {
        if (!file.isFile || file.length() !in 1..(2L * 1024L * 1024L)) return@runCatching null
        rasterizeSvg(file.readBytes())
    }.getOrNull()

    /**
     * ICO files commonly contain one or more PNG payloads. Decode those directly;
     * DIB-only ICOs are left for Chromium's image decoder when the page is opened.
     */
    fun decodeIcoFile(file: java.io.File): Bitmap? = runCatching {
        if (!file.isFile || file.length() !in 22..(2L * 1024L * 1024L)) return@runCatching null
        val bytes = file.readBytes()
        fun u16(offset: Int): Int =
            (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
        fun u32(offset: Int): Long =
            (bytes[offset].toLong() and 0xffL) or
                ((bytes[offset + 1].toLong() and 0xffL) shl 8) or
                ((bytes[offset + 2].toLong() and 0xffL) shl 16) or
                ((bytes[offset + 3].toLong() and 0xffL) shl 24)
        if (u16(0) != 0 || u16(2) != 1) return@runCatching null
        val count = u16(4).coerceIn(1, 256)
        data class IcoImage(val area: Int, val bits: Int, val offset: Int, val size: Int)
        val images = (0 until count).mapNotNull { index ->
            val entry = 6 + index * 16
            if (entry + 16 > bytes.size) return@mapNotNull null
            val width = (bytes[entry].toInt() and 0xff).let { if (it == 0) 256 else it }
            val height = (bytes[entry + 1].toInt() and 0xff).let { if (it == 0) 256 else it }
            val size = u32(entry + 8)
            val offset = u32(entry + 12)
            if (size <= 0L || size > Int.MAX_VALUE || offset < 0L ||
                offset > bytes.size.toLong() || offset + size > bytes.size.toLong()
            ) null else IcoImage(width * height, u16(entry + 6), offset.toInt(), size.toInt())
        }.sortedWith(compareByDescending<IcoImage> { it.area }.thenByDescending { it.bits })
        for (image in images) {
            val bitmap = BitmapFactory.decodeByteArray(bytes, image.offset, image.size)
            if (bitmap != null && bitmap.width > 0 && bitmap.height > 0) return@runCatching bitmap
        }
        null
    }.getOrNull()

    private fun rasterizeSvg(bytes: ByteArray): Bitmap? = runCatching {
        if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return@runCatching null
        val svg = SVG.getFromInputStream(java.io.ByteArrayInputStream(bytes))
        val bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        svg.renderToCanvas(Canvas(bitmap))
        bitmap
    }.getOrNull()

    private fun decodeDataUrlPayload(body: String): ByteArray? = runCatching {
        val output = java.io.ByteArrayOutputStream(body.length)
        var index = 0
        while (index < body.length) {
            if (body[index] == '%') {
                require(index + 2 < body.length) { "Invalid data URI escape" }
                val high = Character.digit(body[index + 1], 16)
                val low = Character.digit(body[index + 2], 16)
                require(high >= 0 && low >= 0) { "Invalid data URI escape" }
                output.write((high shl 4) or low)
                index += 3
            } else {
                val codePoint = body.codePointAt(index)
                output.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
                index += Character.charCount(codePoint)
            }
        }
        output.toByteArray()
    }.getOrNull()

    fun decodeDataUrl(url: String): Bitmap? {
        if (url.length > 512_000) return null
        val comma = url.indexOf(',')
        if (comma <= 0) return null
        val header = url.substring(0, comma).lowercase()
        val body = url.substring(comma + 1)
        val bytes = if (header.contains(";base64")) {
            runCatching { Base64.decode(body, Base64.DEFAULT) }.getOrNull()
        } else {
            decodeDataUrlPayload(body)
        } ?: return null
        return if (header.contains("image/svg")) rasterizeSvg(bytes) else SmallImage.decode(bytes)
    }

    private fun httpGetText(url: String, userAgent: String?, cookie: String?, referer: String?): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 2500
            readTimeout = 3500
            setRequestProperty("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: "Mozilla/5.0")
            setRequestProperty("Accept", "application/manifest+json,application/json,text/plain,*/*;q=0.5")
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
        connection.connect()
        if (connection.responseCode !in 200..299) {
            connection.disconnect()
            return null
        }
        return try {
            connection.inputStream.use { SmallImage.limited(it, 256 * 1024)?.toString(Charsets.UTF_8) }
        } finally { connection.disconnect() }
    }

    private fun resolveUrl(base: String, relative: String): String? = runCatching { URL(URL(base), relative).toString() }.getOrNull()

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val output = ArrayList<String>(length())
        for (i in 0 until length()) {
            val value = optString(i).trim()
            if (value.isNotBlank()) output += value
        }
        return output
    }

    private fun decodeJsResult(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
    }

    private fun paint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    private fun firstGlyph(label: String, url: String): String {
        val source = label.trim().ifBlank {
            runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
        }
        val ch = source.firstOrNull { it.isLetterOrDigit() || it.code > 127 } ?: 'W'
        return ch.uppercase()
    }

    private fun pickBackground(url: String): String {
        val palette = listOf("#7A8AA0", "#8F7CA8", "#8E9E75", "#C08E6D", "#6F97A8", "#B18BA5")
        val index = (url.hashCode().absoluteValue) % palette.size
        return palette[index]
    }

    private val Int.absoluteValue: Int
        get() = if (this == Int.MIN_VALUE) 0 else kotlin.math.abs(this)
}

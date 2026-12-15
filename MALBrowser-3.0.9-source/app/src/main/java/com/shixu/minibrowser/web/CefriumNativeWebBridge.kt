package com.shixu.minibrowser.web

import android.content.Context
import com.cefrium.CefriumBrowser
import org.json.JSONObject

/**
 * Adapts MAL's existing native download/notification service to Cefrium's asynchronous
 * cefriumQuery bridge. The legacy WebView JavaScript interface remains unchanged.
 *
 * The any-origin policy intentionally matches the old WebView bridge's visibility to
 * every loaded page/frame. Keep the exposed command set narrow and validate every payload.
 */
internal class CefriumNativeWebBridge(
    context: Context,
    private val browserProvider: () -> CefriumBrowser?,
    notificationToggle: () -> Boolean,
    private val onPageScroll: () -> Unit = {}
) : AutoCloseable {
    private val delegate = NativeWebBridge(
        context = context,
        webViewProvider = { null },
        notificationToggle = notificationToggle,
        currentUrlProvider = { browserProvider()?.url.orEmpty() }
    )

    fun refreshNotificationState(browser: CefriumBrowser) {
        if (browser.isClosed()) return
        val enabled = if (delegate.notificationsEnabled()) "true" else "false"
        browser.evaluateJavaScript(
            "try { window.MALNative && window.MALNative.__setNotificationsEnabled(" + enabled + ") } catch(e) {}",
            null
        )
    }

    fun install(browser: CefriumBrowser) {
        browser.setQueryHandler(
            CefriumBrowser.QueryOriginPolicy.anyOrigin(),
            object : CefriumBrowser.QueryHandler {
                override fun onQuery(
                    queryId: Long,
                    request: String,
                    origin: String,
                    callback: CefriumBrowser.QueryCallback
                ): Boolean {
                    val result = handle(request)
                    callback.success(result)
                    return true
                }
            }
        )
        browser.addDocumentStartJavaScript(
            injectionScript(delegate.notificationsEnabled()),
            setOf("*")
        )
    }

    private fun handle(encoded: String): String {
        return runCatching {
            val request = JSONObject(encoded)
            val method = request.optString("method")
            val args = request.optJSONObject("args") ?: JSONObject()
            val result = when (method) {
                "showNotification" -> {
                    delegate.showNotification(
                        args.optString("title"),
                        args.optString("body"),
                        args.optString("tag")
                    )
                    JSONObject().put("ok", true)
                }
                "beginDownload" -> JSONObject().put(
                    "ok",
                    delegate.beginDownload(
                        args.optString("id"),
                        args.optString("fileName"),
                        args.optString("mimeType")
                    )
                )
                "appendDownloadChunk" -> JSONObject().put(
                    "ok",
                    delegate.appendDownloadChunk(
                        args.optString("id"),
                        args.optString("base64Chunk")
                    )
                )
                "finishDownload" -> JSONObject().put(
                    "ok",
                    delegate.finishDownload(args.optString("id"))
                )
                "cancelDownload" -> {
                    delegate.cancelDownload(args.optString("id"))
                    JSONObject().put("ok", true)
                }
                "currentUrl" -> JSONObject()
                    .put("ok", true)
                    .put("value", delegate.currentUrl())
                "pageScroll" -> {
                    onPageScroll()
                    JSONObject().put("ok", true)
                }
                else -> JSONObject()
                    .put("ok", false)
                    .put("error", "Unknown MAL native method")
            }
            result.toString()
        }.getOrElse { error ->
            JSONObject()
                .put("ok", false)
                .put("error", error.message ?: "MAL native bridge error")
                .toString()
        }
    }

    override fun close() {
        delegate.close()
    }

    private fun injectionScript(notificationsEnabled: Boolean): String = """
        (function(){
          if (window.__MAL_CEF_BRIDGE_INSTALLED__) return;
          window.__MAL_CEF_BRIDGE_INSTALLED__ = true;

          function nativeCall(method, args) {
            return new Promise(function(resolve, reject) {
              if (typeof window.cefriumQuery !== 'function') {
                reject(new Error('MAL native bridge is unavailable'));
                return;
              }
              window.cefriumQuery({
                request: JSON.stringify({method:method, args:args || {}}),
                onSuccess: function(raw) {
                  try {
                    var result = JSON.parse(raw);
                    if (result && result.ok === false) reject(new Error(result.error || 'MAL native call failed'));
                    else resolve(result);
                  } catch(e) { reject(e); }
                },
                onFailure: function(code, message) {
                  reject(new Error(message || ('MAL native error ' + code)));
                }
              });
            });
          }

          var malNotificationsEnabled = $notificationsEnabled;
          window.MALNative = {
            notificationsEnabled: function(){ return malNotificationsEnabled; },
            __setNotificationsEnabled: function(enabled){ malNotificationsEnabled = !!enabled; },
            showNotification: function(title, body, tag) {
              return nativeCall('showNotification', {title:String(title || '网页消息'), body:String(body || ''), tag:String(tag || '')});
            },
            beginDownload: function(id, fileName, mimeType) {
              return nativeCall('beginDownload', {id:id, fileName:fileName, mimeType:mimeType}).then(function(r){ return !!r.ok; });
            },
            appendDownloadChunk: function(id, base64Chunk) {
              return nativeCall('appendDownloadChunk', {id:id, base64Chunk:base64Chunk}).then(function(r){ return !!r.ok; });
            },
            finishDownload: function(id) {
              return nativeCall('finishDownload', {id:id}).then(function(r){ return !!r.ok; });
            },
            cancelDownload: function(id) {
              return nativeCall('cancelDownload', {id:id});
            },
            currentUrl: function(){ return location.href; }
          };

          function nativeNotify(title, options) {
            try {
              var body = options && options.body ? String(options.body) : '';
              var tag = options && options.tag ? String(options.tag) : '';
              window.MALNative.showNotification(String(title || '网页消息'), body, tag).catch(function(){});
            } catch(e) {}
            return { close:function(){}, onclick:null, onshow:null, onerror:null, onclose:null };
          }

          try {
            var MALNotification = function(title, options){ return nativeNotify(title, options || {}); };
            Object.defineProperty(MALNotification, 'permission', {
              get:function(){ return window.MALNative.notificationsEnabled() ? 'granted' : 'denied'; }
            });
            MALNotification.requestPermission = function(cb) {
              var state = window.MALNative.notificationsEnabled() ? 'granted' : 'denied';
              var p = Promise.resolve(state);
              if (typeof cb === 'function') p.then(cb);
              return p;
            };
            MALNotification.maxActions = 2;
            window.Notification = MALNotification;
          } catch(e) {}

          try {
            if (window.ServiceWorkerRegistration && ServiceWorkerRegistration.prototype) {
              ServiceWorkerRegistration.prototype.showNotification = function(title, options) {
                nativeNotify(title, options || {});
                return Promise.resolve();
              };
            }
          } catch(e) {}

          function readBlobPart(part) {
            if (typeof part.arrayBuffer === 'function') return part.arrayBuffer();
            return new Promise(function(resolve, reject) {
              var reader = new FileReader();
              reader.onload = function() { resolve(reader.result); };
              reader.onerror = function() { reject(reader.error); };
              reader.readAsArrayBuffer(part);
            });
          }

          // Detached download anchors never bubble their click to document.
          var originalClick = HTMLAnchorElement.prototype.click;
          HTMLAnchorElement.prototype.click = function() {
            if (!this.isConnected && this.hasAttribute('download') && /^(blob|data):/i.test(this.href)) {
              this.addEventListener('click', function(event) {
                if (event.defaultPrevented) return;
                event.preventDefault();
                window.__MALSaveBlobUrl(this.href, this.download);
              }, {once:true});
            }
            return originalClick.call(this);
          };

          function b64(bytes) {
            var binary = '';
            var step = 0x8000;
            for (var i=0;i<bytes.length;i+=step) {
              var sub = bytes.subarray(i, Math.min(i+step, bytes.length));
              binary += String.fromCharCode.apply(null, sub);
            }
            return btoa(binary);
          }

          var malBlobUrlRegistry = new Map();
          try {
            if (window.URL && typeof window.URL.createObjectURL === 'function') {
              var originalCreate = window.URL.createObjectURL.bind(window.URL);
              window.URL.createObjectURL = function(object) {
                var objectUrl = originalCreate(object);
                try {
                  if (object && typeof object.slice === 'function' && typeof object.size === 'number') {
                    malBlobUrlRegistry.set(objectUrl, object);
                    setTimeout(function(){ malBlobUrlRegistry.delete(objectUrl); }, 60 * 1000);
                  }
                } catch(_) {}
                return objectUrl;
              };
              if (typeof window.URL.revokeObjectURL === 'function') {
                var originalRevoke = window.URL.revokeObjectURL.bind(window.URL);
                window.URL.revokeObjectURL = function(objectUrl) {
                  var result = originalRevoke(objectUrl);
                  try { setTimeout(function(){ malBlobUrlRegistry.delete(objectUrl); }, 2000); } catch(_) {}
                  return result;
                };
              }
            }
          } catch(_) {}

          window.__MALSaveBlobUrl = async function(url, suggestedName) {
            var id = 'mal_' + Date.now() + '_' + Math.random().toString(36).slice(2);
            try {
              var blob = null;
              try { blob = malBlobUrlRegistry.get(String(url)) || null; } catch(_) {}
              var response = blob ? null : await fetch(url);
              if (response && !response.ok) throw new Error('HTTP ' + response.status);
              var name = suggestedName || ('MAL_' + Date.now());
              var mime = blob ? blob.type : response.headers.get('Content-Type');
              if (!await window.MALNative.beginDownload(id, name, mime || 'application/octet-stream')) throw new Error('begin failed');
              var chunk = 96 * 1024, sinceYield = 0, lastYield = performance.now();
              async function write(bytes) {
                for (var i=0; i<bytes.length; i+=chunk) {
                  var part = bytes.subarray(i, i+chunk);
                  if (!await window.MALNative.appendDownloadChunk(id, b64(part))) throw new Error('chunk failed');
                  sinceYield += part.length;
                  if (sinceYield >= 512 * 1024 || performance.now() - lastYield >= 8) {
                    if (window.scheduler && typeof window.scheduler.yield === 'function') await window.scheduler.yield();
                    else await new Promise(function(done){ setTimeout(done,0); });
                    sinceYield = 0;
                    lastYield = performance.now();
                  }
                }
              }
              if (response && response.body && response.body.getReader) {
                var reader = response.body.getReader();
                try {
                  while (true) {
                    var packet = await reader.read();
                    if (packet.done) break;
                    await write(packet.value);
                  }
                } finally { await reader.cancel().catch(function(){}); reader.releaseLock(); }
              } else {
                if (!blob) blob = await response.blob();
                for (var offset=0; offset<blob.size; offset+=chunk)
                  await write(new Uint8Array(await readBlobPart(blob.slice(offset,offset+chunk))));
              }
              if (!await window.MALNative.finishDownload(id)) throw new Error('finish failed');
              malBlobUrlRegistry.delete(String(url));
            } catch(err) {
              try { await window.MALNative.cancelDownload(id); } catch(_) {}
              try { alert('MAL 下载失败：' + (err && err.message ? err.message : err)); } catch(_) {}
            }
          };

          var malLastScrollAt = 0;
          window.addEventListener('scroll', function() {
            var now = Date.now();
            if (now - malLastScrollAt < 120) return;
            malLastScrollAt = now;
            nativeCall('pageScroll', {}).catch(function(){});
          }, {passive:true});

          function malIsEditableElement(el) {
            if (!el || el.nodeType !== 1) return false;
            var tag = String(el.tagName || '').toLowerCase();
            if (tag === 'textarea' || tag === 'select' || el.isContentEditable) return true;
            if (tag !== 'input') return false;
            var type = String(el.type || 'text').toLowerCase();
            return !/^(button|checkbox|color|file|hidden|image|radio|range|reset|submit)$/i.test(type);
          }
          function malEnsureFocusedElementVisible() {
            var el = document.activeElement;
            if (!malIsEditableElement(el)) return;
            try {
              var rect = el.getBoundingClientRect();
              var viewportHeight = window.visualViewport && window.visualViewport.height
                ? window.visualViewport.height : window.innerHeight;
              if (rect.bottom > viewportHeight - 18 || rect.top < 8) {
                el.scrollIntoView({block:'center', inline:'nearest', behavior:'smooth'});
              }
            } catch(_) {
              try { el.scrollIntoView(true); } catch(__) {}
            }
          }
          function malScheduleFocusedElementVisibility() {
            [180, 380, 680].forEach(function(delay){ setTimeout(malEnsureFocusedElementVisible, delay); });
          }
          document.addEventListener('focusin', function(event) {
            if (malIsEditableElement(event.target)) malScheduleFocusedElementVisibility();
          }, true);
          if (window.visualViewport) {
            window.visualViewport.addEventListener('resize', function(){ setTimeout(malEnsureFocusedElementVisible, 80); });
          }
          window.addEventListener('resize', function(){ setTimeout(malEnsureFocusedElementVisible, 80); });

          document.addEventListener('submit', function(ev) {
            var form = ev.target;
            if (form && String(form.target || '').toLowerCase() === '_blank') form.target = '_self';
          }, true);

          document.addEventListener('click', function(ev) {
            var node = ev.target;
            while(node && node.tagName !== 'A') node = node.parentElement;
            if (!node || !node.href) return;
            if (String(node.target || '').toLowerCase() === '_blank') node.target = '_self';
            var href = String(node.href);
            if (href.indexOf('blob:') === 0 || href.indexOf('data:') === 0) {
              ev.preventDefault();
              ev.stopPropagation();
              window.__MALSaveBlobUrl(href, node.getAttribute('download') || ('MAL_' + Date.now()));
            }
          }, true);
        })();
    """.trimIndent()
}

package com.shixu.minibrowser.web

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.shixu.minibrowser.MainActivity
import com.shixu.minibrowser.R
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class NativeWebBridge(
    context: Context,
    private val webViewProvider: () -> WebView?,
    private val notificationToggle: () -> Boolean,
    private val currentUrlProvider: (() -> String)? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloads = ConcurrentHashMap<String, DownloadSession>()
    private val closed = AtomicBoolean(false)

    init {
        ensureNotificationChannel(appContext)
    }

    @JavascriptInterface
    fun notificationsEnabled(): Boolean = canNotify()

    @JavascriptInterface
    fun showNotification(title: String?, body: String?, tag: String?) {
        if (!canNotify()) return

        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            appContext,
            (tag ?: title ?: body ?: "mal").hashCode() and 0x7fffffff,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cleanTitle = title?.trim().takeUnless { it.isNullOrBlank() } ?: "网页消息"
        val cleanBody = body?.trim().orEmpty()
        val notification = NotificationCompat.Builder(appContext, CHANNEL_WEB_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification_mal)
            .setContentTitle(cleanTitle.take(80))
            .setContentText(cleanBody.take(220))
            .setStyle(NotificationCompat.BigTextStyle().bigText(cleanBody.take(1500)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        NotificationManagerCompat.from(appContext).notify((tag ?: "$cleanTitle|$cleanBody").hashCode() and 0x7fffffff, notification)
    }

    @JavascriptInterface
    fun beginDownload(id: String, fileName: String?, mimeType: String?): Boolean {
        if (id.isBlank() || closed.get()) return false
        return runCatching {
            downloads.remove(id)?.closeQuietly(appContext, delete = true)
            val safeName = sanitizeFileName(fileName)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/MAL")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = appContext.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false
            val output = try {
                checkNotNull(appContext.contentResolver.openOutputStream(uri, "w"))
            } catch (error: Exception) {
                runCatching { appContext.contentResolver.delete(uri, null, null) }
                throw error
            }
            val session = DownloadSession(uri, output, safeName)
            downloads[id] = session
            if (closed.get()) {
                if (downloads.remove(id, session)) session.closeQuietly(appContext, delete = true)
                return false
            }
            true
        }.getOrDefault(false)
    }

    @JavascriptInterface
    fun appendDownloadChunk(id: String, base64Chunk: String): Boolean {
        if (base64Chunk.length > MAX_ENCODED_CHUNK) return false
        val session = downloads[id] ?: return false
        return runCatching {
            val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
            synchronized(session) { session.output.write(bytes) }
            true
        }.getOrDefault(false)
    }

    @JavascriptInterface
    fun finishDownload(id: String): Boolean {
        val session = downloads.remove(id) ?: return false
        return runCatching {
            session.output.flush()
            session.output.close()
            check(appContext.contentResolver.update(
                session.uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null
            ) == 1)
            mainHandler.post {
                Toast.makeText(appContext, "已保存到 下载/MAL：${session.fileName}", Toast.LENGTH_LONG).show()
            }
            true
        }.getOrElse {
            session.closeQuietly(appContext, delete = true)
            false
        }
    }

    @JavascriptInterface
    fun cancelDownload(id: String) {
        downloads.remove(id)?.closeQuietly(appContext, delete = true)
    }

    @JavascriptInterface
    fun currentUrl(): String = currentUrlProvider?.invoke() ?: webViewProvider()?.url.orEmpty()

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        for ((id, session) in downloads) {
            if (downloads.remove(id, session)) {
                downloadCleanup.execute { session.closeQuietly(appContext, delete = true) }
            }
        }
    }

    private fun canNotify(): Boolean {
        if (!notificationToggle()) return false
        return Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }


    private fun sanitizeFileName(raw: String?): String {
        val base = raw?.trim().orEmpty().ifBlank { "MAL_${System.currentTimeMillis()}.bin" }
        return base.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").take(120)
    }

    private data class DownloadSession(val uri: Uri, val output: OutputStream, val fileName: String) {
        fun closeQuietly(context: Context, delete: Boolean) {
            synchronized(this) {
                runCatching { output.close() }
                if (delete) runCatching { context.contentResolver.delete(uri, null, null) }
            }
        }
    }

    companion object {
        const val INTERFACE_NAME = "MALNative"
        const val CHANNEL_WEB_MESSAGES = "mal_web_messages"
        private const val MAX_ENCODED_CHUNK = 256 * 1024
        private val downloadCleanup = Executors.newSingleThreadExecutor()

        fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_WEB_MESSAGES,
                    "网页消息",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "MAL 浏览器把网页 Notification 转成系统通知"
                    enableVibration(true)
                }
            )
        }


        fun installDocumentStartScript(webView: WebView) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching { WebViewCompat.addDocumentStartJavaScript(webView, injectionScript(), setOf("*")) }
            }
        }

        fun injectionScript(): String = """
            (function(){
              if (window.__MAL_BRIDGE_INSTALLED__) return;
              window.__MAL_BRIDGE_INSTALLED__ = true;

              function nativeNotify(title, options){
                try {
                  var body = options && options.body ? String(options.body) : '';
                  var tag = options && options.tag ? String(options.tag) : '';
                  window.MALNative.showNotification(String(title || '网页消息'), body, tag);
                } catch(e) {}
                return { close:function(){}, onclick:null, onshow:null, onerror:null, onclose:null };
              }

              try {
                var MALNotification = function(title, options){ return nativeNotify(title, options || {}); };
                Object.defineProperty(MALNotification, 'permission', { get:function(){ try { return window.MALNative.notificationsEnabled() ? 'granted' : 'denied'; } catch(e) { return 'denied'; } } });
                MALNotification.requestPermission = function(cb){
                  var state = 'denied'; try { state = window.MALNative.notificationsEnabled() ? 'granted' : 'denied'; } catch(e) {}
                  var p = Promise.resolve(state);
                  if (typeof cb === 'function') p.then(cb);
                  return p;
                };
                MALNotification.maxActions = 2;
                window.Notification = MALNotification;
              } catch(e) {}

              try {
                if (window.ServiceWorkerRegistration && ServiceWorkerRegistration.prototype) {
                  ServiceWorkerRegistration.prototype.showNotification = function(title, options){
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

              function b64(bytes){
                var binary = '';
                var step = 0x8000;
                for (var i=0;i<bytes.length;i+=step) {
                  var sub = bytes.subarray(i, Math.min(i+step, bytes.length));
                  binary += String.fromCharCode.apply(null, sub);
                }
                return btoa(binary);
              }

              // Keep the Blob itself, not only its blob: URL. Some sites revoke the URL
              // immediately after clicking the export link; fetch(url) then fails with
              // "Failed to fetch" even though the generated backup Blob still exists.
              var malBlobUrlRegistry = new Map();
              try {
                if (window.URL && typeof window.URL.createObjectURL === 'function') {
                  var malOriginalCreateObjectURL = window.URL.createObjectURL.bind(window.URL);
                  window.URL.createObjectURL = function(object) {
                    var objectUrl = malOriginalCreateObjectURL(object);
                    try {
                      if (object && typeof object.slice === 'function' && typeof object.size === 'number') {
                        malBlobUrlRegistry.set(objectUrl, object);
                        setTimeout(function(){ malBlobUrlRegistry.delete(objectUrl); }, 60 * 1000);
                      }
                    } catch(_) {}
                    return objectUrl;
                  };
                  if (typeof window.URL.revokeObjectURL === 'function') {
                    var malOriginalRevokeObjectURL = window.URL.revokeObjectURL.bind(window.URL);
                    window.URL.revokeObjectURL = function(objectUrl) {
                      var result = malOriginalRevokeObjectURL(objectUrl);
                      // Leave a short grace period so a same-tick export click can still read the Blob.
                      try { setTimeout(function(){ malBlobUrlRegistry.delete(objectUrl); }, 2000); } catch(_) {}
                      return result;
                    };
                  }
                }
              } catch(_) {}

              window.__MALSaveBlobUrl = async function(url, suggestedName){
                var id = 'mal_' + Date.now() + '_' + Math.random().toString(36).slice(2);
                try {
                  var blob = null;
                  try { blob = malBlobUrlRegistry.get(String(url)) || null; } catch(_) {}
                  var response = blob ? null : await fetch(url);
                  if (response && !response.ok) throw new Error('HTTP ' + response.status);
                  var name = suggestedName || ('MAL_' + Date.now());
                  var mime = blob ? blob.type : response.headers.get('Content-Type');
                  if (!window.MALNative.beginDownload(id, name, mime || 'application/octet-stream')) throw new Error('begin failed');
                  var chunk = 96 * 1024, sinceYield = 0, lastYield = performance.now();
                  async function write(bytes) {
                    for (var i=0; i<bytes.length; i+=chunk) {
                      var part = bytes.subarray(i, i+chunk);
                      if (!window.MALNative.appendDownloadChunk(id, b64(part))) throw new Error('chunk failed');
                      sinceYield += part.length;
                      if (sinceYield >= 512 * 1024 || performance.now() - lastYield >= 8) {
                        if (window.scheduler && typeof window.scheduler.yield === 'function') {
                          await window.scheduler.yield();
                        } else {
                          await new Promise(function(done){ setTimeout(done,0); });
                        }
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
                  if (!window.MALNative.finishDownload(id)) throw new Error('finish failed');
                  malBlobUrlRegistry.delete(String(url));
                } catch(err) {
                  try { window.MALNative.cancelDownload(id); } catch(_) {}
                  try { alert('MAL 下载失败：' + (err && err.message ? err.message : err)); } catch(_) {}
                }
              };

              // WebView edge-to-edge + IME resize can otherwise leave focused fields behind
              // the keyboard on pages that do not scroll themselves reliably.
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
                    el.scrollIntoView({ block: 'center', inline: 'nearest', behavior: 'smooth' });
                  }
                } catch(_) {
                  try { el.scrollIntoView(true); } catch(__) {}
                }
              }
              function malScheduleFocusedElementVisibility() {
                [180, 380, 680].forEach(function(delay){ setTimeout(malEnsureFocusedElementVisible, delay); });
              }
              document.addEventListener('focusin', function(event){
                if (malIsEditableElement(event.target)) malScheduleFocusedElementVisibility();
              }, true);
              if (window.visualViewport) {
                window.visualViewport.addEventListener('resize', function(){
                  setTimeout(malEnsureFocusedElementVisible, 80);
                });
              }
              window.addEventListener('resize', function(){ setTimeout(malEnsureFocusedElementVisible, 80); });

              document.addEventListener('submit', function(ev){
                var form = ev.target;
                if (form && String(form.target || '').toLowerCase() === '_blank') form.target = '_self';
              }, true);

              document.addEventListener('click', function(ev){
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
}

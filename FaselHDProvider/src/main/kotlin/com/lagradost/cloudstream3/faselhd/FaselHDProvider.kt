package com.lagradost.cloudstream3.faselhd

import android.annotation.SuppressLint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.nicehttp.requestCreator
import okhttp3.Cookie
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONObject
import android.graphics.Bitmap
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

import android.webkit.JavascriptInterface
import java.net.URI

private val EPISODE_IFRAME_RE = Regex(
    """<iframe[^>]+name=["']playeriframe["'][^>]+(?:data-src|src)=["']([^"']+videoplayer\?playertoken[^"']+)["']""",
    RegexOption.IGNORE_CASE
)

private val EPISODE_TAB_RE = Regex(
    """playeriframe\.location\.href\s*=\s*["']([^"']+videoplayer\?playertoken[^"']+)["']""",
    RegexOption.IGNORE_CASE
)

private val ABS_MEDIA_RE = Regex(
    """https?://[^\s"'<>\\]+?(?:\.m3u8(?:\?[^"'<>\\]*)?|\.mp4(?:\?[^"'<>\\]*)?)""",
    setOf(RegexOption.IGNORE_CASE)
)

private val REL_MEDIA_RE = Regex(
    """(?:"|')((?:/)[^"'<>]+?(?:\.m3u8(?:\?[^"'<>]*)?|\.mp4(?:\?[^"'<>]*)?))(?:"|')""",
    setOf(RegexOption.IGNORE_CASE)
)

private val JSON_FILE_RE = Regex(
    """"(?:file|src)"\s*:\s*"([^"]+?(?:\.m3u8(?:\?[^"\\]*)?|\.mp4(?:\?[^"\\]*)?))""" + "\"",
    setOf(RegexOption.IGNORE_CASE)
)

private fun String.cleanJsUrl(): String {
    return this
        .replace("\\/", "/")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .trim()
        .trim('"', '\'')
}

private fun resolveUrl(baseUrl: String, raw: String): String {
    val cleaned = raw.cleanJsUrl()
    return try {
        URI(baseUrl).resolve(cleaned).toString()
    } catch (_: Throwable) {
        cleaned
    }
}

private fun looksLikeMediaUrl(url: String): Boolean {
    val u = url.lowercase()
    return ".m3u8" in u || ".mp4" in u
}

private val EPISODE_IFRAME_BROAD_RE = Regex(
    """<iframe[^>]+(?:data-src|src)=["']([^"']+(?:videoplayer|video_player)[^"']+)["']""",
    RegexOption.IGNORE_CASE
)

private fun extractEpisodePlayerUrls(html: String, baseUrl: String): List<String> {
    val out = linkedSetOf<String>()

    fun add(raw: String?) {
        if (raw.isNullOrBlank()) return
        val resolved = resolveUrl(baseUrl, raw)
        if ("videoplayer" in resolved || "video_player" in resolved) out += resolved
    }

    val iframeMatches = EPISODE_IFRAME_RE.findAll(html).toList()
    iframeMatches.forEach { add(it.groupValues.getOrNull(1)) }
    
    val broadIframeMatches = EPISODE_IFRAME_BROAD_RE.findAll(html).toList()
    broadIframeMatches.forEach { add(it.groupValues.getOrNull(1)) }

    val tabHrefMatches = EPISODE_TAB_RE.findAll(html).toList()
    tabHrefMatches.forEach { add(it.groupValues.getOrNull(1)) }

    Log.i("FaselHD", "PARSE-IFRAME matches=${iframeMatches.size}")
    Log.i("FaselHD", "PARSE-IFRAME-BROAD matches=${broadIframeMatches.size}")
    Log.i("FaselHD", "PARSE-TAB-HREF matches=${tabHrefMatches.size}")
    Log.i("FaselHD", "PARSE-FINAL candidates=${out.size}")
    Log.i("FaselHD", "PARSE-SAMPLE html=${html.take(1200).replace("\n", " ")}")
    
    return out.toList()
}

private fun extractMediaUrlsFromText(text: String, baseUrl: String): List<String> {
    val out = linkedSetOf<String>()

    fun add(raw: String?) {
        if (raw.isNullOrBlank()) return
        val resolved = resolveUrl(baseUrl, raw)
        if (looksLikeMediaUrl(resolved)) out += resolved
    }

    ABS_MEDIA_RE.findAll(text).forEach { add(it.value) }
    REL_MEDIA_RE.findAll(text).forEach { add(it.groupValues.getOrNull(1)) }
    JSON_FILE_RE.findAll(text).forEach { add(it.groupValues.getOrNull(1)) }

    return out.toList()
}

private class ProbeBridge(
    private val pageUrl: String,
    private val completed: AtomicBoolean,
    private val onMediaUrl: (String) -> Unit,
    private val log: (String) -> Unit,
    private val onActivity: () -> Unit = {}
) {
    @JavascriptInterface
    fun post(raw: String?) {
        if (raw.isNullOrBlank() || completed.get()) return
        onActivity()

        try {
            val obj = JSONObject(raw)
            when (obj.optString("kind")) {
                "JW-SETUP" -> {
                    val u = obj.optString("url")
                    if (!u.isNullOrBlank() && completed.compareAndSet(false, true)) {
                        Log.i("FaselHD", "BRIDGE-SUCCESS via JW-SETUP: $u")
                        onMediaUrl(u)
                    }
                }
                "JW-SETUP-RAW" -> {
                    val text = obj.optString("text")
                    log("JW-SETUP-RAW: $text")
                }
                "XHR-STREAM" -> {
                    val u = obj.optString("text")
                    if (!u.isNullOrBlank() && completed.compareAndSet(false, true)) {
                        Log.i("FaselHD", "BRIDGE-SUCCESS via XHR-STREAM: $u")
                        onMediaUrl(u)
                    }
                }
                "XHR-BODY" -> {
                    val url = obj.optString("url")
                    val text = obj.optString("text")
                    log("XHR-BODY from $url: $text")
                }
                "xhr-response" -> {
                    val url = obj.optString("url")
                    val body = obj.optString("body")
                    log("BRIDGE-RAW kind=xhr-response url=${url.take(80)}")
                    val streamUrl = Regex(
                        """https?://[^\s"'<>]+\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""",
                        RegexOption.IGNORE_CASE
                    ).find(body)?.value
                    
                    if (streamUrl != null && completed.compareAndSet(false, true)) {
                        Log.i("FaselHD", "BRIDGE-XHR-HIT via=xhr-response resolved=$streamUrl")
                        onMediaUrl(streamUrl)
                    }
                }
                "candidate" -> {
                    val url = obj.optString("url")
                    val via = obj.optString("via").ifBlank { obj.optString("kind") }
                    Log.i("FaselHD", "BRIDGE-CANDIDATE via=$via url=$url")
                    if (looksLikeMediaUrl(url) && completed.compareAndSet(false, true)) {
                        Log.i("FaselHD", "BRIDGE-SUCCESS via=$via resolved=$url")
                        onMediaUrl(url)
                    }
                }

                "JW-SETUP-RAW", "body" -> {
                    val base = obj.optString("baseUrl").ifBlank { pageUrl }
                    val body = obj.optString("text")
                    val via = obj.optString("via").ifBlank { obj.optString("kind") }
                    val urls = extractMediaUrlsFromText(body, base)
                    val first = urls.firstOrNull() ?: return
                    Log.i("FaselHD", "BRIDGE-BODY-HIT via=$via firstUrl=$first")
                    if (completed.compareAndSet(false, true)) {
                        Log.i("FaselHD", "BRIDGE-SUCCESS via=$via resolved=$first")
                        onMediaUrl(first)
                    }
                }

                "log" -> {
                    val msg = obj.optString("msg")
                    Log.i("FaselHD", "BRIDGE-RAW kind=log url=none len=0 msg=$msg")
                    log(msg)
                }
            }
        } catch (t: Throwable) {
            log("probe parse error: ${t.message}")
        }
    }
}

class FaselHDProvider : MainAPI() {
    override var name = "FaselHD"
    override val usesWebView = true
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama
    )

    private val baseDomain = "faselhdx.bid"
    override var mainUrl = "https://web31818x.$baseDomain"

    private var userAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Mobile Safari/537.36"

    private val cfKiller = CloudflareKiller()
    private val mutex = Mutex()
    private val extractionMutex = Mutex()

    // Add at class level — thread-safe set of burned token URLs
    private val failedTokenUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val tokenClaimed = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val VIDEO_EXTENSIONS = listOf(".m3u8", ".mp4", ".ts", ".mpd", ".webm", ".mkv")
    private val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg")
    private val ioScope = CoroutineScope(Dispatchers.IO)
    private var resolvedHost: String? = null


    private fun isVideoMediaUrl(url: String): Boolean {
        if (url.contains("challenges.cloudflare.com", true) || url.contains("cdn-cgi", true)) return false

        val lower = url.lowercase()
        
        if (IMAGE_EXTENSIONS.any { lower.contains(it) } || 
            lower.contains("favicon") || 
            lower.contains("thumb") || 
            lower.contains("track")) return false

        val isVideo = VIDEO_EXTENSIONS.any { lower.contains(it) }
                || lower.contains("manifest")
                || lower.contains("playlist")
                || lower.contains("stream")
        return isVideo
    }

    private fun isUsefulMediaUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains(".m3u8") ||
               u.contains(".mp4") ||
               u.contains("master.m3u8") ||
               u.contains("playlist.m3u8") ||
               u.contains("scdns")
    }

    private fun String.normalizeHttpUrl(): String {
        var s = trim()
        s = s.replace(Regex("^(https?:/)(?!/)"), "$1/")
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "https://$s"
        }
        s = s.replace("https://https://", "https://")
        s = s.replace("http://http://", "http://")
        return s
    }

    private fun String.hostOrigin(): String {
        return runCatching {
            val u = android.net.Uri.parse(this.normalizeHttpUrl())
            "${u.scheme}://${u.host}"
        }.getOrDefault(this)
    }

    private fun normalizeMediaUrl(url: String): String? {
        return url.trim()
            .takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private enum class ResolveExit {
        SUCCESS_MEDIA,
        FAIL_HTTP_404,
        FAIL_NO_PLAYER_URL,
        FAIL_PROBE_NO_HIT,
        FAIL_TIMEOUT
    }

    private data class CaptureSession(
        val gen: Int,
        val targetUrl: String,
        val result: kotlinx.coroutines.CompletableDeferred<String?> = kotlinx.coroutines.CompletableDeferred(),
        val streamFound: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        val quietGateStarted: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        val captureWindowStarted: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        val closed: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        @Volatile var gatePassedAt: Long = 0L,
        @Volatile var lastXhrAt: Long = System.currentTimeMillis()
    ) {
        fun completeSuccess(url: String) {
            if (streamFound.compareAndSet(false, true)) {
                Log.i("FaselHD", "Gen $gen completing SUCCESS with $url")
                result.complete(url)
            }
        }
        
        fun completeFailure(reason: String) {
            if (!streamFound.get() && closed.compareAndSet(false, true)) {
                Log.i("FaselHD", "Gen $gen completing FAILURE: $reason")
                result.complete("FAIL_$reason")
            }
        }
    }

    private val captureGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeSession = java.util.concurrent.atomic.AtomicReference<CaptureSession?>(null)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedPlayerHtml: String? = null

    private fun buildJwProbeJs(): String = """
(function() {
  if (window.__faselProbeInstalled) return;
  window.__faselProbeInstalled = true;

  var BRIDGE = window.FaselProbe;
  var seen = Object.create(null);

  function post(obj) {
    try { BRIDGE.post(JSON.stringify(obj)); } catch (e) {}
  }

  function log(msg) {
    post({ kind: "log", msg: String(msg || "") });
  }

  function once(url, via) {
    if (!url || seen[url]) return false;
    seen[url] = true;
    log("PROBE-SCAN-HIT via=" + via + " url=" + url);
    post({ kind: "candidate", url: url, via: via || "" });
    return true;
  }

  function abs(raw, base) {
    try { return new URL(raw, base || location.href).toString(); }
    catch (e) { return raw; }
  }

  function looksMedia(raw) {
    if (!raw) return false;
    var u = String(raw).toLowerCase();
    return u.indexOf(".m3u8") !== -1 || u.indexOf(".mp4") !== -1;
  }

  function scanText(text, base, via) {
    if (!text) return false;
    try {
      var s = String(text);

      var reAbs = /https?:\/\/[^\s"'<>\\]+?(?:\.m3u8(?:\?[^"'<>\\]*)?|\.mp4(?:\?[^"'<>\\]*)?)/ig;
      var reRel = /["']((?:\/|\\\/)[^"'<>]+?(?:\.m3u8(?:\?[^"'<>]*)?|\.mp4(?:\?[^"'<>]*)?))["']/ig;
      var reJson = /"(?:file|src)"\s*:\s*"([^"]+?(?:\.m3u8(?:\?[^"\\]*)?|\.mp4(?:\?[^"\\]*)?))"/ig;

      var m, hit = false;

      while ((m = reAbs.exec(s)) !== null) {
        var u1 = m[0].replace(/\\\//g, "/");
        if (looksMedia(u1)) hit = once(abs(u1, base), via) || hit;
      }

      while ((m = reRel.exec(s)) !== null) {
        var u2 = m[1].replace(/\\\//g, "/");
        if (looksMedia(u2)) hit = once(abs(u2, base), via) || hit;
      }

      while ((m = reJson.exec(s)) !== null) {
        var u3 = m[1].replace(/\\\//g, "/");
        if (looksMedia(u3)) hit = once(abs(u3, base), via) || hit;
      }

      if (!hit && (s.indexOf(".m3u8") !== -1 || s.indexOf(".mp4") !== -1)) {
        post({ kind: "body", text: s.slice(0, 250000), baseUrl: base || location.href, via: via || "" });
      }
      return hit;
    } catch (e) {
      log("scanText error: " + e);
      return false;
    }
  }

  function scanPlaylist(obj, via) {
    try {
      if (!obj) return false;
      var hit = false;

      if (typeof obj === "string") {
        return scanText(obj, location.href, via);
      }

      if (Array.isArray(obj)) {
        obj.forEach(function(it) { if (scanPlaylist(it, via)) hit = true; });
        return hit;
      }

      if (obj.file && looksMedia(obj.file)) hit = once(abs(obj.file, location.href), via) || hit;
      if (obj.src && looksMedia(obj.src)) hit = once(abs(obj.src, location.href), via) || hit;

      if (Array.isArray(obj.sources)) {
        obj.sources.forEach(function(src) {
          if (!src) return;
          var u = src.file || src.src;
          if (looksMedia(u)) hit = once(abs(u, location.href), via) || hit;
        });
      }

      Object.keys(obj).forEach(function(k) {
        var v = obj[k];
        if (v && typeof v === "object") {
          if (scanPlaylist(v, via)) hit = true;
        } else if (typeof v === "string" && looksMedia(v)) {
          hit = once(abs(v, location.href), via) || hit;
        }
      });

      return hit;
    } catch (e) {
      log("scanPlaylist error: " + e);
      return false;
    }
  }

  function probeJw() {
    try {
      var jw = window.jwplayer;
      if (!jw) return false;

      for (var i = 0; i < 8; i++) {
        try {
          var p = jw(i);
          if (!p) continue;

          try {
            var playlist = p.getPlaylist && p.getPlaylist();
            if (scanPlaylist(playlist, "jw.getPlaylist")) return true;
          } catch (e) {}

          try {
            var cfg = p.getConfig && p.getConfig();
            if (scanPlaylist(cfg, "jw.getConfig")) return true;
          } catch (e) {}

          try {
            var item = p.getPlaylistItem && p.getPlaylistItem();
            if (scanPlaylist(item, "jw.getPlaylistItem")) return true;
          } catch (e) {}
        } catch (e) {}
      }
    } catch (e) {
      log("probeJw error: " + e);
    }
    return false;
  }

  try {
    log("PROBE-INSTALLED href=" + location.href);
    
    // Patch fetch to always include credentials and scan response
    var origFetch = window.fetch;
    if (origFetch) {
      window.fetch = function(resource, init) {
        init = init || {};
        init.credentials = init.credentials || 'include';
        var fetchUrl = (resource && resource.url) ? resource.url : String(resource || "");
        return origFetch.call(this, resource, init).then(function(resp) {
          try {
            var url = (resp && resp.url) || fetchUrl || location.href;
            log("PROBE-FETCH url=" + url);
            if (looksMedia(url)) once(abs(url, location.href), "fetch.url");

            var clone = resp.clone();
            clone.text().then(function(txt) {
              if (txt.includes('.m3u8') || txt.includes('.mp4')) {
                var m = txt.match(/https?:\/\/[^"'\s]+\.(?:m3u8|mp4)[^"'\s]*/i);
                if (m) post({ kind: "XHR-STREAM", url: url, text: m[0] });
              }
              scanText(txt, url, "fetch.body");
            }).catch(function(){});
          } catch (e) {}
          return resp;
        });
      };
    }

    // Patch XHR to always include credentials and scan response
    var XO = XMLHttpRequest.prototype.open;
    var XS = XMLHttpRequest.prototype.send;

    XMLHttpRequest.prototype.open = function(method, url) {
      this.withCredentials = true;
      this.__faselUrl = (url && url.url) ? url.url : String(url || "");
      return XO.apply(this, arguments);
    };

    XMLHttpRequest.prototype.send = function() {
      this.addEventListener("load", function() {
        try {
          var finalUrl = this.responseURL || this.__faselUrl || location.href;
          var isNoisy = finalUrl.indexOf("oyo4d.com") !== -1 || finalUrl.indexOf("fleraprt.com") !== -1 || 
                        finalUrl.indexOf("tzegilo.com") !== -1 || (finalUrl.indexOf("071kk.com") !== -1 && finalUrl.indexOf("5007") === -1);
          if (!isNoisy) {
            log("PROBE-XHR url=" + finalUrl);
          }
          if (looksMedia(finalUrl)) once(abs(finalUrl, location.href), "xhr.url");

          var text = "";
          try { text = this.responseType === "" || this.responseType === "text" ? this.responseText : ""; } catch (e) {}
          if (text) {
             if (text.indexOf(".m3u8") !== -1 || text.indexOf(".mp4") !== -1 || text.indexOf("sources") !== -1 || text.indexOf("file") !== -1) {
                var m = text.match(/https?:\/\/[^"'\s]+\.(?:m3u8|mp4)[^"'\s]*/i);
                if (m) {
                    post({ kind: "XHR-STREAM", url: finalUrl, text: m[0] });
                } else {
                    post({ kind: "xhr-response", url: finalUrl, body: text });
                }
             } else if (text.length > 0 && text.length < 5000) {
                post({ kind: "XHR-BODY", url: finalUrl, text: text.substring(0, 500) });
             }
             scanText(text, finalUrl, "xhr.body");
          }
        } catch (e) {}
      });
      return XS.apply(this, arguments);
    };
  } catch (e) {
    log("probe hooks error: " + e);
  }

  try { scanText(document.documentElement.outerHTML, location.href, "dom.initial"); } catch (e) {}

  var ticks = 0;
  var iv = setInterval(function() {
    ticks++;
    if (probeJw()) { clearInterval(iv); return; }
    try { scanText(document.documentElement.outerHTML, location.href, "dom.tick"); } catch (e) {}
    if (ticks >= 120) clearInterval(iv);
  }, 1000);

  try {
    new MutationObserver(function() {
      probeJw();
      try { scanText(document.documentElement.outerHTML, location.href, "dom.mutation"); } catch (e) {}
    }).observe(document.documentElement, { childList: true, subtree: true, attributes: true });
  } catch (e) {}
})();
""".trimIndent()

    private fun buildJwHookScript(): String {
        return """
            (function() {
                if (window.__faselHooked) return;
                window.__faselHooked = true;
                
                var _jwImpl = window.jwplayer;
                Object.defineProperty(window, 'jwplayer', {
                    configurable: true,
                    enumerable: true,
                    get: function() { return _jwImpl; },
                    set: function(jw) {
                        if (typeof jw !== 'function') { _jwImpl = jw; return; }
                        _jwImpl = function() {
                            var inst = jw.apply(this, arguments);
                            if (inst && inst.setup) {
                                var origSetup = inst.setup.bind(inst);
                                inst.setup = function(cfg) {
                                    try {
                                        var src = (cfg.file)
                                            || (cfg.playlist && cfg.playlist[0] && cfg.playlist[0].file)
                                            || (cfg.sources && cfg.sources[0] && cfg.sources[0].file)
                                            || '';
                                        if (src) {
                                            window.FaselProbe.post(JSON.stringify({kind: 'JW-SETUP', url: src}));
                                        } else {
                                            window.FaselProbe.post(JSON.stringify({kind: 'JW-SETUP-RAW', text: JSON.stringify(cfg).substring(0, 800)}));
                                        }
                                    } catch(e) {}
                                    return origSetup(cfg);
                                };
                            }
                            return inst;
                        };
                        try {
                            for (var k in jw) {
                                if (jw.hasOwnProperty(k)) {
                                    try { _jwImpl[k] = jw[k]; } catch(e) {}
                                }
                            }
                        } catch(e) {}
                    }
                });
                
                var origFetch = window.fetch;
                if (origFetch) {
                  window.fetch = function(resource, init) {
                    init = init || {};
                    init.credentials = init.credentials || 'include';
                    return origFetch.call(this, resource, init);
                  };
                }

                var XO = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                  this.withCredentials = true;
                  return XO.apply(this, arguments);
                };
            })();
        """.trimIndent()
    }


    private fun injectJwProbe(webView: WebView, session: CaptureSession) {
        val js = buildJwProbeJs()
        webView.evaluateJavascript(js, null)
    }
    private suspend fun resolveHost(): String {
        resolvedHost?.let { return it }
        val hosts = listOf(
            mainUrl,
            "https://www.fasel-hd.co",
            "https://web6712x.faselhdx.bid",
            "https://www.fasel-hd.cam",
            "https://web31818x.faselhdx.bid"
        ).distinct()

        for (host in hosts) {
            try {
                println("FaselHD: Trying to resolve host: $host")
                val resp = app.get(host, allowRedirects = true, timeout = 20)
                // resp.url is the final URL after redirects, even when Cloudflare answers with a
                // challenge page (403). The redirect still points at the canonical host, and that
                // host is the one whose cookies the Cloudflare solver needs to match.
                val finalUrl = runCatching { java.net.URL(resp.url.trimEnd('/')) }.getOrNull()
                resp.okhttpResponse.close()
                if (finalUrl != null && (finalUrl.host.contains("faselhd") || finalUrl.host.contains("fasel-hd"))) {
                    val resolved = "${finalUrl.protocol}://${finalUrl.host}"
                    println("FaselHD: Host resolved to $resolved (successful=${resp.isSuccessful})")
                    mainUrl = resolved
                    resolvedHost = resolved
                    return resolved
                }
                if (resp.isSuccessful) {
                    val uri = java.net.URL(resp.url.trimEnd('/'))
                    val resolved = "${uri.protocol}://${uri.host}"
                    println("FaselHD: Host resolved successfully to $resolved")
                    mainUrl = resolved
                    resolvedHost = resolved
                    return resolved
                }
            } catch (e: Throwable) {
                println("FaselHD: Failed to resolve host $host: ${e.message}")
            }
        }
        return mainUrl
    }

    private fun normalizeUrl(url: String, host: String): String {
        if (!url.contains(baseDomain) && !url.contains("fasel-hd")) return url
        val old = runCatching { java.net.URL(url) }.getOrNull() ?: return url
        return url.replace("${old.protocol}://${old.host}", host)
    }

    private fun headers(host: String, referer: String = host) = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "User-Agent" to userAgent,
        "Referer" to referer,
        "Origin" to host,
        "sec-ch-ua-mobile" to "?1",
        "sec-ch-ua-platform" to "\"Android\""
    )

    private fun isBlocked(doc: Document): Boolean {
        val t = doc.select("title").text().lowercase()
        val b = doc.body().text().lowercase()
        return "just a moment" in t || "cloudflare" in t ||
            "security verification" in t || "access denied" in t ||
            "verifying you are not a bot" in b ||
            "performing security verification" in b
    }

    private suspend fun safeGet(url: String, referer: String = url, headers: Map<String, String>? = null): Document? {
        println("FaselHD: safeGet -> $url (Referer: $referer)")
        val finalHeaders = headers(mainUrl, referer) + (headers ?: emptyMap())
        return runCatching {
            var plainDoc: Document? = null
            var plainSuccess = false
            try {
                val res = app.get(url, headers = finalHeaders, timeout = 15)
                plainDoc = res.document
                if (res.isSuccessful && !isBlocked(plainDoc)) {
                    println("FaselHD: Plain GET successful for $url")
                    plainSuccess = true
                }
            } catch (e: Exception) {
                println("FaselHD: Plain GET threw exception: ${e.message}")
            }

            if (plainSuccess && plainDoc != null) {
                return@runCatching plainDoc
            }

            // If Cloudflare clearance was already solved earlier in this session, the cookie
            // request can succeed instantly - no need to pay the 60s WebView resolver again.
            val hasCfCookie = runCatching {
                android.webkit.CookieManager.getInstance().getCookie(mainUrl)?.contains("cf_clearance") == true
            }.getOrDefault(false)
            if (hasCfCookie) {
                try {
                    val cfOnly = app.get(url, headers = finalHeaders, timeout = 30, interceptor = cfKiller)
                    val cfOnlyDoc = cfOnly.document
                    if (cfOnly.isSuccessful && !isBlocked(cfOnlyDoc)) {
                        println("FaselHD: CF cookie request successful for $url")
                        return@runCatching cfOnlyDoc
                    }
                    println("FaselHD: CF cookie request blocked (${cfOnly.code}) for $url")
                } catch (e: Exception) {
                    println("FaselHD: CF cookie request threw exception: ${e.message}")
                }
            }

            println("FaselHD: Plain GET failed or blocked, trying WebViewResolver for $url")
            mutex.withLock {
                try {
                    // We must NOT match the main URL, otherwise WebViewResolver stops immediately before Cloudflare runs.
                    // We match a resource that is ONLY loaded after Cloudflare is bypassed (like the CDN or WP content).
                    val resolver = WebViewResolver(Regex("faselhdcdn|wp-content|gstatic"))
                    resolver.resolveUsingWebView(
                        requestCreator("GET", url, headers = finalHeaders)
                    )
                    
                    // After WebView finishes, we do a fresh okhttp request which will use the solved cookies!
                    val cfRes = app.get(
                        url,
                        headers = finalHeaders,
                        timeout = 120,
                        interceptor = cfKiller
                    )
                    val cfDoc = cfRes.document
                    println("FaselHD: WebViewResolver secondary request status=${cfRes.code} for $url")
                    
                    if (cfRes.isSuccessful) {
                        delay(2000)
                        if (!isBlocked(cfDoc)) {
                            println("FaselHD: WebViewResolver successfully bypassed for $url")
                            return@runCatching cfDoc
                        } else {
                            println("FaselHD: WebViewResolver returned 200 but HTML is still blocked! HTML snippet: ${cfDoc.body()?.text()?.take(200)}")
                        }
                    } else {
                        println("FaselHD: WebViewResolver returned non-success code ${cfRes.code}. HTML snippet: ${cfDoc.body()?.text()?.take(200)}")
                    }
                } catch (e: Exception) {
                    println("FaselHD: WebViewResolver threw exception: ${e.message}")
                }
                null
            }
        }.getOrNull()
    }

    private fun buildPosterHeaders(finalPoster: String?, pageUrl: String): Map<String, String>? {
        if (finalPoster.isNullOrBlank()) return null
        return mapOf(
            "Referer" to pageUrl,
            "User-Agent" to userAgent,
            "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
        )
    }

    private fun syncCookiesToWebView(targetOrigin: String) {
        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)

            val skipNames = setOf("cf_clearance", "__cf_bm", "cfchlrcni5", "__cflb", "__cfruid")
            var count = 0
            val normalizedTarget = targetOrigin.hostOrigin()
            
            cfKiller.savedCookies.forEach { (host, cookies) ->
                cookies.forEach { (name, value) ->
                    if (name !in skipNames) {
                        val cookieString = "$name=$value"
                        val cookieHost = host.hostOrigin()
                        cookieManager.setCookie(cookieHost, cookieString)
                        
                        // Also mirror to mainHost if it's a domain cookie or on same base
                        if ((host.endsWith(baseDomain) || host.contains("fasel-hd")) && cookieHost != normalizedTarget) {
                            cookieManager.setCookie(normalizedTarget, cookieString)
                        }
                        count++
                    }
                }
            }

            cookieManager.flush()
            println("FaselHD: Synced $count non-CF cookies to WebView across all hosts")
            println("FaselHD: WebView cookies for $normalizedTarget: ${cookieManager.getCookie(normalizedTarget)}")
        } catch (e: Exception) {
            println("FaselHD: Cookie sync failed: ${e.message}")
        }
    }

    private fun harvestWebViewCookies(hostUrl: String) {
        try {
            val normalizedHost = hostUrl.hostOrigin()
            val raw = CookieManager.getInstance().getCookie(normalizedHost) ?: return
            raw.split(";").forEach { part ->
                val kv = part.trim()
                if (kv.startsWith("cf_clearance=")) {
                    val value = kv.removePrefix("cf_clearance=")
                    println("FaselHD: Harvested WebView cf_clearance -> ${value.take(30)}...")
                    
                    val host = normalizedHost.removePrefix("https://").removePrefix("http://")
                    val cookies = cfKiller.savedCookies[host]?.toMutableMap() ?: mutableMapOf<String, String>()
                    cookies["cf_clearance"] = value
                    cfKiller.savedCookies[host] = cookies
                }
            }
        } catch (e: Exception) {
            println("FaselHD: Cookie harvest failed: ${e.message}")
        }
    }
    
    private fun clearCfCookiesFromWebView(hostUrl: String) {
        try {
            val cookieManager = CookieManager.getInstance()
            val normalizedHost = hostUrl.hostOrigin()
            listOf("cf_clearance", "__cf_bm", "cfchlrcni5", "__cflb", "__cfruid", "cf_ob_info").forEach { name ->
                cookieManager.setCookie(normalizedHost, "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT")
            }
            cookieManager.flush()
            println("FaselHD: Purged stale CF cookies for $normalizedHost")
        } catch (e: Exception) {
            println("FaselHD: Stale CF cookie purge failed: ${e.message}")
        }
    }

    private fun syncCfClearanceToWebView(hostUrl: String) {
        try {
            val normalizedHost = hostUrl.hostOrigin()
            val host = normalizedHost.removePrefix("https://").removePrefix("http://")
            val clearance = cfKiller.savedCookies[host]?.get("cf_clearance") ?: return
            CookieManager.getInstance().apply {
                setCookie(normalizedHost, "cf_clearance=$clearance")
                flush()
            }
            println("FaselHD: Synced fresh cf_clearance to WebView for $normalizedHost")
        } catch (e: Exception) {
            println("FaselHD: CF clearance sync failed: ${e.message}")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractM3u8ViaWebView(
        playerUrl: String,
        playerHost: String,
        referer: String,
        cachedHtml: String? = null
    ): String? = kotlinx.coroutines.withTimeoutOrNull(35000) {
        val prior = tokenClaimed.putIfAbsent(playerUrl, "gen$captureGeneration")
        if (prior != null) {
            Log.i("FaselHD", "WV-SKIP gen$captureGeneration already claimed by $prior: ${playerUrl.take(60)}")
            return@withTimeoutOrNull "SKIP:ALREADY_CLAIMED"
        }
        val gen = captureGeneration.incrementAndGet()
        val session = CaptureSession(gen = gen, targetUrl = playerUrl)
        activeSession.set(session)
        val startTime = System.currentTimeMillis()
        
        this@FaselHDProvider.cachedPlayerHtml = cachedHtml

        // Rolling Watchdog
        val watchdog = ioScope.launch {
            while (!session.streamFound.get() && !session.closed.get()) {
                delay(1000)
                val now = System.currentTimeMillis()
                val sinceLastXhr = now - session.lastXhrAt
                val sinceGate = if (session.gatePassedAt > 0) now - session.gatePassedAt else -1L
                
                if (session.gatePassedAt > 0) {
                    if (sinceLastXhr > 3000L) {
                        Log.i("FaselHD", "Gen $gen WATCHDOG idle ${sinceLastXhr}ms, aborting")
                        session.completeFailure("WATCHDOG_IDLE")
                        break
                    }
                } else if ((now - startTime) > 28000L) {
                    Log.i("FaselHD", "Gen $gen WATCHDOG gate never passed, aborting")
                    session.completeFailure("GATE_NEVER_PASSED")
                    break
                }
            }
        }
        session.result.invokeOnCompletion { watchdog.cancel() }

        val webView = suspendCancellableCoroutine<WebView?> { continuation ->
            mainHandler.post {
                val diagnostics = StringBuilder()
                fun getContextFromClass(className: String): android.content.Context? {
                    try {
                        val clazz = Class.forName(className)

                        fun dereference(obj: Any?): android.content.Context? {
                            if (obj == null) return null
                            if (obj is android.content.Context) return obj
                            try {
                                if (obj.javaClass.name.contains("WeakReference")) {
                                    val getMethod = obj.javaClass.getMethod("get")
                                    return getMethod.invoke(obj) as? android.content.Context
                                }
                            } catch (e: Throwable) {
                                diagnostics.append("[$className] WeakReference get failed: ${e.message}; ")
                            }
                            return null
                        }
                        
                        try {
                            val field = clazz.getDeclaredField("context").apply { isAccessible = true }
                            val ctx = dereference(field.get(null))
                            if (ctx != null) return ctx
                        } catch (e: Throwable) {
                            diagnostics.append("[$className] getDeclaredField(context) failed: ${e.message}; ")
                        }

                        try {
                            val method = clazz.getDeclaredMethod("getContext").apply { isAccessible = true }
                            val ctx = dereference(method.invoke(null))
                            if (ctx != null) return ctx
                        } catch (e: Throwable) {
                            diagnostics.append("[$className] getDeclaredMethod(getContext) failed: ${e.message}; ")
                        }

                        try {
                            val companionField = clazz.getDeclaredField("Companion").apply { isAccessible = true }
                            val companion = companionField.get(null)
                            if (companion != null) {
                                try {
                                    val field = companion.javaClass.getDeclaredField("context").apply { isAccessible = true }
                                    val ctx = dereference(field.get(companion))
                                    if (ctx != null) return ctx
                                } catch (e: Throwable) {
                                    diagnostics.append("[$className Companion] getDeclaredField(context) failed: ${e.message}; ")
                                }

                                try {
                                    val method = companion.javaClass.getDeclaredMethod("getContext").apply { isAccessible = true }
                                    val ctx = dereference(method.invoke(companion))
                                    if (ctx != null) return ctx
                                } catch (e: Throwable) {
                                    diagnostics.append("[$className Companion] getDeclaredMethod(getContext) failed: ${e.message}; ")
                                }
                            }
                        } catch (e: Throwable) {
                            diagnostics.append("[$className] Companion access failed: ${e.message}; ")
                        }

                    } catch (e: Throwable) {
                        diagnostics.append("Class.forName($className) failed: ${e.message}; ")
                    }
                    return null
                }

                val context = getContextFromClass("com.lagradost.cloudstream3.CloudStreamApp")
                    ?: getContextFromClass("com.lagradost.cloudstream3.AcraApplication")

                if (context == null) {
                    Log.e("FaselHD", "WebView extraction failed: Context is null. Reflection diagnostics: $diagnostics")
                    continuation.resume(null)
                    return@post
                }
                val wv = WebView(context)
                wv.tag = playerUrl
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    cookieManager.setAcceptThirdPartyCookies(wv, true)
                }

                clearCfCookiesFromWebView(playerHost)
                syncCookiesToWebView(playerHost)
                syncCfClearanceToWebView(playerHost)

                val defaultUA = "Mozilla/5.0 (Linux; Android 14; SM-S928B Build/UP1A.231005.007) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36"
                userAgent = defaultUA
                runCatching {
                    val field = cfKiller.javaClass.getDeclaredField("userAgent")
                    field.isAccessible = true
                    field.set(cfKiller, defaultUA)
                }

                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    loadsImagesAutomatically = true
                    allowFileAccess = true
                    allowContentAccess = true
                    userAgentString = defaultUA
                }

                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                        Log.i("FaselHD-JS", "[${consoleMessage.messageLevel()}] ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
                        return true
                    }
                }
                
                val completed = AtomicBoolean(false)
                val bridge = ProbeBridge(
                    pageUrl = playerUrl,
                    completed = completed,
                    onMediaUrl = { mediaUrl ->
                        if (activeSession.get()?.gen != session.gen) return@ProbeBridge
                        Log.i("FaselHD", "Gen ${session.gen} Resolved media => $mediaUrl")
                        session.completeSuccess(mediaUrl)
                    },
                    log = { msg -> 
                        if (activeSession.get()?.gen != session.gen) return@ProbeBridge
                        Log.i("FaselHD", "Gen ${session.gen} $msg") 
                    },
                    onActivity = { 
                        if (activeSession.get()?.gen != session.gen) return@ProbeBridge
                        session.lastXhrAt = System.currentTimeMillis() 
                    }
                )
                wv.addJavascriptInterface(bridge, "FaselProbe")
                
                var lastChallengeMs = 0L
                var lastOnPageFinishedMs = 0L

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        Log.i("FaselHD", "WV-START generation=$gen url=$url referer=$referer")
                        super.onPageStarted(view, url, favicon)
                        val currentUrl = url ?: ""
                        
                        if (currentUrl.isPlayerUrl() || currentUrl.startsWith("https://web")) {
                            injectJwProbe(view, session)
                        }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url.toString()
                        if (url.startsWith("intent://") || url.startsWith("market://")) {
                            return true
                        }
                        return false
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        super.onReceivedHttpError(view, request, errorResponse)
                        Log.i("FaselHD", "WV-HTTP-ERR generation=${session.gen} status=${errorResponse?.statusCode} url=${request?.url} main=${request?.isForMainFrame}")
                        
                        val status = errorResponse?.statusCode ?: 0
                        val isMainFrame = request?.isForMainFrame == true
                        
                        if ((status == 404 || status == 403) && isMainFrame) {
                            println("FaselHD: [Gen ${session.gen}] $status encountered for target URL, aborting sequence.")
                            val activeUrl = view?.tag as? String
                            val isMainPlayerUrl = isMainFrame && activeUrl != null && request?.url?.toString()?.normalizeHttpUrl()?.substringBefore("#") == activeUrl.normalizeHttpUrl().substringBefore("#")
                            if (isMainPlayerUrl) {
                                // DO NOT ABORT on main frame failure — let probe/watchdog handle it
                                Log.w("FaselHD", "WV-HTTP-ERR gen=${session.gen} status=${errorResponse?.statusCode} on playerUrl — keeping session alive")
                            } else {
                                failedTokenUrls.add(playerUrl)
                                session.completeFailure("FAILHTTP$status")
                            }
                        }
                    }
                    
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val u = request.url.toString()
                        val isMain = request.isForMainFrame
                        val activeUrl = view.tag as? String
                        val sameMainPlayer =
                            isMain &&
                            activeUrl != null &&
                            u.normalizeHttpUrl().substringBefore("#") ==
                            activeUrl.normalizeHttpUrl().substringBefore("#")

                        if (u.contains("071kk.com/5007")) {
                            Log.i("FaselHD", "WV-5007-INTERCEPT gen=${session.gen} making native OkHttp call")
                            return try {
                                val nativeRequest = okhttp3.Request.Builder()
                                    .url(u)
                                    .apply {
                                        request.requestHeaders.forEach { (k, v) -> addHeader(k, v) }
                                        val cookies = CookieManager.getInstance().getCookie("https://071kk.com")
                                        if (!cookies.isNullOrBlank()) addHeader("Cookie", cookies)
                                    }
                                    .build()

                                val response = app.baseClient.newCall(nativeRequest).execute()
                                val bodyBytes = response.body?.bytes() ?: byteArrayOf()
                                val contentTypeHeader = response.header("Content-Type").orEmpty()
                                val mime = contentTypeHeader.substringBefore(";").ifBlank { "application/json" }
                                val charset = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE)
                                    .find(contentTypeHeader)?.groupValues?.get(1) ?: "UTF-8"

                                val bodyText = try {
                                    String(bodyBytes, charset(charset))
                                } catch (e: Exception) {
                                    String(bodyBytes, Charsets.UTF_8)
                                }

                                Log.i("FaselHD", "WV-5007-BODY gen=${session.gen} len=${bodyBytes.size} mime=$mime charset=$charset sample=${bodyText.take(300)}")

                                val m3u8 = Regex(""""file"\s*:\s*"(https?://[^"]*\.m3u8[^"]*)"""")
                                    .find(bodyText)?.groupValues?.get(1)
                                    ?: Regex(""""src"\s*:\s*"(https?://[^"]*\.m3u8[^"]*)"""")
                                    .find(bodyText)?.groupValues?.get(1)

                                if (m3u8 != null) {
                                    Log.i("FaselHD", "WV-5007-M3U8 gen=${session.gen} FOUND url=$m3u8")
                                    session.completeSuccess(m3u8)
                                } else {
                                    Log.w("FaselHD", "WV-5007-BODY gen=${session.gen} no m3u8 in response, body=$bodyText")
                                }

                                val respHeaders = response.headers.names()
                                    .filterNot { it.equals("Content-Encoding", true) || it.equals("Content-Length", true) }
                                    .associateWith { name -> response.header(name).orEmpty() }

                                WebResourceResponse(
                                    mime,
                                    charset,
                                    response.code,
                                    response.message.ifBlank { "OK" },
                                    respHeaders,
                                    bodyBytes.inputStream()
                                )
                            } catch (e: Exception) {
                                Log.e("FaselHD", "WV-5007-FAIL gen=${session.gen}: ${e.message}")
                                null
                            }
                        }

                        if (sameMainPlayer) {
                            if (cachedPlayerHtml != null) {
                                val hookScript = buildJwHookScript()
                                val html = cachedPlayerHtml!!

                                val injected = html.replace(
                                    "<head>",
                                    "<head><script type=\"text/javascript\">$hookScript</script>",
                                    ignoreCase = true
                                )
                                Log.i("FaselHD", "WV-INJECT-HTML gen=${session.gen} url=$u")
                                return WebResourceResponse(
                                    "text/html", "UTF-8",
                                    injected.byteInputStream(Charsets.UTF_8)
                                )
                            }
                            Log.i("FaselHD", "WV-NATIVE-PASS gen=${session.gen} exact main-frame playerUrl")
                            return null
                        }

                        // Native interception is the primary path for nested iframe players
                        val isMedia = u.contains(".m3u8", ignoreCase = true)
                            || u.contains(".mp4", ignoreCase = true)
                            || u.contains("/hls/", ignoreCase = true)
                            || u.contains("master.", ignoreCase = true)
                            || u.contains("/playlist", ignoreCase = true)
                            || u.contains("index.m3u8", ignoreCase = true)

                        if (isMedia && !u.contains("chunk") && !u.contains("segment") && !u.contains(".ts")) {
                            Log.i("FaselHD", "INTERCEPT-HIT gen=${session.gen} url=$u main=${request.isForMainFrame}")
                            session.completeSuccess(u)
                            return null
                        }

                        if (u.contains("jwpcdn.com") || u.contains("jwplayer")) {
                            return null
                        }
                        
                        val blockList = listOf("doubleclick.net", "googlesyndication.com", "adservice.google")
                        if (blockList.any { u.contains(it) }) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }

                        if (u.contains("cdn-cgi/challenge", true) || u.contains("cdn-cgi/challenge-platform", true)) {
                            lastChallengeMs = System.currentTimeMillis()
                        }

                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        super.onPageFinished(view, url)
                        val currentUrl = url ?: ""
                        if (currentUrl.contains("challenges.cloudflare.com", true) || currentUrl.contains("/cdn-cgi/", true)) return

                        val isPlayerPage = currentUrl.isPlayerUrl()
                        if (isPlayerPage) {
                            val myGen = session.gen
                            lastOnPageFinishedMs = System.currentTimeMillis()
                            
                            if (session.quietGateStarted.compareAndSet(false, true)) {
                                val checkInterval = 2000L
                                val maxChecks = 75
                                repeat(maxChecks) { i ->
                                    mainHandler.postDelayed({
                                        val active = activeSession.get()
                                        if (active == null || active.gen != myGen || session.closed.get()) return@postDelayed
                                        
                                        if (lastChallengeMs > lastOnPageFinishedMs) {
                                            return@postDelayed
                                        }
                                                                          val quiet = System.currentTimeMillis() - lastChallengeMs > 3000
                                        if (quiet && session.captureWindowStarted.compareAndSet(false, true)) {
                                            println("FaselHD: [Gen ${session.gen}] Gate passed. Re-injecting probe.")
                                            session.gatePassedAt = System.currentTimeMillis()
                                            injectJwProbe(view, session)
                                        }
                                    }, i * checkInterval)
                                }
                            }
                        }
                    }
                }
                
                continuation.resume(wv)
            }
        } ?: return@withTimeoutOrNull null
        
        mainHandler.post {
            Log.i("FaselHD", "WV-START generation=$gen url=$playerUrl referer=$referer")
            webView.loadUrl(playerUrl, mapOf("Referer" to referer, "Origin" to playerHost, "User-Agent" to userAgent))
        }

        try {
            session.result.await()
        } finally {
            val finalUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { 
                runCatching { webView.url }.getOrNull() 
            }
            Log.i("FaselHD", "WV-FINAL-URL generation=$gen url=$finalUrl")
            cachedPlayerHtml = null
            if (session.closed.compareAndSet(false, true)) {
                activeSession.compareAndSet(session, null)
                // Mutex removal moved to loadLinks to prevent race re-entry
                // tokenClaimed.remove(playerUrl)
                mainHandler.post {
                    runCatching { webView.stopLoading() }
                    runCatching { webView.destroy() }
                }
            }
        }
    }
    override val mainPage = mainPageOf(
        "/main" to "الرئيسية",
        "/most_recent" to "المضاف حديثاً",
        "/movies" to "أفلام",
        "/series" to "مسلسلات",
        "/anime" to "الأنمي",
        "/tvshows" to "البرامج التلفزيونية",
        "/dubbed-movies" to "أفلام مدبلجة",
        "/hindi" to "أفلام هندية",
        "/asian-movies" to "أفلام آسيوية",
        "/anime-movies" to "أفلام أنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val host = resolveHost()
        val url = if (page == 1) "$host${request.data}"
        else "$host${request.data.trimEnd('/')}/page/$page"

        println("FaselHD Debug: getMainPage fetching url=$url")
        val doc = safeGet(url, host) 
        if (doc == null) {
            println("FaselHD Debug: getMainPage safeGet returned null for url=$url")
            return newHomePageResponse(request.name, emptyList())
        }

        // Select all content items — slider + grid — then deduplicate by URL
        val elements = doc.select("div.postDiv, article, .entry-box, .blockMovie, .epDivHome, .swiper-slide")
        println("FaselHD Debug: getMainPage selector found ${elements.size} elements for url=$url")

        val results = elements.mapNotNull { it.toSearchResult() }.distinctBy { it.url }
        println("FaselHD Debug: getMainPage mapped to ${results.size} distinct SearchResponses for url=$url")

        return newHomePageResponse(request.name, results)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val host = resolveHost()
        val doc = safeGet("$host/?s=$query", host) ?: return emptyList()
        return doc.select("div.postDiv, article, .entry-box, .blockMovie, .epDivHome").mapNotNull { it.toSearchResult() }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val htmlClass = this.className()
        // Site uses <div class="h1"> for titles (confirmed from live HTML)
        val title = selectFirst("div.h1, .h1, div.h4, .h4, div.h5, .h5, .entry-title, h1, h2, h3, h4, h5")?.text()?.trim()
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }

        if (title.isNullOrBlank()) {
            println("FaselHD Debug: toSearchResult failed - title is null or blank for class=$htmlClass")
            return null
        }

        var rawHref = selectFirst("a")?.attr("href")
        if (rawHref == null) {
            println("FaselHD Debug: toSearchResult failed - rawHref is null for title=$title class=$htmlClass")
            return null
        }
        
        if (rawHref.startsWith("/")) {
            rawHref = "$mainUrl$rawHref"
        } else if (!rawHref.startsWith("http")) {
            println("FaselHD Debug: toSearchResult failed - rawHref ($rawHref) does not start with http for title=$title")
            return null
        }

        // Normalize the URL to the resolved host (site redirects between fasel-hd.cam and faselhdx.bid)
        val href = normalizeUrl(rawHref, mainUrl)

        // Lazy-loaded images use blank.gif as src — must check data-src first
        val img = selectFirst("img")
        val poster = img?.let {
            listOf("data-src", "data-original", "data-lazy-src", "src")
                .map { attr -> it.attr(attr) }
                .firstOrNull { v -> v.isNotEmpty() && !v.contains("blank.gif") }
                ?: it.attr("data-src").takeIf { it.isNotEmpty() }  // fallback: even blank.gif data-src
        }?.let {
            when {
                it.startsWith("http") -> it
                it.startsWith("//") -> "https:$it"
                it.startsWith("/") -> "$mainUrl$it"
                else -> null
            }
        }

        val quality = selectFirst("span.quality, span.qualitySpan")?.text()

        // Detect series by all episode URL patterns used by the site
        val isEpisodeUrl = rawHref.contains("/episodes/") || rawHref.contains("/episode/") ||
            rawHref.contains("-episodes/") || rawHref.contains("/tvepisodes/") ||
            rawHref.contains("/anime-episodes/") || rawHref.contains("/asian-episodes/")
        val isSeriesUrl = rawHref.contains("/series/") || rawHref.contains("/anime/") ||
            rawHref.contains("/tvshows/") || rawHref.contains("/asian-series/")
        val type = if (isEpisodeUrl || isSeriesUrl) TvType.TvSeries else TvType.Movie

        println("FaselHD Debug: toSearchResult SUCCESS - title=$title, href=$href, type=$type")

        return newMovieSearchResponse(title, href, type) {
            posterUrl = poster?.takeIf { it.isNotBlank() }
            this.quality = getQualityFromString(quality)
            buildPosterHeaders(posterUrl, href)?.let {
                posterHeaders = it
            }
        }
    }

    private data class ParsedSeason(val title: String, val url: String, val seasonNumber: Int)

    private fun parseSeasonNumber(title: String): Int? {
        val cleanTitle = title.trim()
        val lowerTitle = cleanTitle.lowercase()
        println("FaselHD Debug: parseSeasonNumber analyzing title='$cleanTitle'")

        // Priority 1: Arabic ordinal words (الموسم الأول = S1, الموسم الثاني = S2, etc.)
        val ordinalMap = listOf(
            listOf("الأول", "الاول", "أولى", "اولى") to 1,
            listOf("الثاني", "التاني", "ثانية") to 2,
            listOf("الثالث", "التالت", "ثالثة") to 3,
            listOf("الرابع", "رابعة") to 4,
            listOf("الخامس", "خامسة") to 5,
            listOf("السادس", "سادسة") to 6,
            listOf("السابع", "سابعة") to 7,
            listOf("الثامن", "ثامنة") to 8,
            listOf("التاسع", "تاسعة") to 9,
            listOf("العاشر", "عاشرة") to 10,
            listOf("الحادي عشر", "الحادية عشرة") to 11,
            listOf("الثاني عشر", "الثانية عشرة") to 12
        )
        for ((words, num) in ordinalMap) {
            if (words.any { it in lowerTitle }) {
                println("FaselHD Debug: parseSeasonNumber found arabic ordinal ($num) for title='$cleanTitle'")
                return num
            }
        }

        // Priority 2: Number DIRECTLY after season keyword (e.g. "الموسم 3", "Season 3", "S3")
        // Only matches 1-2 digit numbers to avoid years/IDs
        val afterKeyword = Regex(
            """(?:الموسم|موسم|season|s)\s*(\d{1,2})(?:\D|$)""",
            RegexOption.IGNORE_CASE
        ).find(lowerTitle)?.groupValues?.get(1)?.toIntOrNull()
        if (afterKeyword != null) {
            println("FaselHD Debug: parseSeasonNumber found keyword number ($afterKeyword) for title='$cleanTitle'")
            return afterKeyword
        }

        // Priority 3: English ordinals
        val englishOrdinal = when {
            "first" in lowerTitle -> 1
            "second" in lowerTitle -> 2
            "third" in lowerTitle -> 3
            "fourth" in lowerTitle -> 4
            "fifth" in lowerTitle -> 5
            "sixth" in lowerTitle -> 6
            "seventh" in lowerTitle -> 7
            "eighth" in lowerTitle -> 8
            "ninth" in lowerTitle -> 9
            "tenth" in lowerTitle -> 10
            else -> null
        }
        
        if (englishOrdinal != null) {
            println("FaselHD Debug: parseSeasonNumber found english ordinal ($englishOrdinal) for title='$cleanTitle'")
        } else {
            println("FaselHD Debug: parseSeasonNumber failed to extract number from title='$cleanTitle'")
        }
        return englishOrdinal
    }

    private fun extractUrlFromOnclick(onclick: String, host: String): String? {
        val pattern = Regex("""window\.location\.href\s*=\s*['"]([^'"]+)['"]""")
        val match = pattern.find(onclick)?.groupValues?.get(1) ?: return null
        return if (match.startsWith("http")) match else "$host${if (match.startsWith("/")) "" else "/"}$match"
    }

    private fun parseEpisodesFromDoc(doc: Document, host: String): List<Episode> {
        val hostDomain = runCatching { java.net.URI(host).host }.getOrNull().orEmpty()
        val shareHosts = listOf(
            "facebook.com", "twitter.com", "x.com", "telegram.me", "t.me",
            "whatsapp:", "mailto:", "instagram.com", "pinterest.com"
        )
        val rawLinks = doc.select(
            "#epAll a, div.epAll a, #DivEpisodesList a, .episodes-list a, a[href*='/episodes/']"
        ).filter { el ->
            val href = el.attr("href")
            val sameSite = href.startsWith("/") ||
                (hostDomain.isNotEmpty() && href.contains(hostDomain)) ||
                href.contains("faselhd") || href.contains("faselhdx")
            href.isNotEmpty() &&
                !href.startsWith("javascript") &&
                sameSite &&
                shareHosts.none { href.contains(it, ignoreCase = true) }
        }
        println("FaselHD Debug: parseEpisodesFromDoc found ${rawLinks.size} valid episode links")

        val episodes = rawLinks.mapIndexed { idx, el ->
            var rawHref = el.attr("href")
            if (rawHref.startsWith("/")) rawHref = "$host$rawHref"

            val epUrl = normalizeUrl(rawHref, host)
            val epTitle = el.text().trim()
            val epNum = Regex("""\d+""").find(epTitle)?.value?.toIntOrNull() ?: (idx + 1)

            println("FaselHD Debug: parsed episode -> title='$epTitle', url='$epUrl', num=$epNum")

            newEpisode(epUrl) {
                name = epTitle
                episode = epNum
            }
        }.distinctBy { it.data }
        
        println("FaselHD Debug: parseEpisodesFromDoc returning ${episodes.size} distinct episodes")
        return episodes
    }

    override suspend fun load(url: String): LoadResponse? {
        println("FaselHD: load -> $url")
        val host = resolveHost()
        val pageUrl = normalizeUrl(url, host)
        println("FaselHD: Normalized page URL -> $pageUrl")

        val doc = safeGet(pageUrl, pageUrl) ?: return null

        val title = doc.selectFirst("div.title, h1.postTitle, div.h1, .entry-title, h1")
            ?.text() ?: doc.title()

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst("meta[property='og:image:secure_url']")?.attr("content")
                ?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst("meta[name='twitter:image']")?.attr("content")
                ?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst("div.posterImg img, .entry-thumbnail img, img.posterImg")?.let {
                it.attr("data-src").ifEmpty { it.attr("src") }
            }?.let { if (it.startsWith("//")) "https:$it" else it }

        val finalPoster = poster?.takeIf { it.isNotBlank() }
        val desc = doc.selectFirst("div.singleDesc p, div.singleDesc, .entry-content p")?.text()
        val year = doc.select("a[href*='series_year'], a[href*='movies_year']")
            .firstOrNull()?.text()?.toIntOrNull()
        val recs = doc.select("div.postDiv, article, .entry-box").mapNotNull { it.toSearchResult() }

        val isEpisodePage = "/episodes/" in pageUrl || "/episode/" in pageUrl
        val isSeries =
            "/series/" in pageUrl || "/tvshow" in pageUrl ||
                "/anime/" in pageUrl || "/asian-series/" in pageUrl ||
                doc.select("#seasonList, div.seasonLoop, .seasonDiv, #epAll, div.epAll, #DivEpisodesList").isNotEmpty() ||
                doc.select("a[href*='/episodes/']").isNotEmpty()

        println("FaselHD Debug: load isEpisodePage=$isEpisodePage, isSeries=$isSeries for url=$pageUrl")

        return when {
            isSeries -> {
                val seasons = mutableListOf<ParsedSeason>()
                val seasonElements = doc.select("#seasonList a, div.seasonLoop a, #seasonList .seasonDiv, div.seasonLoop .seasonDiv, .seasonDiv")
                println("FaselHD Debug: load found ${seasonElements.size} season elements")
                
                seasonElements.forEachIndexed { idx, el ->
                    val sTitle = el.text().trim()
                    val url = if (el.tagName() == "a") {
                        var h = el.attr("href")
                        if (h.startsWith("/")) h = "$host$h"
                        h
                    } else {
                        val onclick = el.attr("onclick")
                        if (onclick.isNotEmpty()) extractUrlFromOnclick(onclick, host) else null
                    }
                    if (!url.isNullOrBlank()) {
                        val sUrl = normalizeUrl(url, host)
                        val sNum = parseSeasonNumber(sTitle) ?: (idx + 1)
                        println("FaselHD Debug: extracted season url=$sUrl, title='$sTitle', num=$sNum")
                        seasons.add(ParsedSeason(sTitle, sUrl, sNum))
                    } else {
                        println("FaselHD Debug: failed to extract url for season element title='$sTitle'")
                    }
                }

                val allEpisodes = mutableListOf<Episode>()

                if (seasons.isEmpty()) {
                    println("FaselHD Debug: no seasons found, parsing episodes from main doc directly")
                    val eps = parseEpisodesFromDoc(doc, host)
                    eps.forEach { it.season = 1 }
                    allEpisodes.addAll(eps)
                } else {
                    println("FaselHD Debug: fetching ${seasons.distinctBy { it.url }.size} seasons concurrently")
                    val deferreds = seasons.distinctBy { it.url }.map { season ->
                        ioScope.async {
                            try {
                                val sDoc = if (season.url == pageUrl) doc else safeGet(season.url, pageUrl)
                                if (sDoc != null) {
                                    val eps = parseEpisodesFromDoc(sDoc, host)
                                    eps.forEach { it.season = season.seasonNumber }
                                    println("FaselHD Debug: season ${season.seasonNumber} loaded ${eps.size} episodes")
                                    eps
                                } else {
                                    println("FaselHD Debug: failed to load doc for season ${season.seasonNumber}")
                                    emptyList()
                                }
                            } catch (e: Throwable) {
                                println("FaselHD Debug: Error fetching season ${season.seasonNumber}: ${e.message}")
                                emptyList()
                            }
                        }
                    }
                    val results = deferreds.awaitAll()
                    results.forEach { allEpisodes.addAll(it) }
                }

                // If it is an episode page and the current pageUrl itself is not in the list,
                // add it explicitly.
                if (isEpisodePage && allEpisodes.none { it.data == pageUrl }) {
                    val epNum = Regex("""\d+""").find(title)?.value?.toIntOrNull() ?: 1
                    allEpisodes.add(newEpisode(pageUrl) {
                        name = title
                        episode = epNum
                        season = 1
                    })
                }

                val sortedEpisodes = allEpisodes.distinctBy { it.data }
                    .sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 1 }))

                println("FaselHD Debug: load TVSeries returning ${sortedEpisodes.size} episodes")

                newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, sortedEpisodes) {
                    posterUrl = finalPoster
                    backgroundPosterUrl = finalPoster
                    this.year = year
                    plot = desc
                    recommendations = recs
                    buildPosterHeaders(finalPoster, pageUrl)?.let { posterHeaders = it }
                }
            }

            isEpisodePage -> {
                newTvSeriesLoadResponse(
                    title,
                    pageUrl,
                    TvType.TvSeries,
                    listOf(newEpisode(pageUrl) { name = title })
                ) {
                    posterUrl = finalPoster
                    backgroundPosterUrl = finalPoster
                    this.year = year
                    plot = desc
                    buildPosterHeaders(finalPoster, pageUrl)?.let { posterHeaders = it }
                }
            }

            else -> {
                newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                    posterUrl = finalPoster
                    backgroundPosterUrl = finalPoster
                    this.year = year
                    plot = desc
                    recommendations = recs
                    buildPosterHeaders(finalPoster, pageUrl)?.let { posterHeaders = it }
                }
            }
        }
    }

    private fun String.isPlayerUrl(): Boolean {
        return contains("videoplayer", true) || contains("video_player", true)
    }

    private fun String.hasPlayerToken(): Boolean {
        return contains("playertoken", true) || contains("player_token", true)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        println("FaselHD: loadLinks for data -> $data")
        failedTokenUrls.clear()
        tokenClaimed.clear()
        val attemptedPlayerUrls = mutableSetOf<String>()

        val host = resolveHost()
        val pageUrl = normalizeUrl(data, host)
        println("FaselHD: Normalized loadLinks URL -> $pageUrl")

        val doc = safeGet(pageUrl, pageUrl) ?: return false
        val html = doc.html()

        val allPlayerUrls = mutableListOf<String>()

        val episodePlayerUrls = extractEpisodePlayerUrls(html, pageUrl)
        for (candidate in episodePlayerUrls) {
            Log.i("FaselHD", "Episode HTML player candidate => $candidate")
            allPlayerUrls.add(candidate)
        }

        // 1. Extract from multi-server tabs
        doc.select("ul.tabs-ul li").sortedByDescending { it.hasClass("active") }.forEach { li ->
            val onclick = li.attr("onclick")
            Regex("""(?:playertoken|player_token)=([^'"]+)""", RegexOption.IGNORE_CASE).find(onclick)?.groupValues?.get(1)?.let { token ->
                allPlayerUrls.add("$host/videoplayer?playertoken=$token")
            }
        }

        // 2. Extract from primary iframe (data-src preferred, fallback to src)
        val iframePlayerUrl = doc.selectFirst(
            "iframe[name=playeriframe], " +
            "iframe[src*=videoplayer], " +
            "iframe[data-src*=videoplayer], " +
            "iframe[src*=video_player], " +
            "iframe[data-src*=video_player]"
        )?.let {
            it.attr("abs:data-src").ifEmpty { it.attr("abs:src") }
        }?.takeIf { it.isNotBlank() }
        
        if (iframePlayerUrl != null) {
            allPlayerUrls.add(iframePlayerUrl)
        }

        // 3. Fallback to JS variables if all else fails
        if (allPlayerUrls.isEmpty()) {
            val regexPlayerUrl = sequenceOf(
                Regex(
                    """(?:src|url)\s*[=:]\s*["'](https?://[^"'\\]*(?:videoplayer|video_player)\?(?:playertoken|player_token)=[^"']+)["']""",
                    RegexOption.IGNORE_CASE
                ),
                Regex(
                    """((?:https?://|//|/)?[^"'\s\\]*(?:videoplayer|video_player)\?(?:playertoken|player_token)=[^"'\s\\]+)""",
                    RegexOption.IGNORE_CASE
                )
            ).mapNotNull { it.find(html)?.groupValues?.getOrNull(1) }
                .firstOrNull()
                ?.let { found ->
                    when {
                        found.startsWith("http://", true) || found.startsWith("https://", true) -> normalizeUrl(found, host)
                        found.startsWith("//") -> "https:$found"
                        found.startsWith("/") -> "$host$found"
                        else -> "$host/${found.removePrefix("/")}"
                    }
                }
            if (regexPlayerUrl != null) {
                allPlayerUrls.add(regexPlayerUrl)
            }
        }

        val uniquePlayerUrls = allPlayerUrls.map { normalizeUrl(it, host) }.distinct()

        if (uniquePlayerUrls.isEmpty()) {
            println("FaselHD: No player URLs found, final rawScan of original page")
            Log.i("FaselHD", "RESOLVE-EXIT generation=-1 exit=${ResolveExit.FAIL_NO_PLAYER_URL.name} lastPage=$pageUrl lastCandidate=none")
            return rawScan(html, pageUrl, callback)
        }

        var foundStream = false
        var lastCandidate = "none"

        for (index in uniquePlayerUrls.indices) {
            if (index > 0) {
                Log.i("FaselHD", "CANDIDATE-REFRESH clearing CF cookies before refetch")
                withContext(Dispatchers.Main) {
                    val cm = android.webkit.CookieManager.getInstance()
                    val host = pageUrl.hostOrigin()
                    cm.setCookie(host, "cf_clearance=; Max-Age=0; Path=/")
                    cm.flush()
                }
            }

            val rawPlayerUrl = if (index > 0) {
                Log.i("FaselHD", "CANDIDATE-REFRESH fetching fresh HTML for candidate $index")
                val freshHtml = runBlocking { safeGet(pageUrl, pageUrl)?.html() } ?: ""
                val freshUrls = extractEpisodePlayerUrls(freshHtml, pageUrl).toMutableList()
                
                // Also extract from multi-tabs in case first extraction missed them
                val host2 = resolveHost()
                org.jsoup.Jsoup.parse(freshHtml).select("ul.tabs-ul li").sortedByDescending { it.hasClass("active") }.forEach { li ->
                    Regex("""(?:playertoken|player_token)=([^'"]+)""", RegexOption.IGNORE_CASE).find(li.attr("onclick"))?.groupValues?.get(1)?.let { token ->
                        freshUrls.add("$host2/videoplayer?playertoken=$token")
                    }
                }
                
                val distinctFresh = freshUrls.map { normalizeUrl(it, host2) }.distinct()
                var newRawUrl: String? = null
                for (candidate in distinctFresh) {
                    if (candidate !in attemptedPlayerUrls) {
                        newRawUrl = candidate
                        break
                    }
                }
                newRawUrl ?: uniquePlayerUrls.getOrNull(index) ?: continue
            } else {
                uniquePlayerUrls[index]
            }

            if (!attemptedPlayerUrls.add(rawPlayerUrl)) {
                Log.i("FaselHD", "CANDIDATE-SKIP already attempted: ${rawPlayerUrl.take(60)}")
                continue
            }

            if (index > 0) {
                val delayMs = if (index == 1) 1_500L else 3_000L
                Log.i("FaselHD", "CANDIDATE-DELAY ${delayMs}ms before candidate $index")
                delay(delayMs)
            }

            if (failedTokenUrls.contains(rawPlayerUrl)) {
                Log.i("FaselHD", "CANDIDATE-SKIP already dead: ${rawPlayerUrl.take(60)}")
                continue
            }

            try {
                lastCandidate = rawPlayerUrl
                val playerHost = java.net.URI(rawPlayerUrl).let { "${it.scheme}://${it.host}" }
                println("FaselHD: Extracted playerUrl -> $rawPlayerUrl, playerHost -> $playerHost")

                // Fix #1: Try SafeGet first to avoid single-use token consumption in WebView
                val videoPageHtml = safeGet(
                    rawPlayerUrl, 
                    referer = pageUrl,
                    headers = mapOf("User-Agent" to USER_AGENT)
                )?.html() ?: run {
                    Log.i("FaselHD", "SAFEGET-NULL falling back to WebView")
                    null
                }
                if (videoPageHtml != null) {
                    val cleanHtml = videoPageHtml.replace("\\/", "/")
                    
                    val patterns = listOf(
                        Regex("""(?:["']?file["']?\s*[:=]\s*["'])(https?://[^"']+\.(?:m3u8|mp4)[^"']*)"""),
                        Regex("""(?:["']?src["']?\s*[:=]\s*["'])(https?://[^"']+\.(?:m3u8|mp4)[^"']*)"""),
                        Regex("""["'](https?://[^"']+\.(?:m3u8|mp4)[^"']*)["']"""),
                        Regex("""(https?://[^\s"'<>]+\.m3u8[^\s"'<>]*)"""),
                        Regex("""(https?://[^\s"'<>]+\.mp4[^\s"'<>]*)""")
                    )

                    var streamUrl: String? = null
                    for (pattern in patterns) {
                        val match = pattern.find(cleanHtml)
                        if (match != null) {
                            val candidate = match.groupValues.getOrNull(1) ?: match.value
                            if (candidate.isNotBlank()) {
                                streamUrl = candidate
                                break
                            }
                        }
                    }

                    if (streamUrl != null) {
                        Log.i("FaselHD", "SAFEGET-HIT url=$streamUrl")
                        val serverName = if (uniquePlayerUrls.size > 1) "$name Server ${index + 1}" else name
                        callback(
                            newExtractorLink(
                                name,
                                serverName,
                                streamUrl,
                                if (streamUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                referer = rawPlayerUrl
                                quality = getVideoQuality(streamUrl)
                            }
                        )
                        foundStream = true
                        Log.i("FaselHD", "RESOLVE-EXIT generation=-1 exit=${ResolveExit.SUCCESS_MEDIA.name} lastPage=$pageUrl lastCandidate=$rawPlayerUrl")
                        break
                    }
                    Log.i("FaselHD", "SAFEGET-MISS url=$rawPlayerUrl sample=${videoPageHtml.take(500).replace("\n", " ")}")
                }

                val resolved = extractM3u8ViaWebView(
                    playerUrl = rawPlayerUrl,
                    playerHost = playerHost,
                    referer = pageUrl,
                    cachedHtml = videoPageHtml
                )
                println("FaselHD: extractM3u8ViaWebView returned -> $resolved")

                if (!resolved.isNullOrBlank() && !resolved.startsWith("FAIL_")) {
                    val serverName = if (uniquePlayerUrls.size > 1) "$name Server ${index + 1}" else name
                    callback(
                        newExtractorLink(
                            name,
                            serverName,
                            resolved,
                            if (resolved.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            referer = rawPlayerUrl
                            quality = getVideoQuality(resolved)
                        }
                    )
                    foundStream = true
                    Log.i("FaselHD", "RESOLVE-EXIT generation=-1 exit=${ResolveExit.SUCCESS_MEDIA.name} lastPage=$pageUrl lastCandidate=$rawPlayerUrl")
                    break
                } else {
                    Log.i("FaselHD", "CANDIDATE-FAIL reason=${resolved ?: "TIMEOUT"} url=$rawPlayerUrl")
                    Log.i("FaselHD", "CANDIDATE-NEXT remaining=${uniquePlayerUrls.size - index - 1}")
                }
            } catch (e: Throwable) {
                Log.e("FaselHD", "Candidate $index extraction failed: ${e.message}")
            } finally {
                // Remove from claim ONLY when entire candidate slot is finished
                tokenClaimed.remove(rawPlayerUrl)
            }
        }

        if (!foundStream) {
            println("FaselHD: Everything failed, final rawScan of original page")
            Log.i("FaselHD", "RESOLVE-EXIT generation=-1 exit=${if(lastCandidate=="none") ResolveExit.FAIL_NO_PLAYER_URL.name else ResolveExit.FAIL_PROBE_NO_HIT.name} lastPage=$pageUrl lastCandidate=$lastCandidate")
            return rawScan(html, pageUrl, callback)
        }
        
        return true
    }

    private fun extractFromPlayerHtml(html: String): List<String> {
        val patterns = listOf(
            Regex("""\bfile\b\s*[:=]\s*["'](https?://[^"']+)["']"""),
            Regex("""<source[^>]+src=["'](https?://[^"']+)["']"""),
            Regex("""(?:src|source|url|file)\s*[=:]\s*["'](https?://[^"']+\.m3u8[^"']*)["']"""),
            Regex("""(https?://[^\s"'\\]+/(?:hls|playlist|index)[^\s"'\\]*\.m3u8[^\s"'\\]*)"""),
            Regex("""["'](https?://[^\s"'\\]+\.mp4[^\s"'\\]*)["']""")
        )
        return patterns.flatMap { it.findAll(html).map { m -> m.groupValues[1] } }.distinct()
    }

    private suspend fun rawScan(
        html: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        println("FaselHD: Starting rawScan for $referer")
        val urls = Regex("""(https?://[^\s"'\\]+\.(?:m3u8|mp4)[^\s"'\\]*)""")
            .findAll(html)
            .map { it.groupValues[1] }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()

        println("FaselHD: rawScan found ${urls.size} potential links")
        if (urls.isEmpty()) return false

        urls.forEach { url ->
            val isM3u8 = url.contains(".m3u8", true)
            callback(
                newExtractorLink(
                    name,
                    name,
                    url,
                    if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    quality = getVideoQuality(url)
                }
            )
        }
        return true
    }

    private fun getVideoQuality(url: String) = when {
        "1080" in url -> Qualities.P1080.value
        "720" in url -> Qualities.P720.value
        "480" in url -> Qualities.P480.value
        "360" in url -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }
}


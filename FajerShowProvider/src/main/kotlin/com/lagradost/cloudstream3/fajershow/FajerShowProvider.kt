@file:Suppress("DEPRECATION")

package com.lagradost.cloudstream3.fajershow

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class FajerShowProvider : MainAPI() {
    private inline fun <reified T> parseJson(text: String): T {
        return mapper.readValue(text)
    }

    override var lang = "ar"
    override var mainUrl = "https://fajer.show"
    override var name = "FajerShow"
    override val usesWebView = true
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    // The manual Cloudflare verification can take a while for a human, so give the
    // app generous limits instead of cancelling the dialog after the default timeout.
    override val getMainPageTimeoutMs: Long? = 10 * 60 * 1000
    override val searchTimeoutMs: Long? = 10 * 60 * 1000
    override val loadTimeoutMs: Long? = 10 * 60 * 1000
    override val loadLinksTimeoutMs: Long? = 10 * 60 * 1000

    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.groupValues?.firstOrNull()?.toIntOrNull()
    }

    // ---------- Cloudflare verification (same approach as EgyDead / Shahid4u) ----------
    // The site shows a Cloudflare challenge which a hidden WebView can never solve.
    // We show a real WebView once, let the human verify, and then reuse that same solved
    // WebView session for every page fetch.

    private val cfTag = "FajerShowCF"
    private val manualSolveMutex = Mutex()
    private var lastManualSolveCancel = 0L

    @Volatile
    private var solverWebView: WebView? = null

    @Volatile
    private var solverBridgeHandler: ((String?) -> Unit)? = null

    @Volatile
    private var lastSolvedUa: String? = null

    @Volatile
    private var lastSeenUrl: String? = null

    @Volatile
    private var solvedOrigin: String? = null

    private val fetchMutex = Mutex()

    private fun cfCookieHeader(targetUrl: String = mainUrl): String? {
        return try {
            val cm = CookieManager.getInstance()
            cm.getCookie(targetUrl)?.takeIf { it.contains("cf_clearance") }
                ?: if (targetUrl != mainUrl) cm.getCookie(mainUrl)?.takeIf { it.contains("cf_clearance") } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun hasCfClearance(targetUrl: String = mainUrl): Boolean = cfCookieHeader(targetUrl) != null

    private fun isChallengeHtml(html: String): Boolean {
        return html.contains("id=\"challenge-running\"") ||
            html.contains("id=\"challenge-form\"") ||
            html.contains("id=\"cf-wrapper\"") ||
            html.contains("cf-turnstile") ||
            Regex("""<title[^>]*>\s*Just a moment""", RegexOption.IGNORE_CASE).containsMatchIn(html)
    }

    private fun androidChromeUserAgent(nativeUa: String): String {
        return nativeUa
            .replace("; wv", "")
            .replace(Regex("""\s*Version/\d+(?:\.\d+)*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun isSolverWebViewAlive(): Boolean {
        val wv = solverWebView ?: return false
        val activity = CommonActivity.activity ?: return false
        return wv.context === activity && !activity.isFinishing && !activity.isDestroyed
    }

    private suspend fun ensureSolverWebView(): WebView? {
        if (isSolverWebViewAlive()) return solverWebView
        manualSolveMutex.withLock {
            if (isSolverWebViewAlive()) {
                Log.d(cfTag, "ensureSolverWebView(locked): reusing solved WebView")
                return solverWebView
            }
            val elapsed = System.currentTimeMillis() - lastManualSolveCancel
            if (elapsed < 120_000L) {
                Log.w(cfTag, "ensureSolverWebView: suppressed by cancel cooldown (${elapsed}ms/120000ms)")
                return null
            }
            val wv = showManualSolveDialog()
            if (wv == null) {
                lastManualSolveCancel = System.currentTimeMillis()
                Log.w(cfTag, "ensureSolverWebView: dialog returned null; starting 120s cooldown")
            } else {
                Log.d(cfTag, "ensureSolverWebView: dialog succeeded")
            }
            return wv
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun showManualSolveDialog(): WebView? = withContext(Dispatchers.Main) {
        val activity = CommonActivity.activity ?: run {
            Log.e(cfTag, "showManualSolveDialog: CommonActivity.activity is null")
            return@withContext null
        }
        return@withContext suspendCancellableCoroutine { cont ->
            val finished = AtomicBoolean(false)
            val pageLoaded = AtomicBoolean(false)
            var pollCount = 0
            val webView = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                val rawUa = settings.userAgentString ?: ""
                val cleanUa = androidChromeUserAgent(rawUa)
                settings.userAgentString = cleanUa
                lastSolvedUa = cleanUa
                Log.d(cfTag, "WebView init: cleanUA='$cleanUa'")
                settings.mediaPlaybackRequiresUserGesture = false
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }
            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null) {
                        val lvl = consoleMessage.messageLevel()
                        val msg = "JS[$lvl] ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} -> ${consoleMessage.message()}"
                        when (lvl) {
                            ConsoleMessage.MessageLevel.ERROR -> Log.e(cfTag, msg)
                            ConsoleMessage.MessageLevel.WARNING -> Log.w(cfTag, msg)
                            else -> Log.d(cfTag, msg)
                        }
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
            webView.webViewClient = object : WebViewClient() {
                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    val block = url == null || (!url.startsWith("http://") && !url.startsWith("https://"))
                    return block
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString()
                    return u == null || (!u.startsWith("http://") && !u.startsWith("https://"))
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!url.isNullOrBlank()) lastSeenUrl = url
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    super.onReceivedError(view, request, error)
                    Log.e(cfTag, "onReceivedError: code=${error?.errorCode} desc='${error?.description}' isMain=${request?.isForMainFrame} url=${request?.url}")
                }

                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    Log.w(cfTag, "onReceivedHttpError: status=${errorResponse?.statusCode} isMain=${request?.isForMainFrame} url=${request?.url}")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank()) {
                        lastSeenUrl = url
                        Regex("""^https?://[^/]+""").find(url)?.value?.let { origin ->
                            if (origin.contains("fajer", ignoreCase = true)) solvedOrigin = origin
                        }
                    }
                    val hasCf = hasCfClearance(url ?: mainUrl)
                    view?.evaluateJavascript(
                        "(function(){try{return JSON.stringify({title:document.title,url:location.href,hasTurnstile:!!document.querySelector('.cf-turnstile,iframe[src*=\"challenges.cloudflare.com\"]')});}catch(e){return 'ERR:'+e}})()"
                    ) { value ->
                        Log.d(cfTag, "onPageFinished: url=$url hasCf=$hasCf info=$value")
                        val isChallenge = value == null ||
                            value.contains("Just a moment", ignoreCase = true) ||
                            value.contains("\"hasTurnstile\":true")
                        val titleOk = value != null && !value.contains("\"title\":\"\"") && !isChallenge
                        if (titleOk) {
                            pageLoaded.set(true)
                            runCatching { CookieManager.getInstance().flush() }
                        }
                    }
                }
            }
            webView.addJavascriptInterface(object {
                @JavascriptInterface
                fun post(html: String?) {
                    solverBridgeHandler?.invoke(html)
                }
            }, "FajerShowBridge")

            val dialog = Dialog(activity)
            val layout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val titleView = TextView(activity).apply {
                text = "FajerShow - Cloudflare verification"
                textSize = 18f
                setPadding(40, 30, 40, 10)
            }
            val messageView = TextView(activity).apply {
                text = "Cloudflare is blocking the site. Please complete the verification below. This is needed once; the session is reused afterwards."
                textSize = 14f
                setPadding(40, 0, 40, 20)
            }
            val cancelButton = Button(activity).apply {
                text = "Cancel"
                setOnClickListener { dialog.dismiss() }
            }
            layout.addView(titleView)
            layout.addView(messageView)
            layout.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            layout.addView(cancelButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            dialog.setContentView(layout)
            dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

            val handler = Handler(Looper.getMainLooper())

            fun destroyWebView() {
                runCatching { webView.stopLoading() }
                runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                runCatching { webView.destroy() }
            }

            // Keep the solved WebView alive (attached 1x1) so the cleared browser session is reused.
            fun keepWebView() {
                runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                runCatching {
                    (activity.window?.decorView as? ViewGroup)?.addView(webView, ViewGroup.LayoutParams(1, 1))
                }
                solverWebView = webView
            }

            fun finishSuccess() {
                if (!finished.compareAndSet(false, true)) return
                Log.d(cfTag, "dialog finishSuccess: hasCf=${hasCfClearance()}")
                handler.removeCallbacksAndMessages(null)
                runCatching { CookieManager.getInstance().flush() }
                runCatching { dialog.dismiss() }
                keepWebView()
                if (cont.isActive) cont.resume(webView)
            }

            fun finishCancel() {
                if (!finished.compareAndSet(false, true)) return
                Log.w(cfTag, "dialog finishCancel: pageLoaded=${pageLoaded.get()} hasCf=${hasCfClearance()}")
                handler.removeCallbacksAndMessages(null)
                runCatching { dialog.dismiss() }
                destroyWebView()
                if (cont.isActive) cont.resume(null)
            }

            val poll = object : Runnable {
                var loadedTicks = 0
                override fun run() {
                    if (finished.get()) return
                    pollCount++
                    val checkUrl = lastSeenUrl ?: mainUrl
                    val hasCf = hasCfClearance(checkUrl)
                    if (pageLoaded.get()) loadedTicks++
                    if (pollCount % 5 == 1 || pageLoaded.get()) {
                        Log.d(cfTag, "poll #$pollCount: pageLoaded=${pageLoaded.get()} loadedTicks=$loadedTicks hasCf=$hasCf checkUrl=$checkUrl")
                    }
                    when {
                        pageLoaded.get() && hasCf ->
                            handler.postDelayed({ finishSuccess() }, 1500)
                        // Turnstile passed and the real page loaded, but the clearance cookie
                        // is not visible to CookieManager. We fetch through this WebView, so
                        // its session is enough.
                        pageLoaded.get() && loadedTicks >= 3 -> {
                            Log.d(cfTag, "poll: page loaded without visible cf_clearance - accepting WebView session")
                            handler.postDelayed({ finishSuccess() }, 500)
                        }
                        else -> handler.postDelayed(this, 1000)
                    }
                }
            }

            dialog.setOnDismissListener {
                if (!finished.get()) finishCancel()
            }
            cont.invokeOnCancellation {
                Log.w(cfTag, "dialog coroutine cancelled")
                handler.post {
                    handler.removeCallbacksAndMessages(null)
                    runCatching { dialog.dismiss() }
                    destroyWebView()
                }
            }

            Log.d(cfTag, "dialog showing, loading $mainUrl")
            webView.loadUrl(mainUrl)
            dialog.show()
            handler.postDelayed(poll, 1000)
        }
    }

    /**
     * Fetches a page with the solved WebView's own fetch(), so the request is made by the
     * browser session Cloudflare cleared - same fingerprint, same cookies, same origin.
     */
    private suspend fun webFetch(url: String, postBody: String? = null, timeoutMs: Long = 90_000): String? {
        return fetchMutex.withLock {
            val webView = ensureSolverWebView() ?: return null
            val fetchUrl = if (url.startsWith(mainUrl)) {
                solvedOrigin?.let { origin -> origin + url.removePrefix(mainUrl) } ?: url
            } else url
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val finished = AtomicBoolean(false)
                    val handler = Handler(Looper.getMainLooper())
                    fun finish(rawResult: String?) {
                        if (!finished.compareAndSet(false, true)) return
                        handler.removeCallbacksAndMessages(null)
                        solverBridgeHandler = null
                        if (rawResult != null && rawResult.startsWith("__ERR__:")) {
                            Log.e(cfTag, "webFetch JS error: url=$fetchUrl err=${rawResult.removePrefix("__ERR__:")}")
                            if (cont.isActive) cont.resume(null)
                            return
                        }
                        val challenge = rawResult != null && isChallengeHtml(rawResult)
                        val result = if (challenge) {
                            Log.w(cfTag, "webFetch got challenge HTML! dropping WebView. url=$fetchUrl")
                            val wv = solverWebView
                            solverWebView = null
                            runCatching { (wv?.parent as? ViewGroup)?.removeView(wv) }
                            runCatching { wv?.destroy() }
                            null
                        } else rawResult
                        Log.d(cfTag, "webFetch done: url=$fetchUrl method=${if (postBody == null) "GET" else "POST"} len=${result?.length ?: -1} challenge=$challenge")
                        if (cont.isActive) cont.resume(result)
                    }
                    solverBridgeHandler = { html -> handler.post { finish(html) } }
                    val options = if (postBody == null) {
                        "{credentials:'include'}"
                    } else {
                        "{method:'POST',credentials:'include',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:" +
                            org.json.JSONObject.quote(postBody) + "}"
                    }
                    val js = "(function(){fetch(" + org.json.JSONObject.quote(fetchUrl) + "," + options +
                        ").then(function(r){return r.text()}).then(function(t){FajerShowBridge.post(t)}).catch(function(e){FajerShowBridge.post('__ERR__:'+String(e))});})()"
                    Log.d(cfTag, "webFetch start: url=$fetchUrl (requested $url) method=${if (postBody == null) "GET" else "POST"}")
                    webView.evaluateJavascript(js, null)
                    handler.postDelayed({
                        Log.e(cfTag, "webFetch timeout after ${timeoutMs}ms: url=$fetchUrl")
                        finish(null)
                    }, timeoutMs)
                    cont.invokeOnCancellation { handler.post { finish(null) } }
                }
            }
        }
    }

    private suspend fun fetchDoc(url: String): Document? {
        val html = webFetch(url) ?: return null
        return Jsoup.parse(html, url)
    }

    // ---------- Parsing (DooPlay-based redesign) ----------

    private fun Element.toSearchResponse(): SearchResponse? {
        val url = absUrl("href").ifBlank { attr("href") }.trim()
        if (url.isBlank()) return null
        val title = selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster = selectFirst("img")?.let {
            it.absUrl("src").ifBlank { it.attr("data-src") }.ifBlank { it.attr("src") }
        }
        val badge = selectFirst(".type-badge")?.text()?.trim().orEmpty()
        val tvType = when {
            badge.contains("فيلم") -> TvType.Movie
            badge.contains("مسلسل") -> TvType.TvSeries
            badge.contains("حلق") -> TvType.Movie
            url.contains("/movies/") -> TvType.Movie
            url.contains("/episodes/") -> TvType.Movie
            else -> TvType.TvSeries
        }
        return newMovieSearchResponse(title, fixUrl(url), tvType) {
            this.posterUrl = poster
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/movies/page/" to "أحدث الأفلام",
        "$mainUrl/tvshows/page/" to "أحدث المسلسلات",
        "$mainUrl/genre/arabic-movies/page/" to "أفلام عربية",
        "$mainUrl/genre/english-movies/page/" to "أفلام أجنبية",
        "$mainUrl/genre/arabic-series/page/" to "مسلسلات عربية",
        "$mainUrl/genre/ramadan2026/page/" to "رمضان 2026"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = request.data + page + "/"
        val doc = fetchDoc(pageUrl) ?: return newHomePageResponse(request.name, emptyList())
        val list = doc.select(".item-card").mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = fetchDoc("$mainUrl/?s=$encoded") ?: return emptyList()
        return doc.select(".item-card").mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url) ?: throw ErrorLoadingException("FajerShow: failed to load $url")
        val isEpisode = url.contains("/episodes/")
        val isSeries = url.contains("/tvshows/") && !isEpisode

        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.title().substringBefore("|").trim()
        val poster = doc.selectFirst(".single-poster img")?.let {
            it.absUrl("src").ifBlank { it.attr("src") }
        } ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
        val plot = doc.selectFirst(".single-description")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".synopsis-text")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")
        val year = doc.selectFirst(".single-meta .year")?.text()?.let { y ->
            Regex("""\d{4}""").find(y)?.value?.toIntOrNull()
        }
        val tags = doc.select(".single-genres a").map { it.text().trim() }.filter { it.isNotEmpty() }

        if (isSeries) {
            val episodes = mutableListOf<Episode>()
            doc.select(".season-tab").forEach { tab ->
                val seasonNum = tab.attr("data-season").toIntOrNull()
                val container = seasonNum?.let { doc.selectFirst("#season-$it") } ?: doc.selectFirst(".season-episodes")
                container?.select("a.episode-card")?.forEach { ep ->
                    val epUrl = ep.absUrl("href").ifBlank { ep.attr("href") }.trim()
                    if (epUrl.isNotBlank()) {
                        val numText = ep.selectFirst(".episode-number")?.text()?.trim()
                        val epNum = Regex("""[xX](\d+)""").find(numText ?: "")?.groupValues?.get(1)?.toIntOrNull()
                            ?: Regex("""_ep(\d+)""").find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
                        val epName = ep.selectFirst("h4")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                            ?: numText?.takeIf { it.isNotEmpty() }?.let { "الحلقة $it" }
                            ?: "الحلقة ${epNum ?: ""}"
                        episodes.add(newEpisode(fixUrl(epUrl)) {
                            this.name = epName
                            this.season = seasonNum
                            this.episode = epNum
                        })
                    }
                }
            }
            val sorted = episodes.distinctBy { it.data }
                .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, sorted) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
        }
    }

    private fun queryParam(url: String, key: String): String? {
        val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return null
        for (part in query.split("&")) {
            val k = part.substringBefore("=", "")
            if (k == key) {
                val v = part.substringAfter("=", "")
                return runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            }
        }
        return null
    }

    private suspend fun handleEmbed(
        iframeSrc: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var src = iframeSrc.trim()
        if (src.startsWith("//")) src = "https:$src"
        src = src.replace("&amp;", "&")
        if (!src.startsWith("http")) return false
        val host = runCatching { URI(src).host.orEmpty() }.getOrDefault("")

        if (src.contains("show.alfajertv.com") || src.contains("/jwplayer/")) {
            val source = queryParam(src, "source")
            if (!source.isNullOrBlank() && source.startsWith("http")) {
                val linkType = if (source.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                callback(newExtractorLink(name, "AlfajerTV", source, linkType) {
                    referer = "https://show.alfajertv.com/"
                    quality = Qualities.Unknown.value
                })
                return true
            }
        }

        if (host.contains("fajer.live")) {
            try {
                val id = src.split("/v/").last().substringBefore("/")
                val hostname = URI(src).host
                val response = parseJson<FajerLive>(
                    webFetch("https://$hostname/api/source/$id", "r=&d=$hostname") ?: ""
                )
                var emitted = false
                for (it in response.data) {
                    val file = it.file ?: continue
                    if (file.isBlank()) continue
                    emitted = true
                    callback(newExtractorLink(
                        name,
                        "FajerLive",
                        file,
                        if (it.type != "mp4") ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        referer = "$mainUrl/"
                        quality = it.label?.getIntFromText() ?: Qualities.Unknown.value
                    })
                }
                if (emitted) return true
            } catch (e: Exception) {
                Log.w(cfTag, "fajer.live embed failed: ${e.message}")
            }
        }

        if (src.contains(".mp4", ignoreCase = true) || src.contains(".m3u8", ignoreCase = true)) {
            val linkType = if (src.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(name, name, src, linkType) {
                referer = "$mainUrl/"
                quality = Qualities.Unknown.value
            })
            return true
        }

        var emitted = false
        return try {
            loadExtractor(src, "$mainUrl/", subtitleCallback) { link ->
                emitted = true
                callback(link)
            }
            emitted
        } catch (e: Exception) {
            Log.w(cfTag, "loadExtractor failed for $src: ${e.message}")
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchDoc(data) ?: return false
        val html = doc.html()
        val postId = Regex("""var\s+postId\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)
            ?: Regex("""postId\s*[:=]\s*['"]?(\d+)""").find(html)?.groupValues?.get(1)
        val postType = Regex("""var\s+postType\s*=\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1) ?: "movie"

        var found = false
        if (postId != null) {
            val servers = doc.select(".server-btn[data-server]")
                .mapNotNull { it.attr("data-server").toIntOrNull() }
                .distinct()
                .ifEmpty { listOf(1) }
            Log.d(cfTag, "loadLinks: postId=$postId postType=$postType servers=$servers")
            for (num in servers) {
                val body = "action=doo_player_ajax&post=$postId&type=$postType&nume=$num"
                val resp = webFetch("$mainUrl/wp-admin/admin-ajax.php", body) ?: continue
                val iframeSrc = Jsoup.parse(resp).selectFirst("iframe[src]")?.attr("src")?.trim()
                    ?: Regex("""src=['"](https?://[^'"]+)['"]""").find(resp)?.groupValues?.get(1)
                Log.d(cfTag, "server $num => iframe=$iframeSrc")
                if (!iframeSrc.isNullOrBlank() && handleEmbed(iframeSrc, subtitleCallback, callback)) {
                    found = true
                }
            }
        } else {
            doc.select("iframe[src]").forEach { iframe ->
                val src = iframe.absUrl("src").ifBlank { iframe.attr("src") }
                if (src.startsWith("http") && handleEmbed(src, subtitleCallback, callback)) found = true
            }
        }
        return found
    }

    data class FajerLive(
        @JsonProperty("success") var success: Boolean? = null,
        @JsonProperty("data") var data: ArrayList<Data> = arrayListOf(),
    )
    data class Data(
        @JsonProperty("file") var file: String? = null,
        @JsonProperty("label") var label: String? = null,
        @JsonProperty("type") var type: String? = null
    )
}

@file:Suppress("DEPRECATION")

package com.lagradost.cloudstream3.shoffree

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.nicehttp.requestCreator
import android.util.Log
import android.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONObject
import org.json.JSONArray
import java.net.URLEncoder
import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

import kotlin.text.Charsets
import com.lagradost.cloudstream3.utils.getQualityFromName

class ShoffreeProvider : MainAPI() {
    override var lang = "ar"
    override var mainUrl = "https://shoffree.cc"
    override var name = "Shoffree"
    override val usesWebView = true
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val STREEM_DECRYPT_KEY = "LlyopEA5QYg1xmZ4"

    private val categoryUrls = mapOf(
        "movies" to "$mainUrl/movies",
        "series" to "$mainUrl/series",
        "anime" to "$mainUrl/anime",
        "wrestling" to "$mainUrl/wrestling",
        "theater" to "$mainUrl/theater",
        "recent" to "$mainUrl/recent"
    )

    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.value?.toIntOrNull()
    }

    private fun String.cleanHtml(): String = this.replace(Regex("<[^>]*>"), "").trim()

    private fun extractSeasonNumber(label: String): Int {
        return when {
            label.contains("الأول") -> 1
            label.contains("الثاني") -> 2
            label.contains("الثالث") -> 3
            label.contains("الرابع") -> 4
            label.contains("الخامس") -> 5
            label.contains("السادس") -> 6
            label.contains("السابع") -> 7
            label.contains("الثامن") -> 8
            label.contains("التاسع") -> 9
            label.contains("العاشر") -> 10
            else -> Regex("""\d+""").find(label)?.value?.toIntOrNull() ?: 1
        }
    }

    private fun extractQualityFromUrl(url: String): Int? {
        return when {
            url.contains("1080") -> 1080
            url.contains("720") -> 720
            url.contains("480") -> 480
            url.contains("360") -> 360
            else -> null
        }
    }

    private fun extractId(url: String): String =
        Regex("""/(movie|serie|watch/[^/]+)/(\d+)/""").find(url)?.groupValues?.get(2) ?: ""

    private fun extractSlug(url: String): String =
        Regex("""/\d+/([^/?#]+)""").find(url)?.groupValues?.get(1) ?: ""

    private fun parseWatchUrl(url: String): Triple<String?, String?, String?> {
        return when {
            url.contains("/watch/movie/") -> Triple("movie", Regex("""/watch/movie/(\d+)/""").find(url)?.groupValues?.get(1), null)
            url.contains("/watch/") && url.contains("/episode/") ->
                Triple("serie",
                    Regex("""/watch/(\d+)/episode/""").find(url)?.groupValues?.get(1)
                        ?: Regex("""/serie/(\d+)/""").find(url)?.groupValues?.get(1),
                    Regex("""/episode/(\d+)/""").find(url)?.groupValues?.get(1))
            url.contains("/watch/wrestling/") -> Triple("wrestling", Regex("""/watch/wrestling/(\d+)/""").find(url)?.groupValues?.get(1), null)
            url.contains("/watch/theater/") -> Triple("theater", Regex("""/watch/theater/(\d+)/""").find(url)?.groupValues?.get(1), null)
            else -> Triple(null, null, null)
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/recent" to "المُضاف حديثاً",
        "$mainUrl/movies" to "الأفلام",
        "$mainUrl/series" to "المسلسلات",
        "$mainUrl/anime" to "أنمي وكرتون",
        "$mainUrl/wrestling" to "مصارعة حرة",
        "$mainUrl/theater" to "المسرحيات"
    )

    // The manual Cloudflare verification can take a while for a human, so give the app
    // generous limits instead of cancelling the dialog after the default timeout.
    override val getMainPageTimeoutMs: Long? = 10 * 60 * 1000
    override val searchTimeoutMs: Long? = 10 * 60 * 1000
    override val loadTimeoutMs: Long? = 10 * 60 * 1000
    override val loadLinksTimeoutMs: Long? = 10 * 60 * 1000

    // ---------- Cloudflare verification (same approach as EgyDead/Shahid4u) ----------
    // The site shows an interactive "Verify you are human" widget which a hidden WebView
    // can never click. We show a real WebView once, let the human tick the box, and then
    // reuse that same solved WebView session for every page fetch.

    private val cfTag = "ShoffreeCF"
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

    // The origin the solved WebView is actually on (mirrors redirect a lot).
    // fetch() from that page can only reach the same origin without CORS errors.
    @Volatile
    private var solvedOrigin: String? = null

    private val fetchMutex = Mutex()

    /**
     * Cookies solved in the WebView live in Android's CookieManager. We read them from
     * there instead of using CloudflareKiller, because CloudflareKiller's constructor
     * wipes the WebView cookie store on every app start.
     */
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

    /**
     * Headers that let the player's requests pass Cloudflare exactly like the solved
     * WebView: the clearance cookie plus the user agent it was issued for.
     */
    private fun streamHeaders(): Map<String, String> {
        val h = mutableMapOf<String, String>()
        lastSolvedUa?.takeIf { it.isNotBlank() }?.let { h["User-Agent"] = it }
        cfCookieHeader()?.takeIf { it.isNotBlank() }?.let { h["Cookie"] = it }
        return h
    }

    private fun isChallengeHtml(html: String): Boolean {
        return html.contains("id=\"challenge-running\"") ||
            html.contains("id=\"challenge-form\"") ||
            html.contains("id=\"cf-wrapper\"") ||
            html.contains("cf-turnstile") ||
            Regex("""<title[^>]*>\s*Just a moment""", RegexOption.IGNORE_CASE).containsMatchIn(html)
    }

    // Strip only the "; wv" and "Version/x.y" tokens from the native WebView UA so the
    // browser looks like regular Android Chrome while still matching Android's client
    // hints. A desktop UA makes Turnstile loop forever on checkbox click.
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
        // Reuse the solved WebView whenever it is alive. The cf_clearance cookie can be
        // invisible to CookieManager (bound to another mirror domain), but the WebView
        // session itself is what we fetch with, so its liveness is what matters.
        if (isSolverWebViewAlive()) return solverWebView
        manualSolveMutex.withLock {
            if (isSolverWebViewAlive()) return solverWebView
            val elapsed = System.currentTimeMillis() - lastManualSolveCancel
            if (elapsed < 120_000L) {
                Log.w(cfTag, "ensureSolverWebView: suppressed by cancel cooldown (${elapsed}ms/120000ms)")
                return null
            }
            val wv = showManualSolveDialog()
            if (wv == null) {
                lastManualSolveCancel = System.currentTimeMillis()
                Log.w(cfTag, "ensureSolverWebView: dialog returned null; starting 120s cooldown")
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
                settings.mediaPlaybackRequiresUserGesture = false
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }
            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null) {
                        val lvl = consoleMessage.messageLevel()
                        val msg = "JS[${lvl}] ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} -> ${consoleMessage.message()}"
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
                    return url == null || (!url.startsWith("http://") && !url.startsWith("https://"))
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString()
                    return u == null || (!u.startsWith("http://") && !u.startsWith("https://"))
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
                            if (origin.contains("shoffree", ignoreCase = true) || origin.contains("streem", ignoreCase = true)) {
                                solvedOrigin = origin
                                mainUrl = origin
                            }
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
                @android.webkit.JavascriptInterface
                fun post(html: String?) {
                    solverBridgeHandler?.invoke(html)
                }
            }, "ShoffreeBridge")

            val dialog = Dialog(activity)
            val layout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val titleView = TextView(activity).apply {
                text = "Shoffree - Cloudflare verification"
                textSize = 18f
                setPadding(40, 30, 40, 10)
            }
            val messageView = TextView(activity).apply {
                text = "Cloudflare is blocking the site. Please tick \"Verify you are human\" below. This is needed once; the cookies are reused afterwards."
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
                Log.d(cfTag, "dialog finishSuccess: hasCf=${hasCfClearance()} origin=$solvedOrigin")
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
                        // is not visible to CookieManager (bound to another mirror domain).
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
            // Keep the request on the solved WebView page's origin, otherwise the browser
            // blocks it with a CORS "TypeError: Failed to fetch".
            val fetchUrl = solvedOrigin?.let { origin ->
                if (url.startsWith(origin)) url
                else "$origin/" + url.substringAfter("://").substringAfter("/", "")
            } ?: url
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
                            JSONObject.quote(postBody) + "}"
                    }
                    val js = "(function(){fetch(" + JSONObject.quote(fetchUrl) + "," + options +
                        ").then(function(r){return r.text()}).then(function(t){ShoffreeBridge.post(t)}).catch(function(e){ShoffreeBridge.post('__ERR__:'+String(e))});})()"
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

    private suspend fun cfDoc(url: String): Document? {
        val html = webFetch(url) ?: return null
        return Jsoup.parse(html, url)
    }

    /** Normal fetch; falls back to the solved WebView session when Cloudflare challenges. */
    private suspend fun fetch(url: String): Document {
        val direct = runCatching { app.get(url) }.getOrNull()
        val doc = direct?.document
        if (doc != null && !isChallengeHtml(doc.html())) {
            direct.url?.let { u -> Regex("""^https?://[^/]+""").find(u)?.value?.let { mainUrl = it } }
            return doc
        }
        Log.d(cfTag, "fetch: challenge on $url (code=${direct?.code}), using WebView")
        return cfDoc(url) ?: direct?.document ?: throw ErrorLoadingException("Shoffree: failed to fetch $url")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        println("ShoffreeProvider: getMainPage page=$page request=${request.name} data=${request.data}")
        val url = when {
            page == 1 -> request.data
            else -> "${request.data}/page/$page"
        }
        println("ShoffreeProvider: Fetching URL: $url")
        try {
            val doc = fetch(url)
            val items = parseVideoGrid(doc)
            println("ShoffreeProvider: Parsed ${items.size} items from ${request.name} page $page")
            return newHomePageResponse(request.name, items)
        } catch (e: Exception) {
            println("ShoffreeProvider: ERROR in getMainPage: ${e.message}")
            return newHomePageResponse(request.name, emptyList())
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        println("ShoffreeProvider: search query=$query")
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "$mainUrl/search?query=$encodedQuery"
            println("ShoffreeProvider: Searching URL: $url")
            val doc = fetch(url)
            val results = parseSearchResults(doc)
            println("ShoffreeProvider: Search found ${results.size} results")
            return results
        } catch (e: Exception) {
            println("ShoffreeProvider: ERROR in search: ${e.message}")
            return emptyList()
        }
    }

    private fun parseJsonLd(doc: Document): List<SearchResponse> {
        println("ShoffreeProvider: Attempting JSON-LD parsing")
        val script = doc.selectFirst("script[type='application/ld+json']") ?: return emptyList()
        
        try {
            val json = JSONObject(script.data())
            val graph = json.getJSONArray("@graph")
            println("ShoffreeProvider: JSON-LD graph has ${graph.length()} objects")
            
            val items = mutableListOf<SearchResponse>()
            for (i in 0 until graph.length()) {
                val obj = graph.getJSONObject(i)
                if (obj.getString("@type") == "CollectionPage") {
                    val mainEntity = obj.optJSONObject("mainEntity") ?: continue
                    val itemList = mainEntity.optJSONArray("itemListElement") ?: continue
                    println("ShoffreeProvider: Found ItemList with ${itemList.length()} items")
                    
                    for (j in 0 until itemList.length()) {
                        val listItem = itemList.getJSONObject(j)
                        val item = listItem.optJSONObject("item") ?: continue
                        val type = item.optString("@type", "")
                        val title = item.optString("name", "")
                        val url = item.optString("url", "")
                        val poster = item.optString("image", "")
                        if (title.isBlank() || url.isBlank()) continue
                        
                        val tvType = when (type) {
                            "Movie" -> TvType.Movie
                            "TVSeries" -> TvType.TvSeries
                            "TVEpisode" -> TvType.TvSeries
                            else -> TvType.Movie
                        }
                        
                        items.add(newMovieSearchResponse(title, url, tvType) {
                            this.posterUrl = poster
                        })
                    }
                }
            }
            println("ShoffreeProvider: JSON-LD parsed ${items.size} items")
            return items
        } catch (e: Exception) {
            println("ShoffreeProvider: JSON-LD parsing failed: ${e.message}")
            return emptyList()
        }
    }

    private fun parseVideoGrid(doc: Document): List<SearchResponse> {
        println("ShoffreeProvider: Parsing video grid HTML")
        val items = mutableListOf<SearchResponse>()
        
        val cards = doc.select(".shoffree-item, .card-item, .video-card, .shoffree-row, article[aria-label='post'], .video-result")
        println("ShoffreeProvider: Found ${cards.size} cards via primary selectors")
        
        if (cards.isEmpty()) {
            val fallbackCards = doc.select("article a[href], .video-grid a[href], .video-card a[href]")
            println("ShoffreeProvider: Fallback found ${fallbackCards.size} links")
            fallbackCards.forEach { link ->
                val card = link.parent()?.parent() ?: return@forEach
                parseCard(card, items)
            }
        } else {
            cards.forEach { card -> parseCard(card, items) }
        }
        
        val jsonLdItems = parseJsonLd(doc)
        if (jsonLdItems.isNotEmpty()) {
            println("ShoffreeProvider: Adding ${jsonLdItems.size} items from JSON-LD")
            items.addAll(jsonLdItems)
        }
        
        return items.distinctBy { it.url }
    }

    private fun parseCard(card: Element, items: MutableList<SearchResponse>) {
        val link = card.selectFirst("a[href]")?.attr("href") ?: return
        if (link.contains("/news/") || link.contains("coming-soon") || link.contains("قريبا")) return
        
        val title = card.selectFirst(".video-title, .shoffree-title, h2, h3, h4, [aria-label='title']")?.text()
            ?: card.selectFirst("img")?.attr("alt") ?: ""
        
        if (title.isBlank() || title.equals("logo", true)) return
        
        val img = card.selectFirst("img")
        val poster = when {
            img != null && img.attr("data-src").isNotBlank() && !img.attr("data-src").startsWith("data:") -> img.attr("data-src")
            img != null && img.attr("src").isNotBlank() && !img.attr("src").startsWith("data:") -> img.attr("src")
            img != null && img.attr("data-src").isNotBlank() -> img.attr("data-src")
            img != null -> img.attr("src")
            else -> ""
        }
        println("ShoffreeProvider: parseCard poster=$poster title=\"${title.take(40)}\"")
        
        val channelName = card.selectFirst(".channel-name")?.text()?.lowercase() ?: ""
        val type = when {
            link.contains("/watch/wrestling/") -> "wrestling"
            link.contains("/watch/theater/") -> "theater"  
            link.contains("/serie/") -> "series"
            link.contains("/movie/") -> "movie"
            link.contains("/watch/") && link.contains("/episode/") -> "series"
            else -> "unknown"
        }

        val isAnime = (type == "series" || type == "movie" || type == "theater" || type == "wrestling") && (
            title.contains("انمي", ignoreCase = true) ||
            title.contains("أنمي", ignoreCase = true) ||
            channelName.contains("anime") ||
            channelName.contains("انمي") ||
            channelName.contains("أنمي")
        )

        val tvType = when {
            (type == "movie" || type == "theater" || type == "wrestling") && isAnime -> TvType.Anime
            type == "movie" || type == "theater" || type == "wrestling" -> TvType.Movie
            isAnime -> TvType.Anime
            else -> TvType.TvSeries
        }

        println("ShoffreeProvider: parseCard type=$type anime=$isAnime tvType=$tvType title=\"${title.take(50)}\"")
        
        items.add(newMovieSearchResponse(title, link, tvType) {
            this.posterUrl = poster
        })
    }

    private fun parseSearchResults(doc: Document): List<SearchResponse> {
        println("ShoffreeProvider: Parsing search results")
        val items = parseVideoGrid(doc)
        
        val chips = doc.select(".chips-container .chip")
        println("ShoffreeProvider: Search page has ${chips.size} category chips")
        
        return items
    }

    override suspend fun load(url: String): LoadResponse {
        println("ShoffreeProvider: load url=$url")
        try {
            val doc = fetch(url)
            
            return when {
                url.contains("/movie/") -> loadMovie(doc, url)
                url.contains("/serie/") -> loadSeries(doc, url)
                url.contains("/watch/") -> loadWatchPage(doc, url)
                else -> {
                    println("ShoffreeProvider: Unsupported URL pattern: $url")
                    throw ErrorLoadingException("Unsupported URL: $url")
                }
            }
        } catch (e: Exception) {
            println("ShoffreeProvider: ERROR in load: ${e.message}")
            throw e
        }
    }

    private suspend fun loadMovie(doc: Document, url: String): LoadResponse {
        println("ShoffreeProvider: Loading movie page")
        val title = doc.selectFirst("title")?.text()?.split(" | ")?.firstOrNull() ?: ""
        fun getPosterUrl(): String {
            val ogImage = doc.selectFirst("meta[property='og:image']")?.attr("content") ?: ""
            if (ogImage.isNotBlank() && 
                !ogImage.contains("logo", true) && 
                !ogImage.contains("favicon", true) && 
                !ogImage.contains("icon", true) &&
                !ogImage.contains("/assets/", true) &&
                !ogImage.contains("/images/", true)
            ) {
                return ogImage
            }
            val otherPoster = doc.selectFirst("img.poster, .poster img, .video-poster img")?.attr("data-src")
                ?: doc.selectFirst("img.poster, .poster img, .video-poster img")?.attr("src")
                ?: doc.selectFirst("article img[data-src], .video-card img[data-src]")?.attr("data-src")
                ?: doc.selectFirst("article img[src], .video-card img[src]")?.attr("src")
                ?: ""
            if (otherPoster.isNotBlank() && 
                !otherPoster.contains("logo", true) && 
                !otherPoster.contains("favicon", true) && 
                !otherPoster.contains("icon", true) &&
                !otherPoster.contains("/assets/", true) &&
                !otherPoster.contains("/images/", true)
            ) {
                return otherPoster
            }
            return ""
        }
        val poster = fixUrlNull(getPosterUrl()) ?: ""
        val plot = doc.selectFirst("meta[property='og:description']")?.attr("content") ?: ""
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
        
        val watchHref = doc.selectFirst("a[href*='/watch/']")?.attr("href")
        val watchUrl = if (!watchHref.isNullOrBlank()) {
            fixUrl(watchHref)
        } else {
            val id = extractId(url)
            val slug = extractSlug(url)
            if (id.isNotBlank() && slug.isNotBlank()) "$mainUrl/watch/movie/$id/$slug" else url
        }
        
        println("ShoffreeProvider: Movie: $title ($year), watchUrl: $watchUrl")
        
        return newMovieLoadResponse(title, url, TvType.Movie, watchUrl) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    private suspend fun loadSeries(doc: Document, url: String): LoadResponse {
        println("ShoffreeProvider: loadSeries for $url")
        val title = doc.selectFirst("title")?.text()?.split(" | ")?.firstOrNull() ?: ""
        val poster = fixUrlNull(doc.selectFirst("meta[property='og:image']")?.attr("content")) ?: ""
        val plot = doc.selectFirst("meta[property='og:description']")?.attr("content") ?: ""
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()

        val isAnime = title.contains("انمي", ignoreCase = true) ||
                      title.contains("أنمي", ignoreCase = true) ||
                      doc.select(".channel-name, .genre, .category, .video-info span").any {
                          it.text().contains("anime", ignoreCase = true) ||
                          it.text().contains("انيميشن", ignoreCase = true)
                      }
        val tvType = if (isAnime) TvType.Anime else TvType.TvSeries
        println("ShoffreeProvider: Type=${if (isAnime) "Anime" else "TvSeries"}")

        val allEpisodes = mutableListOf<Episode>()

        // 1. Direct page episode links (new theme)
        val directEpisodeLinks = doc.select("#episodes-area a[href*='/watch/'], #episodes_serie a[href*='/watch/'], .shoffree-item a[href*='/watch/'], a[href*='/watch/']").filter { el ->
            val href = el.attr("href")
            val text = el.text()
            (href.contains("episode-") || href.contains("/episode/") || text.contains("الحلقة")) && !text.contains("مشاهدة الآن")
        }

        if (directEpisodeLinks.isNotEmpty()) {
            directEpisodeLinks.forEach { el ->
                val epUrl = fixUrl(el.attr("href"))
                val text = el.text().trim()
                val epNum = Regex("""episode-(\d+)""").find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""/episode/(\d+)""").find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                val epName = if (epNum != null) "الحلقة $epNum" else text
                allEpisodes.add(
                    newEpisode(epUrl) {
                        this.name = epName
                        this.episode = epNum
                        this.season = 1
                    }
                )
            }
        }

        // 2. Fallback to season cards or sidebar if no direct episodes
        if (allEpisodes.isEmpty()) {
            val seasonCards = doc.select("#seasons-area .season-card-unified, #seasons-area .season-card, .seasons-area a, .seasons-list a, .season-list-item, .season-card")
            if (seasonCards.isEmpty()) {
                val firstEpLink = doc.selectFirst("a[href*='/watch/'][href*='/episode/'], a[href*='/watch/']:not([href*='/movie/']):not([href*='/wrestling/']):not([href*='/theater/'])")
                if (firstEpLink != null) {
                    val watchUrl = firstEpLink.attr("href")
                    try {
                        val watchDoc = app.get(watchUrl).document
                        val eps = extractEpisodesFromSidebar(watchDoc, title)
                        eps.forEach { it.season = 1 }
                        allEpisodes.addAll(eps)
                    } catch (e: Exception) {
                        println("ShoffreeProvider: Failed to fetch watch page sidebar: ${e.message}")
                    }
                }
            } else {
                for (card in seasonCards) {
                    val link = card.selectFirst("a[href]")?.attr("href") ?: continue
                    val label = card.selectFirst(".s-year")?.text() ?: ""
                    val seasonNum = extractSeasonNumber(label)

                    try {
                        val seasonDoc = if (link == url) doc else app.get(link).document
                        val epLink = seasonDoc.selectFirst("a[href*='/watch/'][href*='/episode/'], a[href*='/watch/']:not([href*='/movie/']):not([href*='/wrestling/']):not([href*='/theater/'])")
                        if (epLink != null) {
                            val watchDoc = app.get(epLink.attr("href")).document
                            val eps = extractEpisodesFromSidebar(watchDoc, title)
                            eps.forEach { it.season = seasonNum }
                            allEpisodes.addAll(eps)
                        }
                    } catch (e: Exception) {
                        println("ShoffreeProvider: Failed to load season $seasonNum: ${e.message}")
                    }
                }
            }
        }

        val sorted = allEpisodes.distinctBy { it.data }.sortedBy { (it.season ?: 1) * 10000 + (it.episode ?: 0) }
        println("ShoffreeProvider: \"$title\" total=${sorted.size} episodes across seasons")

        return newTvSeriesLoadResponse(title, url, tvType, sorted) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    private fun extractEpisodesFromSidebar(doc: Document, seriesTitle: String = ""): List<Episode> {
        println("ShoffreeProvider: Extracting episodes from sidebar for \"$seriesTitle\"")
        val episodes = mutableListOf<Episode>()

        // New layout: plain playlist links (no data-ep-id / data-ep attributes),
        // e.g. <a href="/watch/..." class="playlist-item" title="...">.
        doc.select("#playlist-list .playlist-item").forEach { epLink ->
            val epUrl = epLink.attr("href").ifBlank {
                println("ShoffreeProvider: Skipping sidebar item with no href")
                return@forEach
            }
            if (epUrl.contains("/season/") || epUrl.contains("/serie/")) return@forEach

            val epTitle = epLink.selectFirst("h4, .item-meta h4")?.text()?.trim()
                ?: epLink.attr("title").trim()
                ?: ""

            val epNum = epLink.attr("data-ep").toIntOrNull()
                ?: Regex("""(?:الحلقة|حلقة|episode)[-_ ]?(\d+)""", RegexOption.IGNORE_CASE)
                    .find(epTitle + " " + epUrl)?.groupValues?.get(1)?.toIntOrNull()
                ?: (episodes.size + 1)

            val epPoster = epLink.selectFirst("img")?.attr("src") ?: ""

            println("ShoffreeProvider: Episode #$epNum: \"$epTitle\" -> ${epUrl.takeLast(60)}")

            episodes.add(newEpisode(epUrl) {
                this.name = epTitle.ifBlank { "الحلقة $epNum" }
                this.episode = epNum
                this.season = 1
                this.posterUrl = epPoster
            })
        }

        println("ShoffreeProvider: Sidebar yielded ${episodes.size} episodes for \"$seriesTitle\"")
        return episodes.distinctBy { it.data }.sortedBy { it.episode ?: 0 }
    }

    private suspend fun loadWatchPage(doc: Document, url: String): LoadResponse {
        println("ShoffreeProvider: loadWatchPage for $url")
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("title")?.text()?.split(" | ")?.firstOrNull() ?: ""
        fun getPosterUrl(): String {
            val ogImage = doc.selectFirst("meta[property='og:image']")?.attr("content") ?: ""
            if (ogImage.isNotBlank() && 
                !ogImage.contains("logo", true) && 
                !ogImage.contains("favicon", true) && 
                !ogImage.contains("icon", true) &&
                !ogImage.contains("/assets/", true) &&
                !ogImage.contains("/images/", true)
            ) {
                return ogImage
            }
            
            // Try extracting from player background-image style
            val playerStyle = doc.selectFirst(".video-aspect-ratio, .fake-player, [style*=background-image]")?.attr("style") ?: ""
            val bgUrl = Regex("""url\(['"]?([^'"]+)['"]?\)""").find(playerStyle)?.groupValues?.get(1) ?: ""
            if (bgUrl.isNotBlank() && 
                !bgUrl.contains("logo", true) && 
                !bgUrl.contains("favicon", true) && 
                !bgUrl.contains("icon", true) &&
                !bgUrl.contains("/assets/", true) &&
                !bgUrl.contains("/images/", true)
            ) {
                return bgUrl
            }

            val otherPoster = doc.selectFirst("img.poster, .poster img, .video-poster img")?.attr("data-src")
                ?: doc.selectFirst("img.poster, .poster img, .video-poster img")?.attr("src")
                ?: doc.selectFirst("article img[data-src], .video-card img[data-src]")?.attr("data-src")
                ?: doc.selectFirst("article img[src], .video-card img[src]")?.attr("src")
                ?: ""
            if (otherPoster.isNotBlank() && 
                !otherPoster.contains("logo", true) && 
                !otherPoster.contains("favicon", true) && 
                !otherPoster.contains("icon", true) &&
                !otherPoster.contains("/assets/", true) &&
                !otherPoster.contains("/images/", true)
            ) {
                return otherPoster
            }
            return ""
        }
        val poster = fixUrlNull(getPosterUrl()) ?: ""
        val plot = doc.selectFirst("meta[property='og:description']")?.attr("content") ?: ""

        if (url.contains("/episode/")) {
            println("ShoffreeProvider: Episode watch page, extracting sidebar episodes")
            val episodes = extractEpisodesFromSidebar(doc, title)

            val isAnime = title.contains("انمي", ignoreCase = true) ||
                          title.contains("أنمي", ignoreCase = true)
            val tvType = if (isAnime) TvType.Anime else TvType.TvSeries
            println("ShoffreeProvider: ${episodes.size} episodes from sidebar, type=${if (isAnime) "Anime" else "TvSeries"}")

            return newTvSeriesLoadResponse(title, url, tvType, episodes) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        // Watch pages of series episodes still carry the whole episode playlist in the
        // sidebar - expose it so the user can pick a single episode instead of only
        // getting the "Play Full Series" button.
        if (url.contains("/watch/")) {
            val playlistEpisodes = extractEpisodesFromSidebar(doc, title)
            if (playlistEpisodes.size > 1) {
                val isAnime = title.contains("انمي", ignoreCase = true) || title.contains("أنمي", ignoreCase = true)
                val tvType = if (isAnime) TvType.Anime else TvType.TvSeries
                println("ShoffreeProvider: watch page with ${playlistEpisodes.size} playlist episodes, returning series")
                return newTvSeriesLoadResponse(title, url, tvType, playlistEpisodes) {
                    this.posterUrl = poster
                    this.plot = plot
                }
            }
        }

        val isMovie = url.contains("/movie/")
        val isTheater = url.contains("/theater/")
        val isWrestling = url.contains("/wrestling/")
        val tvType = if (isMovie || isTheater || isWrestling) TvType.Movie else TvType.TvSeries
        println("ShoffreeProvider: ${if (tvType == TvType.Movie) "Movie/Theater/Wrestling" else "Series"} watch page: \"$title\"")

        return newMovieLoadResponse(title, url, tvType, url) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    private fun decryptShoffreePlayer(payload: String, key: String): String {
        println("ShoffreeProvider: Decrypting payload length=${payload.length}, key=$key")
        val hexPairs = payload.chunked(2)
        val output = StringBuilder()
        for (i in hexPairs.indices) {
            val charByte = hexPairs[i].toInt(16)
            val keyChar = key[i % key.length].toInt()
            output.append((charByte xor keyChar).toChar())
        }
        return output.toString()
    }

    private suspend fun extractVideoSourcesFromPlayer(playerHtml: String): List<ExtractorLink> {
        return coroutineScope {
            val links = mutableListOf<ExtractorLink>()
            val doc = Jsoup.parse(playerHtml)
            
            println("ShoffreeProvider: Extracting video sources from player HTML (length=${playerHtml.length})")
            
            val sourceElements = doc.select("source[src], video[src], iframe[src]")
            val sourceTasks = sourceElements.map { el ->
                async {
                    val src = el.attr("src").ifBlank { el.attr("data-src") }
                    if (src.isNotBlank()) {
                        val quality = extractQualityFromUrl(src) ?: Qualities.Unknown.value
                        val link = newExtractorLink(
                            name, 
                            "Shoffree", 
                            src, 
                            if (src.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.quality = quality
                            this.referer = mainUrl
                            this.headers = streamHeaders()
                        }
                        println("ShoffreeProvider: Found video source: $src quality=$quality")
                        link
                    } else null
                }
            }
            links.addAll(sourceTasks.awaitAll().filterNotNull())
            
            val scripts = doc.select("script").map { it.data() }.joinToString(" ")
            Regex("""https?://[^"']+\.(?:m3u8|mp4)""").findAll(scripts).forEach { match ->
                val src = match.value
                val quality = extractQualityFromUrl(src) ?: Qualities.Unknown.value
                val link = newExtractorLink(
                    name, 
                    "Shoffree", 
                    src, 
                    if (src.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = quality
                    this.referer = mainUrl
                    this.headers = streamHeaders()
                }
                println("ShoffreeProvider: Found video source in script: $src quality=$quality")
                links.add(link)
            }
            
            doc.select("[data-src], [data-url], [data-video]").forEach { el ->
                val src = el.attr("data-src").ifBlank { el.attr("data-url") }.ifBlank { el.attr("data-video") }
                if (src.isNotBlank() && (src.contains("http") || src.startsWith("//"))) {
                    val fullSrc = if (src.startsWith("//")) "https:$src" else src
                    val quality = extractQualityFromUrl(fullSrc) ?: Qualities.Unknown.value
                    val link = newExtractorLink(
                        name, 
                        "Shoffree", 
                        fullSrc, 
                        if (fullSrc.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.quality = quality
                        this.referer = mainUrl
                        this.headers = streamHeaders()
                    }
                    println("ShoffreeProvider: Found video source in data attr: $fullSrc quality=$quality")
                    links.add(link)
                }
            }
            
            return@coroutineScope links.distinctBy { it.url }.sortedByDescending { it.quality }
        }
    }

    private suspend fun loadLinksViaWebView(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        println("ShoffreeProvider: WebView fallback for $url")
        try {
            val resolver = WebViewResolver(Regex("shoffree\\.sbs|streem\\.watch"))
            val request = requestCreator("GET", url, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
                "Referer" to mainUrl
            ))
            
            // Resolve Cloudflare challenge via WebView
            resolver.resolveUsingWebView(request)
            
            // After WebView finishes, make fresh request with solved cookies
            val cfRes = app.get(url, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
                "Referer" to mainUrl
            ))
            val doc = cfRes.document
            
            println("ShoffreeProvider: WebViewResolver secondary request status=${cfRes.code} for $url")
            
            if (cfRes.isSuccessful) {
                val sources = extractVideoSourcesFromPlayer(doc.html())
                if (sources.isNotEmpty()) {
                    sources.forEach { callback(it) }
                    println("ShoffreeProvider: WebView found ${sources.size} sources")
                    return true
                }
            }
            println("ShoffreeProvider: WebView returned no sources")
            return false
        } catch (e: Exception) {
            println("ShoffreeProvider: WebView fallback failed: ${e.message}")
            return false
        }
    }

    @Suppress("DEPRECATION")
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        println("ShoffreeProvider: loadLinks data=$data")
        
        val streamUrl = when {
            data.contains("/watch/") -> data
            data.contains("/movie/") -> data.replace("/movie/", "/watch/")
            data.contains("/serie/") -> data
            else -> data
        }
        
        println("ShoffreeProvider: Resolved stream URL: $streamUrl")
        
        try {
            // Fetch through the verified WebView session when possible (Cloudflare blocks plain requests)
            val watchHtml = webFetch(streamUrl)
                ?: app.get(streamUrl, headers = mapOf("Referer" to mainUrl)).text
            val watchDoc = Jsoup.parse(watchHtml, streamUrl)

            // 1. Look for button or input with key_token
            val keyToken = watchDoc.selectFirst("button[name='key_token'], input[name='key_token']")?.attr("value")
                ?: Regex("""name=["']key_token["']\s+value=["']([^"']+)["']""").find(watchHtml)?.groupValues?.get(1)
                ?: Regex("""value=["']([^"']+)["']\s+name=["']key_token["']""").find(watchHtml)?.groupValues?.get(1)
                ?: extractId(streamUrl).ifBlank { null }

            var streemUrl: String? = null
            if (keyToken != null) {
                println("ShoffreeProvider: Found keyToken=$keyToken, submitting POST")
                try {
                    val postText = webFetch(streamUrl, "key_token=" + URLEncoder.encode(keyToken, "UTF-8"))
                        ?: app.post(
                            streamUrl,
                            data = mapOf("key_token" to keyToken),
                            headers = mapOf(
                                "Referer" to streamUrl,
                                "X-Requested-With" to "XMLHttpRequest"
                            )
                        ).text
                    val iframeMatch = Regex("""(?:src=[\"']|src=\\?[\"'])(https?://[^\"'\\\\]*streem/watch/[^\"'\\\\]*)""").find(postText)
                    if (iframeMatch != null) {
                        streemUrl = iframeMatch.groupValues[1].replace("\\/", "/")
                        println("ShoffreeProvider: Extracted streemUrl from POST: $streemUrl")
                    }
                } catch (e: Exception) {
                    println("ShoffreeProvider: POST key_token failed: ${e.message}")
                }
            }

            if (streemUrl == null) {
                val (contentType, contentId, episodeId) = parseWatchUrl(streamUrl)
                streemUrl = when (contentType) {
                    "movie" -> "$mainUrl/streem/watch/movie/$contentId"
                    "serie" -> if (episodeId != null) "$mainUrl/streem/watch/serie/$contentId/$episodeId" else null
                    "wrestling" -> "$mainUrl/streem/watch/wrestling/$contentId"
                    else -> null
                }
            }

            if (streemUrl != null) {
                val success = tryDirectDecryption(streemUrl, streamUrl, subtitleCallback, callback)
                if (success) {
                    println("ShoffreeProvider: Direct decryption succeeded for $streemUrl")
                    return true
                }
            }
        } catch (e: Exception) {
            println("ShoffreeProvider: Error in primary streem flow: ${e.message}")
        }
        
        println("ShoffreeProvider: Loading watch page for iframe extraction")
        try {
            val watchDoc = Jsoup.parse(webFetch(streamUrl) ?: app.get(streamUrl).text, streamUrl)
            val iframeSrc = watchDoc.selectFirst("iframe[src]")?.attr("src") 
                ?: watchDoc.selectFirst("meta[property='og:video:url']")?.attr("content")
                ?: watchDoc.selectFirst("meta[itemprop='embedUrl']")?.attr("content")
            
            if (iframeSrc != null) {
                val fullIframeUrl = if (iframeSrc.startsWith("//")) "https:$iframeSrc" else iframeSrc
                if (fullIframeUrl.contains(mainUrl.removePrefix("https://").removePrefix("http://"))) {
                    println("ShoffreeProvider: Skipping internal iframe URL (same domain): $fullIframeUrl")
                } else {
                    println("ShoffreeProvider: Found iframe: $fullIframeUrl")
                    loadExtractor(fullIframeUrl, subtitleCallback, callback)
                    return true
                }
            }
            
            val directSources = extractVideoSourcesFromPlayer(watchDoc.html())
            if (directSources.isNotEmpty()) {
                directSources.forEach { callback(it) }
                println("ShoffreeProvider: Found ${directSources.size} direct sources in watch page")
                return true
            }
        } catch (e: Exception) {
            println("ShoffreeProvider: Watch page load failed: ${e.message}")
        }
        
        println("ShoffreeProvider: All strategies failed, trying WebView fallback")
        return loadLinksViaWebView(streamUrl, callback)
    }

    private suspend fun tryDirectDecryption(streemUrl: String, watchUrl: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            println("ShoffreeProvider: Trying direct decryption for $streemUrl")
            // The streem endpoint lives on the same Cloudflare-protected domain, so fetch
            // it through the verified WebView session first.
            val responseText = (webFetch(streemUrl)
                ?: app.get(streemUrl, headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
                    "Referer" to mainUrl
                )).text)
            println("ShoffreeProvider: GET streem length=${responseText.length}")

            if (responseText.isBlank()) {
                println("ShoffreeProvider: EMPTY response from streem endpoint")
                return false
            }

            println("ShoffreeProvider: Response preview: ${responseText.take(300)}")

            val decodedHtml = decryptResponse(responseText)
            if (decodedHtml == null) {
                println("ShoffreeProvider: decryptResponse returned null — check encryption pattern match")
                return false
            }

            if (decodedHtml.isBlank()) {
                println("ShoffreeProvider: Decrypted HTML is blank despite decryption succeeding")
                return false
            }

            println("ShoffreeProvider: Decrypted HTML length: ${decodedHtml.length}")
            println("ShoffreeProvider: Decrypted preview: ${decodedHtml.take(300)}")

            val directSuccess = extractFromDecryptedHtml(decodedHtml, streemUrl, subtitleCallback, callback)
            if (directSuccess) {
                println("ShoffreeProvider: Direct extraction succeeded for $streemUrl")
                return true
            }
            
            println("ShoffreeProvider: Direct extraction failed, trying AJAX API via /sources/ endpoint")
            val apiSuccess = fetchSourcesViaApi(decodedHtml, streemUrl, subtitleCallback, callback)
            if (apiSuccess) {
                println("ShoffreeProvider: AJAX API succeeded for $streemUrl")
                return true
            }
            
            println("ShoffreeProvider: All direct strategies failed for $streemUrl")
            return false
        } catch (e: Exception) {
            println("ShoffreeProvider: Direct decryption failed: ${e.message}")
            e.printStackTrace()
            return false
        }
    }

    private fun decryptResponse(response: String): String? {
        val payloadMatch = Regex("""\("([^"]+)",\s*"([0-9a-fA-F]+)"\)""").find(response)
        if (payloadMatch != null) {
            val key = payloadMatch.groupValues[1]
            val payload = payloadMatch.groupValues[2]
            println("ShoffreeProvider: Primary pattern — key=$key payload_len=${payload.length}")
            val decryptedHex = decryptShoffreePlayer(payload, key)
            val decodedBytes = Base64.decode(decryptedHex, Base64.DEFAULT)
            return String(decodedBytes, Charsets.UTF_8)
        }

        val altMatch = Regex("""_decrypt\(_payload,\s*_key\)""").find(response)
        if (altMatch != null) {
            val payloadMatch2 = Regex("""_payload\s*=\s*"([^"]+)""").find(response)
            if (payloadMatch2 != null) {
                val payload = payloadMatch2.groupValues[1]
                val decryptedHex = decryptShoffreePlayer(payload, STREEM_DECRYPT_KEY)
                val decodedBytes = Base64.decode(decryptedHex, Base64.DEFAULT)
                return String(decodedBytes, Charsets.UTF_8)
            }
        }

        return null
    }

    private suspend fun extractFromDecryptedHtml(html: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val directSources = extractVideoSourcesFromPlayer(html)
        if (directSources.isNotEmpty()) {
            directSources.forEach { callback(it) }
            return true
        }
        return followEmbedIframes(html, referer, subtitleCallback, callback)
    }

    private suspend fun fetchSourcesViaApi(decodedHtml: String, streemUrl: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            val keyMatch = Regex("""\bKEY\s*=\s*'([^']+)'""").find(decodedHtml)
                ?: Regex("""\bKEY\s*=\s*"([^"]+)"""").find(decodedHtml)
            if (keyMatch == null) {
                println("ShoffreeProvider: No KEY found in decrypted HTML for AJAX API")
                return false
            }
            val key = keyMatch.groupValues[1]
            println("ShoffreeProvider: Extracted KEY=$key for AJAX API")

            val apiUrl = streemUrl.replace("/watch/", "/sources/")
            println("ShoffreeProvider: POST to sources API: $apiUrl")
            var found = false

            for (serverNum in 1..3) {
                try {
                    val postBody = "key=" + URLEncoder.encode(key, "UTF-8") + "&server=" + serverNum
                    val jsonText = (webFetch(apiUrl, postBody)
                        ?: app.post(
                            apiUrl,
                            data = mapOf("key" to key, "server" to serverNum.toString()),
                            headers = mapOf(
                                "Referer" to streemUrl,
                                "X-Requested-With" to "XMLHttpRequest",
                                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                            )
                        ).text)
                    println("ShoffreeProvider: Sources API server $serverNum len=${jsonText.length}")

                    if (jsonText.isBlank()) continue

                    val json = JSONObject(jsonText)
                    val sources = json.optJSONArray("sources")
                    if (sources != null && sources.length() > 0) {
                        println("ShoffreeProvider: Server $serverNum found ${sources.length()} sources")
                        for (i in 0 until sources.length()) {
                            val source = sources.getJSONObject(i)
                            val file = source.optString("file", "")
                            if (file.isBlank()) continue

                            val label = source.optString("label", "")
                            val quality = when {
                                label.contains("1080") || label.contains("FHD") -> 1080
                                label.contains("720") || label.contains("HD") -> 720
                                label.contains("480") || label.contains("SD") -> 480
                                label.contains("360") -> 360
                                label.contains("240") || label.contains("Mobile") -> 240
                                label.contains("144") -> 144
                                else -> extractQualityFromUrl(file) ?: Qualities.Unknown.value
                            }

                            val isHls = file.contains(".m3u8", true) || file.contains("/m3u8/", true) ||
                                label.contains("HLS", true)
                            val link = newExtractorLink(
                                name, 
                                if (label.isNotBlank()) "Shoffree $label" else "Shoffree Server $serverNum", 
                                file, 
                                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                this.quality = quality
                                this.referer = mainUrl
                                this.headers = streamHeaders()
                            }
                            callback(link)
                            found = true
                        }
                    }

                    val moreServer = json.optJSONArray("more_server")
                    if (moreServer != null && moreServer.length() > 0) {
                        for (i in 0 until moreServer.length()) {
                            val server = moreServer.getJSONObject(i)
                            val url = server.optString("url", "")
                            if (url.isNotBlank()) {
                                val success = handleEmbedUrl(url, streemUrl, subtitleCallback, callback)
                                if (success) found = true
                            }
                        }
                    }
                } catch (e: Exception) {
                    println("ShoffreeProvider: Error fetching server $serverNum: ${e.message}")
                }
            }
            return found
        } catch (e: Exception) {
            println("ShoffreeProvider: fetchSourcesViaApi failed: ${e.message}")
            return false
        }
    }

    private suspend fun followEmbedIframes(html: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = Jsoup.parse(html)
        val iframes = doc.select("iframe[src]")
        println("ShoffreeProvider: Found ${iframes.size} iframes in decrypted HTML")
        
        var found = false
        for (iframe in iframes) {
            val src = iframe.attr("src")
            if (src.isBlank()) continue
            val fullSrc = if (src.startsWith("//")) "https:$src" else if (src.startsWith("/")) "$mainUrl$src" else src
            println("ShoffreeProvider: Following iframe: $fullSrc")
            
            val success = handleEmbedUrl(fullSrc, referer, subtitleCallback, callback)
            if (success) found = true
        }
        
        return found
    }

    private suspend fun handleEmbedUrl(url: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            println("ShoffreeProvider: Handling embed URL: $url")
            val isInternal = url.contains(mainUrl.removePrefix("https://").removePrefix("http://")) || url.startsWith("/")
            if (!isInternal) {
                println("ShoffreeProvider: External iframe $url, delegating to loadExtractor")
                loadExtractor(url, subtitleCallback, callback)
                return true
            }

            val responseText = app.get(url, headers = mapOf("Referer" to referer)).text
            
            val decoded = decryptResponse(responseText)
            if (decoded != null) {
                println("ShoffreeProvider: Nested decryption succeeded for $url")
                return extractFromDecryptedHtml(decoded, url, subtitleCallback, callback)
            }
            
            val sources = extractVideoSourcesFromPlayer(responseText)
            if (sources.isNotEmpty()) {
                sources.forEach { callback(it) }
                println("ShoffreeProvider: Found ${sources.size} sources from embed $url")
                return true
            }
            
            val embedDoc = Jsoup.parse(responseText)
            val nestedIframe = embedDoc.selectFirst("iframe[src]")
            if (nestedIframe != null) {
                val nestedSrc = nestedIframe.attr("src")
                val fullNestedSrc = if (nestedSrc.startsWith("//")) "https:$nestedSrc" else nestedSrc
                println("ShoffreeProvider: Following nested iframe: $fullNestedSrc")
                return handleEmbedUrl(fullNestedSrc, url, subtitleCallback, callback)
            }
            
            println("ShoffreeProvider: No sources found in embed $url")
            return false
        } catch (e: Exception) {
            println("ShoffreeProvider: Embed URL $url failed: ${e.message}")
            return false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractM3u8ViaWebView(
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean = kotlinx.coroutines.withTimeoutOrNull(20000) {
        val webView = suspendCancellableCoroutine<WebView?> { continuation ->
            Handler(Looper.getMainLooper()).post {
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
                            } catch (e: Throwable) {}
                            return null
                        }
                        try {
                            val field = clazz.getDeclaredField("context").apply { isAccessible = true }
                            val ctx = dereference(field.get(null))
                            if (ctx != null) return ctx
                        } catch (e: Throwable) {}
                        try {
                            val method = clazz.getDeclaredMethod("getContext").apply { isAccessible = true }
                            val ctx = dereference(method.invoke(null))
                            if (ctx != null) return ctx
                        } catch (e: Throwable) {}
                        try {
                            val companionField = clazz.getDeclaredField("Companion").apply { isAccessible = true }
                            val companion = companionField.get(null)
                            if (companion != null) {
                                try {
                                    val field = companion.javaClass.getDeclaredField("context").apply { isAccessible = true }
                                    val ctx = dereference(field.get(companion))
                                    if (ctx != null) return ctx
                                } catch (e: Throwable) {}
                                try {
                                    val method = companion.javaClass.getDeclaredMethod("getContext").apply { isAccessible = true }
                                    val ctx = dereference(method.invoke(companion))
                                    if (ctx != null) return ctx
                                } catch (e: Throwable) {}
                            }
                        } catch (e: Throwable) {}
                    } catch (e: Throwable) {}
                    return null
                }
                
                val context = getContextFromClass("com.lagradost.cloudstream3.CloudStreamApp")
                    ?: getContextFromClass("com.lagradost.cloudstream3.AcraApplication")
                
                if (context == null) {
                    println("ShoffreeProvider: WebView context not found.")
                    continuation.resume(null)
                    return@post
                }
                
                println("ShoffreeProvider: WebView initialized. Preparing to load URL: $url with referer $referer")
                val wv = WebView(context)
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    loadsImagesAutomatically = true
                    allowFileAccess = true
                    allowContentAccess = true
                    userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                }

                val probe = ShoffreeProbe { mediaUrl ->
                    println("ShoffreeProvider: Probe resolved media => $mediaUrl")
                    val quality = extractQualityFromUrl(mediaUrl) ?: Qualities.Unknown.value
                    GlobalScope.launch(Dispatchers.IO) {
                        val link = newExtractorLink(
                            name, 
                            "Shoffree", 
                            mediaUrl, 
                            if (mediaUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.quality = quality
                            this.referer = referer
                        }
                        callback(link)
                        if (continuation.isActive) {
                            println("ShoffreeProvider: WebView media found. Resuming coroutine.")
                            continuation.resume(wv)
                        }
                    }
                }
                wv.addJavascriptInterface(probe, "ShoffreeProbe")

                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        if (consoleMessage != null) {
                            println("ShoffreeProvider: WebView Console [${consoleMessage.messageLevel()}]: ${consoleMessage.message()} at ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()}")
                        }
                        return super.onConsoleMessage(consoleMessage)
                    }
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        println("ShoffreeProvider: WebView started loading: $url")
                        super.onPageStarted(view, url, favicon)
                        view?.evaluateJavascript(buildJwHookScript(), null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        println("ShoffreeProvider: WebView finished loading: $url")
                        super.onPageFinished(view, url)
                        view?.evaluateJavascript(buildJwHookScript(), null)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onReceivedError(
                        view: WebView?,
                        errorCode: Int,
                        description: String?,
                        failingUrl: String?
                    ) {
                        println("ShoffreeProvider: WebView error code $errorCode: $description (failing URL: $failingUrl)")
                        super.onReceivedError(view, errorCode, description, failingUrl)
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        val reqUrl = request?.url?.toString()
                        val statusCode = errorResponse?.statusCode
                        println("ShoffreeProvider: WebView HTTP error $statusCode for URL: $reqUrl")
                        super.onReceivedHttpError(view, request, errorResponse)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val requestUrl = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
                        val urlLower = requestUrl.lowercase()
                        
                        if (urlLower.contains(".m3u8") || urlLower.contains(".mp4")) {
                            if (!urlLower.contains(".gif") && !urlLower.contains(".png") && !urlLower.contains(".jpg")) {
                                println("ShoffreeProvider: WebView intercepted media: $requestUrl")
                                probe.post(requestUrl)
                            } else {
                                val muParam = request.url.getQueryParameter("mu")
                                if (muParam != null && (muParam.contains(".m3u8", true) || muParam.contains(".mp4", true))) {
                                    println("ShoffreeProvider: WebView intercepted mu media: $muParam")
                                    probe.post(muParam)
                                }
                            }
                        }
                        
                        val blockList = listOf("doubleclick.net", "googlesyndication.com", "adservice.google", "google-analytics.com")
                        if (blockList.any { requestUrl.contains(it) }) {
                            return WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                        }
                        
                        return super.shouldInterceptRequest(view, request)
                    }
                }
                
                wv.loadUrl(url, mapOf("Referer" to referer))
            }
        }
        
        if (webView != null) {
            println("ShoffreeProvider: WebView extraction succeeded, cleaning up WebView.")
            Handler(Looper.getMainLooper()).post {
                runCatching { webView.stopLoading() }
                runCatching { webView.destroy() }
            }
            return@withTimeoutOrNull true
        } else {
            println("ShoffreeProvider: WebView extraction failed or timed out after 20 seconds.")
        }
        return@withTimeoutOrNull false
    } ?: false

    class ShoffreeProbe(private val onUrl: (String) -> Unit) {
        @android.webkit.JavascriptInterface
        fun post(url: String) {
            println("ShoffreeProvider: JS Probe intercepted URL: $url")
            onUrl(url)
        }
    }

    private fun buildJwHookScript(): String {
        return """
            (function() {
                if (window.__shofHooked) return;
                window.__shofHooked = true;
                
                function tryPostMedia(url) {
                    try {
                        if (!url) return;
                        if (url.indexOf('.gif') !== -1 || url.indexOf('.png') !== -1 || url.indexOf('.jpg') !== -1) {
                            var muMatch = url.match(/[?&]mu=([^&]+)/);
                            if (muMatch && muMatch[1]) {
                                var decoded = decodeURIComponent(muMatch[1]);
                                if (decoded.indexOf('.m3u8') !== -1 || decoded.indexOf('.mp4') !== -1) {
                                    window.ShoffreeProbe.post(decoded);
                                }
                            }
                            return;
                        }
                        if (url.indexOf('.m3u8') !== -1 || url.indexOf('.mp4') !== -1) {
                            window.ShoffreeProbe.post(url);
                        }
                    } catch(e) {}
                }

                // JWPlayer Hook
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
                                            tryPostMedia(src);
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

                // XMLHttpRequest Hook
                var XO = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                    try {
                        var urlStr = typeof url === 'string' ? url : (url ? url.toString() : '');
                        tryPostMedia(urlStr);
                    } catch(e) {}
                    return XO.apply(this, arguments);
                };

                // Fetch Hook
                var origFetch = window.fetch;
                if (origFetch) {
                    window.fetch = function(resource, init) {
                        try {
                            var url = typeof resource === 'string' ? resource : (resource ? resource.url : '');
                            tryPostMedia(url);
                        } catch(e) {}
                        return origFetch.apply(this, arguments);
                    };
                }
            })();
        """.trimIndent()
    }
}
package com.lagradost.cloudstream3.shahid4u

import com.lagradost.cloudstream3.SubtitleFile

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.amap
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Document
import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class Shahid4uProvider : MainAPI() {
    override var lang = "ar"
    override var mainUrl = "https://shahhiiid4u.online"
    override var name = "Shahid4u"
    override val usesWebView = true
    override val hasMainPage = true

    // The manual Cloudflare verification can take a while for a human, so give the app
    // generous limits instead of cancelling the dialog after the default timeout.
    override val getMainPageTimeoutMs: Long? = 10 * 60 * 1000
    override val searchTimeoutMs: Long? = 10 * 60 * 1000
    override val loadTimeoutMs: Long? = 10 * 60 * 1000
    override val loadLinksTimeoutMs: Long? = 10 * 60 * 1000

    private fun updateMainUrl(url: String) {
        val domain = Regex("""^(?:https?:\/\/)?(?:[^@\n]+@)?(?:www\.)?([^:\/\n\?\=]+)""").find(url)?.groupValues?.get(1)
        if (domain != null && !mainUrl.contains(domain)) {
            mainUrl = if (url.startsWith("https")) "https://$domain" else "http://$domain"
        }
    }

    // ---------- Cloudflare verification (same approach as EgyDead) ----------
    // The site shows an interactive "Verify you are human" widget which a hidden WebView
    // can never click. We show a real WebView once, let the human tick the box, and then
    // reuse that same solved WebView session for every page fetch.

    private val cfTag = "Shahid4uCF"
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

    // The origin the solved WebView is actually on (mirrors redirect a lot: .online -> .rest -> .cam).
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
                    val block = url == null || (!url.startsWith("http://") && !url.startsWith("https://"))
                    return block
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
                            if (origin.contains("shahid", ignoreCase = true)) {
                                solvedOrigin = origin
                                updateMainUrl(origin)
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
            }, "Shahid4uBridge")

            val dialog = Dialog(activity)
            val layout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val titleView = TextView(activity).apply {
                text = "Shahid4u - Cloudflare verification"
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
                        // is not visible to CookieManager (it can be bound to another mirror
                        // domain). We fetch through this WebView, so its session is enough.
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
            // fetch() runs in the solved WebView's page context: keep the request on the
            // same origin as that page, otherwise the browser blocks it with a CORS
            // "TypeError: Failed to fetch".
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
                            org.json.JSONObject.quote(postBody) + "}"
                    }
                    val js = "(function(){fetch(" + org.json.JSONObject.quote(fetchUrl) + "," + options +
                        ").then(function(r){return r.text()}).then(function(t){Shahid4uBridge.post(t)}).catch(function(e){Shahid4uBridge.post('__ERR__:'+String(e))});})()"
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
    private suspend fun fetchDoc(url: String): Document? {
        val direct = runCatching { app.get(url) }.getOrNull()
        val doc = direct?.document
        if (doc != null && !isChallengeHtml(doc.html())) {
            direct.url?.let { updateMainUrl(it) }
            return doc
        }
        Log.d(cfTag, "fetchDoc: challenge on $url (code=${direct?.code}), using WebView")
        return cfDoc(url)
    }

    override val supportedTypes =
        setOf(TvType.TvSeries, TvType.Movie, TvType.Anime, TvType.AsianDrama)
	
	private fun String.getDomainFromUrl(): String? {
        return Regex("""^(?:https?:\/\/)?(?:[^@\n]+@)?(?:www\.)?([^:\/\n\?\=]+)""").find(this)?.groupValues?.firstOrNull()
    }
    
    private fun String.getImageURL(): String? {
        return this.replace(".*url\\s*\\([\"']?|[\"']?\\);?".toRegex(), "")
    }

    private fun Element.extractPoster(): String? {
        return this.selectFirst(".postImgBg")?.attr("style")?.getImageURL()
            ?: this.selectFirst("img")?.let { img ->
                img.attr("data-src").ifEmpty { img.attr("data-image") }.ifEmpty { img.attr("src") }
            }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val urlElement = selectFirst("a[href*='watch.php'], h3 a, a.fullClick, a.ellipsis, .caption h3 a") ?: return null
        val posterUrl = extractPoster()
        val quality = select("span.quality").text().replace("1080p |-".toRegex(), "")
        val type = if (select(".category").text().contains("افلام") || urlElement.attr("title").contains("فيلم")) TvType.Movie else TvType.TvSeries
        
        return newMovieSearchResponse(
            urlElement.attr("title").ifEmpty { urlElement.text() }
                .replace("برنامج|فيلم|مترجم|اون لاين|مسلسل|مشاهدة|انمي|أنمي".toRegex(), ""),
            urlElement.attr("href") ?: return null,
            type,
        ) {
            this.posterUrl = posterUrl
            this.quality = getQualityFromString(quality)
        }
    }

    override val mainPage = mainPageOf(
            "$mainUrl/home1" to "جديد الموقع",
            "$mainUrl/movies.php?&page=" to " أحدث الأفلام",
            "$mainUrl/all-series.php?&page=" to " أحدث المسلسلات",
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (request.data.endsWith("page=")) request.data + page else request.data
        val doc = fetchDoc(pageUrl) ?: return newHomePageResponse(request.name, emptyList())
        val list = doc.select("li.col-xs-6, div.content-box, li.col-md-3, .pm-video-thumb")
            .mapNotNull { element ->
                element.toSearchResponse()
            }.distinctBy { it.url }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val finalResult = arrayListOf<SearchResponse>()
        for (url in listOf(
            "$mainUrl/?s=$query&category=&type=movie",
            "$mainUrl/?s=$query&type=series"
        )) {
            val doc = fetchDoc(url) ?: continue
			for (it in doc.select("li.col-xs-6, div.content-box")) {
                finalResult.add(it.toSearchResponse() ?: continue)
            }
        }
        return finalResult
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetchDoc(url) ?: throw ErrorLoadingException("Shahid4u: failed to load $url")
        val isMovie = doc.selectFirst("ul.breadcrumbNav")?.text()?.contains("افلام") == true
            || doc.select("dl.dl-horizontal dd a").any { it.text().contains("افلام") }

        val posterUrl = doc.selectFirst(".video-bibplayer-poster")?.attr("style")?.getImageURL()
            ?: doc.selectFirst(".poster-image")?.attr("style")?.getImageURL()
            ?: doc.selectFirst(".poster img")?.attr("src")

        val title = doc.select("h1.post-title, h1").text().trim()
        
        val year = Regex("(\\d{4})").find(title)?.value?.toIntOrNull()
            ?: doc.select("ul.half-tags:contains(السنة) li:nth-child(2)").text().toIntOrNull()

        val cleanTitle = title.replace("الموسم الأول|برنامج|فيلم|مترجم|اون لاين|مسلسل|مشاهدة|انمي|أنمي|$year".toRegex(), "").trim()

        val tags = doc.select("dl.dl-horizontal dd a").map { it.text() }
        
        val recommendations = doc.select("div.MediaGrid").first()?.select("div.content-box")?.mapNotNull { it.toSearchResponse() }
        
        val synopsis = doc.select("div.description p, div[itemprop='description'], div.post-story p").text().trim()

        return if (isMovie) {
            newMovieLoadResponse(cleanTitle, url, TvType.Movie, url) {
                this.posterUrl = posterUrl
                this.year = year
                this.plot = synopsis
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            val episodes = ArrayList<Episode>()
            val seasonTabs = doc.select(".Tab .tablinks")
            if (seasonTabs.isNotEmpty()) {
                  seasonTabs.amap { tab ->
                      val seasonName = tab.text()
                      val seasonNum = seasonName.filter { it.isDigit() }.toIntOrNull() ?: 1
                      val tabId = tab.attr("onclick").substringAfter("'").substringBefore("'")
                      
                      doc.select("#$tabId a").forEach { epLink ->
                          val href = epLink.attr("href")
                          if (href.isNotBlank()) {
                              episodes.add(newEpisode(href) {
                                  this.name = epLink.attr("title").ifEmpty { epLink.text() }
                                  this.season = seasonNum
                                  this.episode = this.name?.filter { it.isDigit() }?.toIntOrNull()
                              })
                          }
                      }
                  }
            } else {
                val allEpisodesLink = doc.select("div.btns:contains(جميع الحلقات) a").attr("href")
                if (allEpisodesLink.isNotEmpty()) {
                    fetchDoc(allEpisodesLink)?.select("div.row > div, .content-box")?.forEachIndexed { index, element ->
                       val epUrl = element.select("a.fullClick").attr("href")
                       if(epUrl.isNotBlank()) {
                           episodes.add(newEpisode(epUrl) {
                               this.name = element.select("a.fullClick").attr("title")
                               this.episode = index + 1
                           })
                       }
                    }
                } else {
                    val seasonElements = doc.select("div.MediaGrid")
                     val seasonGrid = if (seasonElements.size > 1) seasonElements[1] else seasonElements.firstOrNull()
                     
                     seasonGrid?.select("div.content-box")?.forEach { seasonBox ->
                         val seasonNum = seasonBox.select("div.number em").text().toIntOrNull() ?: 1
                         val seasonUrl = seasonBox.select("a.fullClick").attr("href")
                         
                         if (seasonUrl.isNotBlank()) {
                            fetchDoc(seasonUrl)?.select(".episode-block, .content-box")?.forEach { ep ->
                                val epLink = ep.select("a").attr("href")
                                 if(epLink.isNotBlank()) {
                                     episodes.add(newEpisode(epLink) {
                                         this.name = ep.select("div.title").text()
                                         this.season = seasonNum
                                         this.episode = ep.select("div.number em").text().toIntOrNull()
                                         this.posterUrl = ep.select("div.poster img").attr("data-image")
                                     })
                                 }
                            }
                         }
                     }
                }
            }
            newTvSeriesLoadResponse(cleanTitle, url, TvType.TvSeries, episodes.distinctBy { it.data }.sortedBy { it.episode }) {
                this.posterUrl = posterUrl
                this.year = year
                this.plot = synopsis
                this.tags = tags
                this.recommendations = recommendations
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val allUrls = mutableSetOf<String>()
        val allEmbeds = mutableSetOf<String>()

        val doc = fetchDoc(data) ?: return false

        // 1. Collect from current page
        collectLinks(doc, allUrls, allEmbeds)

        // 2. Discover sub-pages
        val subPages = mutableListOf<String>()
        if (data.contains("watch.php")) {
            subPages.add(data.replace("watch.php", "play.php"))
        }
        doc.select("a[href*='play.php']").attr("href").takeIf { it.isNotBlank() }?.let { subPages.add(fixUrl(it)) }
        doc.select("a.btnDowns[href*='downloads.php']").attr("href").takeIf { it.isNotBlank() }?.let { subPages.add(fixUrl(it)) }
        doc.select("a.xtgo, a:contains(سيرفرات المشاهدة), a:contains(مشاهدة)").attr("href").takeIf { it.isNotBlank() && !it.contains("topvideos.php") }?.let { 
            val fUrl = fixUrl(it)
            if (!subPages.contains(fUrl)) subPages.add(fUrl) 
        }

        // 3. Fetch sub-pages in parallel
        subPages.amap { url ->
            val subDoc = fetchDoc(url)
            if (subDoc != null) collectLinks(subDoc, allUrls, allEmbeds)
        }

        // 4. Resolve embeds
        allEmbeds.forEach { embed ->
            Regex("src=['\"](.*?)['\"]").find(embed)?.groupValues?.get(1)?.let { allUrls.add(it) }
        }

        // 5. Filter and load extractors in parallel
        val blockedDomains = listOf(
            "google.com", "mediafire.com", "mega.nz", "uptobox.com", "4shared.com", 
            "facebook.com", "ads", "userscloud.com", "nitroflare.com", "rapidgator.net", 
            "uploaded.net", "turbobit.net", "uploadgi.com"
        )
        
        allUrls.filter { url ->
            url.startsWith("http") && !url.contains("javascript") && blockedDomains.none { url.contains(it) }
        }.distinct().amap { url ->
            loadExtractor(url, data, subtitleCallback, callback)
        }

        return true
    }

    private fun collectLinks(doc: Element, urls: MutableSet<String>, embeds: MutableSet<String>) {
        // Broad selector to catch various server list formats
        doc.select("ul.list_servers li, ul.list_embedded li, ul.downloadlist li, .download-sec a, .btnDowns, li[id^='server_'], a[data-embed], a[data-url], a[data-link]").forEach { el ->
            val a = if (el.tagName() == "a") el else el.selectFirst("a")
            val embedData = el.attr("data-embed").ifBlank { a?.attr("data-embed") ?: "" }
            val dataUrl = el.attr("data-url").ifBlank { a?.attr("data-url") ?: "" }
            val dataLink = el.attr("data-link").ifBlank { a?.attr("data-link") ?: "" }
            var href = el.attr("href").ifBlank { a?.attr("href") ?: "" }
            
            if (href.startsWith("//")) href = "https:$href"
            if (href.startsWith("/") && href.length > 1) href = mainUrl + href

            if (embedData.isNotBlank()) embeds.add(embedData)
            if (dataUrl.isNotBlank()) urls.add(fixUrl(dataUrl))
            if (dataLink.isNotBlank()) urls.add(fixUrl(dataLink))
            if (href.isNotBlank() && href.startsWith("http")) urls.add(href)
        }
        
        // Also check iframes directly on page
        doc.select("iframe").forEach { iframe ->
            val src = iframe.attr("src")
            if (src.isNotBlank() && !src.contains("ads") && !src.contains("facebook")) {
                urls.add(fixUrl(src))
            }
        }
    }
}

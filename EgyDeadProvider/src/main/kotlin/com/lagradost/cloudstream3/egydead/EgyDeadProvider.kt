@file:Suppress("DEPRECATION")

package com.lagradost.cloudstream3.egydead

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.DubStatus
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class EgyDeadProvider : MainAPI() {
    override var lang = "ar"
    override var mainUrl = "https://tv10.egydead.live"
    override var name = "EgyDead"
    override val usesWebView = true
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.Anime, TvType.Cartoon)

    // The manual Cloudflare verification below can take a while for a human, so give the
    // app generous limits instead of cancelling the dialog after the default timeout.
    override val getMainPageTimeoutMs: Long? = 10 * 60 * 1000
    override val searchTimeoutMs: Long? = 10 * 60 * 1000
    override val loadTimeoutMs: Long? = 10 * 60 * 1000
    override val loadLinksTimeoutMs: Long? = 10 * 60 * 1000

    // Strip only the "; wv" and "Version/x.y" tokens from the device's native WebView UA
    // so the browser looks like regular Android Chrome while still matching Android's
    // Critical-CH client hints (Sec-CH-UA-Platform, Sec-CH-UA-Mobile, real Chrome version).
    // Overriding with a Windows desktop Chrome UA causes Turnstile to loop on checkbox click.
    private fun androidChromeUserAgent(nativeUa: String): String {
        return nativeUa
            .replace("; wv", "")
            .replace(Regex("""\s*Version/\d+(?:\.\d+)*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private val manualSolveMutex = Mutex()
    private var lastManualSolveCancel = 0L

    @Volatile
    private var resolvedOrigin: String? = null

    @Volatile
    private var lastSolvedUa: String? = null

    private fun currentOrigin(): String = resolvedOrigin ?: mainUrl

    private fun getPosterHeaders(): Map<String, String> {
        val origin = currentOrigin()
        val map = mutableMapOf("Referer" to "$origin/")
        lastSolvedUa?.let { map["User-Agent"] = it }
        cfCookieHeader(origin)?.let { map["Cookie"] = it }
        return map
    }

    private fun hasCfClearance(targetUrl: String = currentOrigin()): Boolean {
        return cfCookieHeader(targetUrl) != null
    }

    /**
     * Cookies solved in the WebView live in Android's CookieManager. We read them from there
     * instead of using CloudflareKiller, because CloudflareKiller's constructor wipes the
     * WebView cookie store on every app start, which would throw away a solved cookie each launch.
     */
    private fun cfCookieHeader(targetUrl: String = currentOrigin()): String? {
        return try {
            val cm = CookieManager.getInstance()
            cm.getCookie(targetUrl)?.takeIf { it.contains("cf_clearance") }
                ?: if (targetUrl != mainUrl) cm.getCookie(mainUrl)?.takeIf { it.contains("cf_clearance") } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isChallengeHtml(html: String): Boolean {
        return html.contains("id=\"challenge-running\"") ||
            html.contains("id=\"challenge-form\"") ||
            html.contains("id=\"cf-wrapper\"") ||
            html.contains("cf-turnstile") ||
            Regex("""<title[^>]*>\s*Just a moment""", RegexOption.IGNORE_CASE).containsMatchIn(html)
    }

    private fun isSolverWebViewAlive(): Boolean {
        val wv = solverWebView ?: return false
        val activity = CommonActivity.activity ?: return false
        return wv.context === activity && !activity.isFinishing && !activity.isDestroyed
    }

    /**
     * Cloudflare on this site shows an interactive "Verify you are human" widget, which a
     * hidden WebView can never click. When no clearance cookie exists we show a real,
     * interactive WebView once, wait until the challenge passes, and then reuse that same
     * WebView for all page fetches.
     */
    @Volatile
    private var solverWebView: WebView? = null

    @Volatile
    private var solverBridgeHandler: ((String?) -> Unit)? = null

    private val fetchMutex = Mutex()

    private suspend fun ensureCloudflareSolved() {
        ensureSolverWebView()
    }

    /**
     * Returns a WebView whose browser session passed Cloudflare. The same WebView is reused
     * for every request, because a newly created WebView does not inherit the solved
     * browser state (Cloudflare binds the clearance to the browser, not just the cookie).
     */
    private val cfTag = "EgyDeadCF"

    private suspend fun ensureSolverWebView(): WebView? {
        val alive = isSolverWebViewAlive()
        val hasCf = hasCfClearance()
        Log.d(cfTag, "ensureSolverWebView: alive=$alive hasCf=$hasCf origin=${currentOrigin()}")
        if (alive && hasCf) return solverWebView
        manualSolveMutex.withLock {
            val aliveLocked = isSolverWebViewAlive()
            val hasCfLocked = hasCfClearance()
            if (aliveLocked && hasCfLocked) {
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
                Log.d(cfTag, "ensureSolverWebView: dialog succeeded, origin=${currentOrigin()}")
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
                Log.d(cfTag, "WebView init: rawUA='$rawUa'")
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
                    Log.d(cfTag, "shouldOverrideUrlLoading(str): block=$block url=$url")
                    return block
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString()
                    val block = u == null || (!u.startsWith("http://") && !u.startsWith("https://"))
                    Log.d(cfTag, "shouldOverrideUrlLoading(req): block=$block method=${request?.method} isMain=${request?.isForMainFrame} url=$u")
                    return block
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    Log.d(cfTag, "onPageStarted: url=$url")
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
                        Regex("""^https?://[^/]+""").find(url)?.value?.let { origin ->
                            if (origin.contains("egydead", ignoreCase = true)) {
                                resolvedOrigin = origin
                            }
                        }
                    }
                    val hasCf = hasCfClearance(url ?: currentOrigin())
                    val cookieKeys = runCatching {
                        CookieManager.getInstance().getCookie(url ?: currentOrigin())
                            ?.split(";")?.map { it.substringBefore("=").trim() }?.joinToString(",")
                    }.getOrNull()
                    view?.evaluateJavascript(
                        "(function(){try{return JSON.stringify({title:document.title,url:location.href,hasTurnstile:!!document.querySelector('.cf-turnstile,iframe[src*=\"challenges.cloudflare.com\"]'),ua:navigator.userAgent,platform:navigator.platform,mobile:(navigator.userAgentData&&navigator.userAgentData.mobile),chPlatform:(navigator.userAgentData&&navigator.userAgentData.platform)});}catch(e){return 'ERR:'+e}})()"
                    ) { value ->
                        Log.d(cfTag, "onPageFinished: url=$url hasCf=$hasCf cookies=[$cookieKeys] info=$value")
                        val isChallenge = value == null ||
                            value.contains("Just a moment", ignoreCase = true) ||
                            value.contains("\"hasTurnstile\":true")
                        val titleOk = value != null && !value.contains("\"title\":\"\"") && !isChallenge
                        if (titleOk) {
                            pageLoaded.set(true)
                            runCatching { CookieManager.getInstance().flush() }
                            Log.d(cfTag, "onPageFinished: marked pageLoaded=true")
                        }
                    }
                }
            }
            webView.addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun post(html: String?) {
                    solverBridgeHandler?.invoke(html)
                }
            }, "EgyDeadBridge")

            val dialog = Dialog(activity)
            val layout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            val titleView = TextView(activity).apply {
                text = "EgyDead - Cloudflare verification"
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
            layout.addView(
                webView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
            layout.addView(
                cancelButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            dialog.setContentView(layout)
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )

            val handler = Handler(Looper.getMainLooper())

            fun destroyWebView() {
                runCatching { webView.stopLoading() }
                runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                runCatching { webView.destroy() }
            }

            // Keep the solved WebView alive (attached 1x1 so it keeps a window) and reuse it.
            fun keepWebView() {
                runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                runCatching {
                    (activity.window?.decorView as? ViewGroup)?.addView(
                        webView,
                        ViewGroup.LayoutParams(1, 1)
                    )
                }
                solverWebView = webView
            }

            fun finishSuccess() {
                if (!finished.compareAndSet(false, true)) return
                Log.d(cfTag, "dialog finishSuccess: origin=${currentOrigin()} hasCf=${hasCfClearance()}")
                handler.removeCallbacksAndMessages(null)
                runCatching { CookieManager.getInstance().flush() }
                runCatching { dialog.dismiss() }
                keepWebView()
                if (cont.isActive) cont.resume(webView)
            }

            fun finishCancel() {
                if (!finished.compareAndSet(false, true)) return
                Log.w(cfTag, "dialog finishCancel: pageLoaded=${pageLoaded.get()} hasCf=${hasCfClearance()} origin=${currentOrigin()}")
                handler.removeCallbacksAndMessages(null)
                runCatching { dialog.dismiss() }
                destroyWebView()
                if (cont.isActive) cont.resume(null)
            }

            val poll = object : Runnable {
                override fun run() {
                    if (finished.get()) return
                    pollCount++
                    val hasCf = hasCfClearance()
                    if (pollCount % 5 == 1 || (pageLoaded.get() && hasCf)) {
                        Log.d(cfTag, "poll #$pollCount: pageLoaded=${pageLoaded.get()} hasCf=$hasCf origin=${currentOrigin()}")
                    }
                    if (pageLoaded.get() && hasCf) {
                        // Real page loaded and clearance exists - the WebView session is usable.
                        handler.postDelayed({ finishSuccess() }, 1500)
                    } else {
                        handler.postDelayed(this, 1000)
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
            val fetchUrl = resolvedOrigin?.let { origin ->
                if (url.startsWith(mainUrl)) origin + url.removePrefix(mainUrl) else url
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
                            Log.w(cfTag, "webFetch got challenge HTML! dropping WebView. url=$fetchUrl len=${rawResult?.length}")
                            // Session no longer cleared - drop the WebView so the next call re-verifies.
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
                        ").then(function(r){return r.text()}).then(function(t){EgyDeadBridge.post(t)}).catch(function(e){EgyDeadBridge.post('__ERR__:'+String(e))});})()"
                    Log.d(cfTag, "webFetch start: url=$fetchUrl method=${if (postBody == null) "GET" else "POST"}")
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

    private suspend fun getDoc(url: String, postBody: String? = null): Document? {
        val html = webFetch(url, postBody) ?: return null
        return Jsoup.parse(html, url)
    }

    private val userAgents = listOf(
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    )

    private val headers = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.7,en;q=0.3",
        "DNT" to "1",
        "Connection" to "keep-alive",
        "Upgrade-Insecure-Requests" to "1"
    )

    private val arabicOrdinals = listOf(
        listOf("الحادي عشر", "الحادية عشرة") to 11,
        listOf("الثاني عشر", "الثانية عشرة") to 12,
        listOf("الثالث عشر", "الثالثة عشرة") to 13,
        listOf("الرابع عشر", "الرابعة عشرة") to 14,
        listOf("الخامس عشر", "الخامسة عشرة") to 15,
        listOf("السادس عشر", "السادسة عشرة") to 16,
        listOf("السابع عشر", "السابعة عشرة") to 17,
        listOf("الثامن عشر", "الثامنة عشرة") to 18,
        listOf("التاسع عشر", "التاسعة عشرة") to 19,
        listOf("العشرون", "العشرين") to 20,
        listOf("الأول", "الاول", "أولى", "اولى", "أول", "اول") to 1,
        listOf("الثاني", "التاني", "ثانية", "تانية", "ثاني", "تاني") to 2,
        listOf("الثالث", "التالت", "ثالثة", "تالتة", "ثالث", "تالت") to 3,
        listOf("الرابع", "رابعة", "رابع") to 4,
        listOf("الخامس", "خامسة", "خامس") to 5,
        listOf("السادس", "سادسة", "سادس") to 6,
        listOf("السابع", "سابعة", "سابع") to 7,
        listOf("الثامن", "ثامنة", "ثامن") to 8,
        listOf("التاسع", "تاسعة", "تاسع") to 9,
        listOf("العاشر", "عاشرة", "عاشر") to 10
    )

    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.groupValues?.firstOrNull()?.toIntOrNull()
    }

    private fun parseSeasonNumber(title: String, url: String? = null): Int? {
        val text = (title + " " + (url ?: "")).lowercase()
        
        // 1. Check URL patterns like -s01, -s1, /season-1/, s02e01, etc.
        val urlMatch = (url ?: "").let {
            Regex("""[-_/](?:s|season|part|sezon)[-_]?(\d{1,2})(?:[-_/]|$)""", RegexOption.IGNORE_CASE).find(it)
        }
        if (urlMatch != null) {
            val n = urlMatch.groupValues[1].toIntOrNull()
            if (n != null && n in 1..49) return n
        }

        // 2. Check compound Arabic ordinals first (11-19) then single (1-10)
        for ((words, num) in arabicOrdinals) {
            for (w in words) {
                if (Regex("""(?:الموسم|الجزء|موسم|جزء|season|part)\s+$w""", RegexOption.IGNORE_CASE).containsMatchIn(text)
                    || text.contains(" $w ") || text.endsWith(" $w") || text.startsWith("$w ")) {
                    return num
                }
            }
        }

        // 3. Digits after season/part keywords
        val digitMatch = Regex("""(?:الموسم|الجزء|موسم|جزء|season|part|s)\s*[:\-]?\s*(\d{1,2})(?:\D|$)""", RegexOption.IGNORE_CASE).find(text)
        if (digitMatch != null) {
            val n = digitMatch.groupValues[1].toIntOrNull()
            if (n != null && n in 1..49) return n
        }

        return null
    }

    private fun parseEpisodeNumber(text: String, url: String? = null): Int? {
        val urlEp = (url ?: "").let {
            Regex("""(?:e|ep|episode)[-_]?(\d{1,4})""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        if (urlEp != null) return urlEp

        val match = Regex("""(?:الحلقة|حلقه|الحلقه|حلقة|episode|ep)\s*[:\-]?\s*(\d{1,4})""", RegexOption.IGNORE_CASE).find(text)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: text.getIntFromText()
    }

    private fun String.cleanTitle(isDubbed: Boolean = false): String {
        var res = this.replace(
            Regex("""(?i)جميع مواسم مسلسل|جميع مواسم انمي|جميع مواسم كرتون|جميع مواسم|مترجم و مدبلج كامل|مترجم و مدبلج|مترجمة و مدبلجة|مترجم كامل|مترجمة كاملة|مشاهدة فيلم|مشاهدة عرض|مشاهدة مسلسل|مشاهدة كرتون|مشاهدة|مترجم|مترجمة|مدبلج كامل|مدبلجة كاملة|مدبلج بالمصري|مدبلجة بالمصري|مدبلج للعربية|مدبلج|مدبلجة|مسلسل|انمي|كرتون|برنامج|كاملة|كامل|اون لاين|اونلاين|تحميل""")
            , ""
        ).trim()
        res = res.replace(Regex("""^[\s\-–—،,و\.]+|[\s\-–—،,و\.]+$"""), "").trim()
        return if (isDubbed && !res.contains("مدبلج")) {
            "$res (مدبلج)"
        } else {
            res
        }
    }

    private fun List<Element>.sortSeasons(): List<Element> {
        return this.sortedWith { a, b ->
            val sA = parseSeasonNumber(a.text(), a.attr("abs:href"))
            val sB = parseSeasonNumber(b.text(), b.attr("abs:href"))
            if (sA != null && sB != null) return@sortedWith sA.compareTo(sB)
            if (sA != null) return@sortedWith -1
            if (sB != null) return@sortedWith 1

            val yA = a.text().getIntFromText() ?: a.attr("abs:href").getIntFromText()
            val yB = b.text().getIntFromText() ?: b.attr("abs:href").getIntFromText()
            if (yA != null && yB != null) return@sortedWith yA.compareTo(yB)
            if (yA != null) return@sortedWith -1
            if (yB != null) return@sortedWith 1

            0
        }
    }
    
    private fun Element.toSearchResponse(): SearchResponse? {
        val link = if (this.tagName() == "a") this else this.selectFirst("a")
        if (link == null) return null
        
        val rawHref = link.attr("abs:href").ifEmpty { link.attr("href") }
        val href = rawHref.takeIf { it.isNotEmpty() && (it.contains("egydead") || it.startsWith("http")) } ?: return null
        if (href.contains("/category/") || href.contains("/type/") || href.contains("/page/") ||
            href.contains("/tag/") || href.contains("/series-category/") || href.endsWith("/h3/") ||
            href.endsWith("/h3") || href.endsWith("/assembly/") || href.contains("/dmca") ||
            href == mainUrl || href == "$mainUrl/") return null
        val rawTitle = (link.selectFirst("h1, h2, h3, .BottomTitle")?.text() ?: link.attr("title")).trim()
        if (rawTitle.isEmpty() || rawTitle.length < 2) return null

        val isDub = rawTitle.contains("مدبلج", ignoreCase = true) || href.contains("-ar") || href.contains("-eg") || href.contains("مدبلج")
        val isSub = rawTitle.contains("مترجم", ignoreCase = true) || (!isDub && !href.contains("-jp") && !rawTitle.contains("الياباني"))
        val title = rawTitle.cleanTitle(isDub)
        if (title.isEmpty()) return null
        
        val posterUrl = link.selectFirst("img")?.let {
            it.attr("data-lazy-src").ifEmpty { it.attr("data-src").ifEmpty { it.attr("src") } }
        }?.let { if (it.startsWith("//")) "https:$it" else if (it.startsWith("/")) "${currentOrigin()}$it" else it } ?: ""
        val pHeaders = getPosterHeaders()
        
        val isAnimeOrCartoon = href.contains("انمي") || href.contains("anime") || href.contains("كرتون") || href.contains("cartoon") || rawTitle.contains("انمي") || rawTitle.contains("كرتون")
        val isSeries = href.contains("/serie/") || href.contains("/season/") || href.contains("/episode/")
        val tvType = when {
            isAnimeOrCartoon -> TvType.Anime
            isSeries -> TvType.TvSeries
            else -> TvType.Movie
        }
        
        return when (tvType) {
            TvType.Anime -> {
                newAnimeSearchResponse(title, href, TvType.Anime) {
                    this.posterUrl = posterUrl
                    this.posterHeaders = pHeaders
                    this.addDubStatus(dubExist = isDub, subExist = isSub)
                }
            }
            TvType.TvSeries -> {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = posterUrl
                    this.posterHeaders = pHeaders
                }
            }
            else -> {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = posterUrl
                    this.posterHeaders = pHeaders
                }
            }
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/page/movies/?page=" to "احدث الافلام",
        "$mainUrl/category/english-movies/english-movies-dubbed/?page=" to "افلام اجنبية مدبلجة",
        "$mainUrl/category/افلام-كرتون/افلام-كرتون-ديزني-باللهجة-المصرية/?page=" to "افلام كرتون مدبلجة بالمصري",
        "$mainUrl/episode/?page=" to "احدث الحلقات",
        "$mainUrl/season/?page=" to "احدث المواسم",
        "$mainUrl/serie/?page=" to "احدث المسلسلات",
        "$mainUrl/series-category/english-series-dubbed/?page=" to "مسلسلات اجنبي مدبلجة",
        "$mainUrl/series-category/turkish-series-dubbed/?page=" to "مسلسلات تركية مدبلجة",
        "$mainUrl/series-category/anime-series-dubbed/?page=" to "انميات مدبلجة",
        "$mainUrl/series-category/cartoon-series-dubbed/?page=" to "مسلسلات كرتون مدبلجة",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        delay((1000..2000).random().toLong())
        ensureCloudflareSolved()
        
        val url = if (request.data.contains("/page/movies/")) {
            if (page == 1) {
                "$mainUrl/page/movies/"
            } else {
                "$mainUrl/page/movies/page/$page/"
            }
        } else {
            request.data + page
        }

        val document = getDoc(url) ?: return newHomePageResponse(request.name, emptyList())
        println("EgyDead: GET $url -> title='${document.title()}', items=${document.select("li.movieItem, div.BlockItem").size}, len=${document.html().length}")
        
        val home = document.select("li.movieItem, div.BlockItem, a[href*='egydead']").toList().filter {
            val href = it.attr("href")
            if (it.tagName() == "a") {
                href.contains("202") || href.contains("/%") || 
                href.contains("/episode/") || href.contains("/season/") || href.contains("/serie/")
            } else true
        }.mapNotNull {
            it.toSearchResponse()
        }.distinctBy { it.url }
        
        return newHomePageResponse(request.name, home)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        delay((1000..2000).random().toLong())
        ensureCloudflareSolved()
        
        val doc = getDoc("$mainUrl/?s=$query") ?: return emptyList()
        return doc.select("li.movieItem, div.BlockItem, a[href*='egydead']").toList().filter {
            val href = it.attr("href")
            if (it.tagName() == "a") {
                href.contains("202") || href.contains("/%") || 
                href.contains("/episode/") || href.contains("/season/") || href.contains("/serie/")
            } else true
        }.mapNotNull {
            it.toSearchResponse()
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        delay((1000..2000).random().toLong())
        ensureCloudflareSolved()
        
        val doc = getDoc(url) ?: throw ErrorLoadingException("EgyDead: failed to load $url")

        // Redirect individual episode pages to their main series/season page for Netflix layout
        if (url.contains("/episode/")) {
            val breadcrumbLinks = doc.select(".breadcrumbs-single a")
            // Find specific season first (reversed search), or series
            val redirectUrl = breadcrumbLinks.reversed().find { 
                val href = it.attr("abs:href")
                (href.contains("/season/") || href.contains("/serie/")) && !href.contains("/series-category/") 
            }?.attr("abs:href")
            ?: doc.selectFirst("a[href*='/season/']:not([href$='/season/']), a[href*='/serie/']:not([href*='/series-category/']):not([href$='/serie/'])")?.attr("abs:href")
            
            if (!redirectUrl.isNullOrEmpty() && redirectUrl != url && !redirectUrl.endsWith("/episode/")) {
                return load(redirectUrl)
            }
        }

        val rawTitle = doc.selectFirst("div.singleTitle em, div.singleTitle, .breadcrumbs-single li.current, h1")?.text()?.trim()
            ?: doc.title().substringBefore("|").substringBefore("-").trim()

        val isDubbed = url.contains("-ar") || url.contains("-eg") || url.contains("مدبلج") || rawTitle.contains("مدبلج")
        val title = rawTitle.cleanTitle(isDubbed)

        val isMovie = !url.contains("/serie/") && !url.contains("/season/") && !url.contains("/episode/")

        val posterUrl = doc.selectFirst("div.single-thumbnail img, div.Poster img")?.let {
            it.attr("data-lazy-src").ifEmpty { it.attr("data-src").ifEmpty { it.attr("src") } }
        }?.let { if (it.startsWith("//")) "https:$it" else if (it.startsWith("/")) "${currentOrigin()}$it" else it } ?: ""
        val pHeaders = getPosterHeaders()
        
        val synopsis = doc.select("div.extra-content").find { it.text().contains("القصه") || it.text().contains("القصة") }?.selectFirst("p")?.text() 
            ?: doc.selectFirst("div.Story p")?.text() ?: ""
        val year = doc.select("ul > li:contains(السنه) > a, li:contains(السنة) a").text().getIntFromText()
        val tags = doc.select("ul > li:contains(النوع) > a, li:contains(النوع) a").map { it.text() }
        val recommendations = doc.select("div.related-posts > ul > li, div.BlockItem").mapNotNull { element ->
            element.toSearchResponse()
        }
        
        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = posterUrl
                this.posterHeaders = pHeaders
                this.plot = synopsis
                this.tags = tags
                this.year = year
                this.recommendations = recommendations
            }
        }

        val isAnimeOrCartoon = url.contains("انمي") || url.contains("anime") || url.contains("كرتون") || url.contains("cartoon") 
            || rawTitle.contains("انمي") || rawTitle.contains("كرتون")
            || tags.any { it.contains("انمي") || it.contains("أنمي") || it.contains("كرتون") }
        
        val allSeasonElements = doc.select("div.seasons-list a")

        // Separate Dubbed and Subbed seasons from the franchise/series
        val dubSeasonElements = allSeasonElements.filter { el ->
            val href = el.attr("abs:href")
            val text = el.text()
            href.contains("-ar") || href.contains("-eg") || href.contains("مدبلج") || text.contains("مدبلج")
        }.sortSeasons()

        val subSeasonElements = allSeasonElements.filter { el ->
            val href = el.attr("abs:href")
            val text = el.text()
            !href.contains("-ar") && !href.contains("-eg") && !href.contains("مدبلج") && !text.contains("مدبلج") &&
            !href.contains("-jp") && !text.contains("الياباني")
        }.sortSeasons()

        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()

        suspend fun loadSeasonEpisodes(
            seasonElements: List<Element>,
            targetList: MutableList<Episode>,
            isDubList: Boolean
        ) {
            if (seasonElements.isNotEmpty()) {
                seasonElements.forEachIndexed { index, seasonEl ->
                    val sUrl = seasonEl.attr("abs:href")
                    val sText = seasonEl.text()
                    val parsedSeason = parseSeasonNumber(sText, sUrl) ?: (index + 1)

                    val sDoc = if (sUrl == url) doc else {
                        try {
                            getDoc(sUrl)
                        } catch (e: Exception) {
                            null
                        }
                    }

                    if (sDoc != null) {
                        val epElements = sDoc.select("div.episodes-list a")
                        epElements.forEach { ep ->
                            val epUrl = ep.attr("abs:href")
                            val epText = ep.text()
                            val epNum = parseEpisodeNumber(epText, epUrl) ?: 1
                            var epName = epText.trim().ifEmpty { "Episode $epNum" }
                            if (isDubList && !epName.contains("مدبلج")) {
                                epName = "$epName (مدبلج)"
                            }
                            targetList.add(
                                newEpisode(epUrl) {
                                    this.name = epName
                                    this.season = parsedSeason
                                    this.episode = epNum
                                    this.posterUrl = posterUrl
                                }
                            )
                        }
                    }
                }
            }
        }

        // Load both Sub and Dub lists if available
        loadSeasonEpisodes(subSeasonElements, subEpisodes, isDubList = false)
        loadSeasonEpisodes(dubSeasonElements, dubEpisodes, isDubList = true)

        // Fallback for standalone season pages (if seasons-list was empty)
        if (subEpisodes.isEmpty() && dubEpisodes.isEmpty()) {
            val epElements = doc.select("div.episodes-list a")
            val seasonNum = parseSeasonNumber(rawTitle, url) ?: 1
            epElements.forEach { ep ->
                val epUrl = ep.attr("abs:href")
                val epText = ep.text()
                val epNum = parseEpisodeNumber(epText, epUrl) ?: 1
                var epName = epText.trim().ifEmpty { "Episode $epNum" }
                if (isDubbed && !epName.contains("مدبلج")) {
                    epName = "$epName (مدبلج)"
                }
                val epObj = newEpisode(epUrl) {
                    this.name = epName
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = posterUrl
                }
                if (isDubbed) dubEpisodes.add(epObj) else subEpisodes.add(epObj)
            }
        }

        val distinctSub = subEpisodes.distinctBy { it.data }.sortedWith(compareBy({ it.season }, { it.episode }))
        val distinctDub = dubEpisodes.distinctBy { it.data }.sortedWith(compareBy({ it.season }, { it.episode }))

        // If the series has both sub and dub or is anime/cartoon, use AnimeLoadResponse to give SUB/DUB toggle tabs in CloudStream UI
        val hasBothVariants = distinctSub.isNotEmpty() && distinctDub.isNotEmpty()
        if (isAnimeOrCartoon || hasBothVariants) {
            return newAnimeLoadResponse(title, url, if (isAnimeOrCartoon) TvType.Anime else TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.posterHeaders = pHeaders
                this.tags = tags
                this.plot = synopsis
                this.year = year
                this.recommendations = recommendations
                if (distinctSub.isNotEmpty()) addEpisodes(DubStatus.Subbed, distinctSub)
                if (distinctDub.isNotEmpty()) addEpisodes(DubStatus.Dubbed, distinctDub)
            }
        } else {
            // For standard TV Series with single variant
            val combinedEpisodes = if (isDubbed && distinctDub.isNotEmpty()) {
                distinctDub
            } else if (distinctSub.isNotEmpty()) {
                distinctSub
            } else {
                distinctDub
            }

            return newTvSeriesLoadResponse(
                title,
                url,
                TvType.TvSeries,
                combinedEpisodes
            ) {
                this.posterUrl = posterUrl
                this.posterHeaders = pHeaders
                this.tags = tags
                this.plot = synopsis
                this.year = year
                this.recommendations = recommendations
            }
        }
    }
    
    data class MegaMaxInertia(
        @JsonProperty("props") val props: MegaMaxProps? = null
    )

    data class MegaMaxProps(
        @JsonProperty("streams") val streams: MegaMaxStreams? = null
    )

    data class MegaMaxStreams(
        @JsonProperty("data") val data: List<MegaMaxQuality>? = null
    )

    data class MegaMaxQuality(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("resolution") val resolution: String? = null,
        @JsonProperty("mirrors") val mirrors: List<MegaMaxMirror>? = null
    )

    data class MegaMaxMirror(
        @JsonProperty("driver") val driver: String? = null,
        @JsonProperty("link") val link: String? = null
    )

    private fun getQualityFromName(label: String?): Int {
        return when {
            label == null -> Qualities.Unknown.value
            label.contains("1080") -> Qualities.P1080.value
            label.contains("720") -> Qualities.P720.value
            label.contains("480") -> Qualities.P480.value
            label.contains("360") -> Qualities.P360.value
            label.contains("2160") || label.contains("4k", ignoreCase = true) -> Qualities.P2160.value
            else -> Qualities.Unknown.value
        }
    }

    private suspend fun <A, B> Iterable<A>.parMap(f: suspend (A) -> B): List<B> =
        coroutineScope {
            map { async { f(it) } }.awaitAll()
        }

    private val streamhgDomains = listOf(
        "hanerix.com", "vibuxer.com", "hgplaycdn.com"
    )

    private val streamhgEmbedHosts = streamhgDomains + listOf(
        "hgcloud.to", "hglink.to", "streamwish.to", "streamwish.com", "streamwish.net",
        "strwish.com", "awish.pro", "dwish.pro", "mwish.pro"
    )

    private val packerHeader = "eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\\\b'+c.toString(a)+'\\\\b','g'),k[c]);return p}('"
    private val packerSplitEnd = "'.split('|'))"

    private suspend fun unpackPacker(html: String): String? {
        val start = html.indexOf(packerHeader)
        if (start < 0) return null
        val end = html.indexOf(packerSplitEnd, start)
        if (end < 0) return null
        val sepStart = html.lastIndexOf("',", end)
        if (sepStart < start) return null
        val sep = html.substring(sepStart + 2, end)
        val sepMatch = Regex("^(\\d+),(\\d+),'([\\s\\S]*)$").find(sep) ?: return null
        val a = sepMatch.groupValues[1].toInt()
        val c = sepMatch.groupValues[2].toInt()
        val k = sepMatch.groupValues[3].split("|")
        if (c > k.size) return null
        var p = html.substring(start + packerHeader.length, sepStart)
        for (i in c - 1 downTo 0) {
            val ki = k.getOrNull(i) ?: continue
            if (ki.isEmpty()) continue
            p = p.replace(Regex("\\b" + i.toString(a) + "\\b"), ki)
        }
        return p
    }

    private suspend fun resolveStreamRuby(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        qualityVal: Int = Qualities.Unknown.value
    ) {
        try {
            val page = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to userAgents.random(),
                    "Referer" to embedUrl
                )
            ).text

            val unpacked = unpackPacker(page) ?: page
            val m3u8Url = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(unpacked)?.groupValues?.get(0)

            if (!m3u8Url.isNullOrEmpty()) {
                callback(
                    newExtractorLink(
                        "StreamRuby",
                        "StreamRuby",
                        m3u8Url,
                        type = com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8
                    ) {
                        this.referer = embedUrl
                        this.quality = qualityVal
                    }
                )
            } else {
                loadExtractor(embedUrl, embedUrl, subtitleCallback, callback)
            }
        } catch (e: Exception) {
            // Ignore error
        }
    }

    private suspend fun resolveStreamHg(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        qualityVal: Int = Qualities.Unknown.value
    ) {
        val fileId = embedUrl.substringAfterLast('/').substringBefore('?')
        if (fileId.isEmpty()) return

        for (domain in streamhgDomains) {
            try {
                val pageUrl = "https://$domain/e/$fileId"
                val page = app.get(
                    pageUrl,
                    headers = headers.toMutableMap().apply {
                        this["User-Agent"] = userAgents.random()
                        this["Referer"] = embedUrl.substringBeforeLast('/')
                    }
                )
                if (!page.text.contains(packerHeader)) continue
                val unpacked = unpackPacker(page.text) ?: continue
                val linksMatch = Regex("var links=\\{([\\s\\S]*?)\\};").find(unpacked) ?: continue
                val block = linksMatch.groupValues[1]
                fun linkValue(name: String): String? {
                    return Regex("\"$name\":\"([^\"]*)\"").find(block)?.groupValues?.get(1)
                }
                val hls4 = linkValue("hls4")
                val hls2 = linkValue("hls2")
                val hls3 = linkValue("hls3")
                val rawUrl = hls4 ?: hls2 ?: hls3 ?: continue
                val streamUrl = if (rawUrl.startsWith("http")) rawUrl else "https://$domain$rawUrl"
                callback(
                    newExtractorLink(
                        "StreamHG",
                        "StreamHG",
                        streamUrl,
                        type = com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8
                    ) {
                        this.referer = pageUrl
                        this.quality = qualityVal
                    }
                )
                return
            } catch (e: Exception) {
                // try next domain
            }
        }
        loadExtractor(embedUrl, embedUrl, subtitleCallback, callback)
    }

    private suspend fun resolveMegaMax(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val pageUrl = embedUrl.replace("/download/", "/iframe/")
        try {
            val resp = app.get(
                pageUrl,
                headers = mapOf(
                    "User-Agent" to userAgents.random(),
                    "Referer" to mainUrl
                )
            )
            val html = resp.text

            val version = Regex(""""version"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            val rawComp = Regex(""""component"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1) ?: "files/mirror/video"
            val component = rawComp.replace("\\/", "/")

            val jsonText = if (!version.isNullOrEmpty()) {
                val inertiaResp = app.get(
                    pageUrl,
                    headers = mapOf(
                        "User-Agent" to userAgents.random(),
                        "Referer" to pageUrl,
                        "X-Requested-With" to "XMLHttpRequest",
                        "X-Inertia" to "true",
                        "X-Inertia-Version" to version,
                        "X-Inertia-Partial-Component" to component,
                        "X-Inertia-Partial-Data" to "streams"
                    )
                )
                inertiaResp.text
            } else {
                html
            }

            val parsedData = tryParseJson<MegaMaxInertia>(jsonText)
            val qualities = parsedData?.props?.streams?.data

            if (!qualities.isNullOrEmpty()) {
                qualities.parMap { q ->
                    val qualityVal = getQualityFromName(q.label ?: q.resolution)
                    q.mirrors?.parMap mirrorLoop@{ mirror ->
                        val rawLink = mirror.link ?: return@mirrorLoop
                        val link = if (rawLink.startsWith("//")) "https:$rawLink" else rawLink
                        val host = runCatching { URI(link).host?.replace("www.", "") ?: "" }.getOrDefault("")
                        val driver = mirror.driver?.lowercase() ?: ""

                        if (streamhgEmbedHosts.any { host.endsWith(it) } || driver == "streamhg" || link.contains("streamwish")) {
                            resolveStreamHg(link, subtitleCallback, callback, qualityVal)
                        } else if (host.contains("stmruby") || host.contains("streamruby") || driver == "streamruby") {
                            resolveStreamRuby(link, subtitleCallback, callback, qualityVal)
                        } else {
                            loadExtractor(link, pageUrl, subtitleCallback, callback)
                        }
                    }
                }
            } else {
                val linkMatches = Regex(""""link"\s*:\s*"([^"]+)"""").findAll(jsonText).map {
                    it.groupValues[1].replace("\\/", "/")
                }.toList()

                linkMatches.parMap { rawLink ->
                    val link = if (rawLink.startsWith("//")) "https:$rawLink" else rawLink
                    val host = runCatching { URI(link).host?.replace("www.", "") ?: "" }.getOrDefault("")

                    if (streamhgEmbedHosts.any { host.endsWith(it) } || link.contains("streamwish")) {
                        resolveStreamHg(link, subtitleCallback, callback)
                    } else if (host.contains("stmruby") || host.contains("streamruby")) {
                        resolveStreamRuby(link, subtitleCallback, callback)
                    } else {
                        loadExtractor(link, pageUrl, subtitleCallback, callback)
                    }
                }
            }
        } catch (e: Exception) {
            loadExtractor(embedUrl, mainUrl, subtitleCallback, callback)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        delay((1000..2000).random().toLong())
        ensureCloudflareSolved()

        val postDoc = try {
            getDoc(data, "View=1")
        } catch (e: Exception) {
            null
        }
        val doc = if (postDoc?.selectFirst("ul.serversList, div.ServersList, .donwload-servers-list, [data-link]") != null) {
            postDoc
        } else {
            (try {
                getDoc(data)
            } catch (e: Exception) {
                null
            }) ?: postDoc ?: return false
        }
        
        val seenStreamUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val seenServerKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        val wrappedCallback: (ExtractorLink) -> Unit = { link ->
            if (seenStreamUrls.add(link.url)) {
                callback(link)
            }
        }

        fun extractServerKey(link: String): String {
            val cleaned = link.substringBefore("?").trimEnd('/')
            val lastSegment = cleaned.substringAfterLast('/')
            val host = runCatching { URI(link).host?.replace("www.", "") ?: "" }.getOrDefault("")
            return "$host:$lastSegment"
        }

        fun isMegaMax(link: String): Boolean {
            val lower = link.lowercase()
            return lower.contains("/iframe/") || lower.contains("/download/") || lower.contains("megamax")
        }

        val serverCandidates = mutableListOf<String>()

        // 1. Streaming servers (ul.serversList, div.ServersList, [data-link])
        doc.select("ul.serversList [data-link], div.ServersList [data-link], ul.serversList > li, div.ServersList li").forEach { el ->
            val iframeUrl = el.attr("data-link").trim().ifEmpty { el.attr("href").trim() }
            if (iframeUrl.isNotEmpty() && !iframeUrl.startsWith("javascript")) {
                serverCandidates.add(iframeUrl)
            }
        }

        // 2. Download servers (.donwload-servers-list, ul.download)
        doc.select(".donwload-servers-list > li a, ul.download a").forEach { element ->
            val url = element.attr("href").trim()
            if (url.isNotEmpty() && !url.startsWith("javascript") && !url.contains("egydead")) {
                serverCandidates.add(url)
            }
        }

        // 3. Fallback: check iframes on page (excluding trailers/ads)
        doc.select("iframe").forEach { iframe ->
            val src = iframe.attr("src").trim()
            if (src.isNotEmpty() && !src.contains("youtube") && !src.contains("google") && !src.contains("egydead") && !src.startsWith("javascript")) {
                serverCandidates.add(src)
            }
        }

        // Process all candidates concurrently with deduplication
        serverCandidates.distinct().parMap { url ->
            val link = if (url.startsWith("//")) "https:$url" else url
            val key = extractServerKey(link)
            if (seenServerKeys.add(key)) {
                val host = runCatching { URI(link).host?.replace("www.", "") ?: "" }.getOrDefault("")
                when {
                    isMegaMax(link) -> resolveMegaMax(link, subtitleCallback, wrappedCallback)
                    streamhgEmbedHosts.any { host.endsWith(it) } || link.contains("streamwish") -> resolveStreamHg(link, subtitleCallback, wrappedCallback)
                    host.contains("stmruby") || host.contains("streamruby") -> resolveStreamRuby(link, subtitleCallback, wrappedCallback)
                    else -> loadExtractor(link, data, subtitleCallback, wrappedCallback)
                }
            }
        }

        return true
    }
}

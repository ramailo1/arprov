package com.lagradost.cloudstream3.arabseed

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import org.jsoup.nodes.Element
import org.jsoup.nodes.Document
import org.jsoup.Jsoup
import org.json.JSONObject
import java.net.URLEncoder

class ArabSeedProvider : MainAPI() {
    override var lang = "ar"
    override var mainUrl = "https://myseed.sbs"
    override var name = "ArabSeed"
    override val usesWebView = true
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    private val cfKiller = CloudflareKiller()
    private val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    private val adDomains = listOf(
        "adsterra", "clickadu", "adfox", "adcash", "shorten", "ads", "popads", "propeller",
        "ouo.io", "linkvertise", "adf.ly", "exe.io", "gplinks", "traffic", "banner",
        "sponsor", "syndication", "directadvert", "mgid", "exoclick", "juicyads",
        "doubleclick", "googleads", "googlesyndication", "adnxs", "smartadserver",
        "topcreativeformat", "alugha", "creativecdn", "adservice",
        "interlinecustomroofingllc", "jnbhi.com", "disable-devtool", "unpkg.com", "googletagmanager"
    )

    private fun isAdUrl(url: String): Boolean {
        val lower = url.lowercase()
        return adDomains.any { lower.contains(it) } || lower.contains("/ad/") || lower.contains("/ads/")
    }

    private suspend fun safeGet(url: String, referer: String = "$mainUrl/main/"): Document {
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to referer,
            "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8"
        )
        val res = app.get(url, timeout = 60, headers = headers)
        val title = res.document.select("title").text().lowercase()
        val resPath = res.url.removePrefix(mainUrl).trim('/')
        val gotHome = resPath.isEmpty() || resPath == "home"
        val reqHome = url.removePrefix(mainUrl).trim('/').let { it.isEmpty() || it == "home" }
        return if (res.code == 403 || title.contains("just a moment") || title.contains("attention required") || (gotHome && !reqHome)) {
            app.get(url, interceptor = cfKiller, timeout = 120, headers = headers).document
        } else {
            res.document
        }
    }

    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.groupValues?.firstOrNull()?.toIntOrNull()
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = if (tagName() == "a") this else selectFirst("a") ?: return null
        val title = selectFirst(".post__info h3, h3, h2, .title")?.text()?.trim()
            ?: a.attr("title").ifBlank { a.text() }.trim()
        if (title.isEmpty()) return null

        val posterUrl = selectFirst(".post__image img, img.images__loader, img")?.let {
            it.attr("data-src").ifEmpty {
                it.attr("src")
            }
        }

        val href = fixUrl(a.attr("href"))
        val tvType = when {
            href.contains("/series/") || href.contains("مسلسل") || a.hasClass("is__episode") -> TvType.TvSeries
            else -> TvType.Movie
        }

        return newMovieSearchResponse(
            title,
            href,
            tvType,
        ) {
            this.posterUrl = posterUrl
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/main/" to "المضاف حديثا",
        "$mainUrl/category/foreign-movies/" to "افلام اجنبي",
        "$mainUrl/category/arabic-movies/" to "افلام عربي",
        "$mainUrl/category/foreign-series/" to "مسلسلات اجنبي",
        "$mainUrl/category/arabic-series/" to "مسلسلات عربي",
        "$mainUrl/category/turkish-series/" to "مسلسلات تركيه",
        "$mainUrl/category/cartoon-series/" to "مسلسلات كرتون",
        "$mainUrl/category/dubbed-movies/" to "افلام مدبلجة",
        "$mainUrl/category/dubbed-series/" to "مسلسلات مدبلجة",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page == 1) request.data else "${request.data.removeSuffix("/")}/page/$page/"
        val document = safeGet(url)

        val home = document.select(".item__contents, a.movie__block, .Movie--Block, .Block--Item").mapNotNull {
            it.toSearchResponse()
        }.distinctBy { it.url }
        return newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val document = safeGet("$mainUrl/?s=$encoded")
        return document.select(".item__contents, a.movie__block, .Movie--Block, .Block--Item").mapNotNull {
            it.toSearchResponse()
        }.distinctBy { it.url }
    }

    private fun extractToken(html: String): String? {
        return Regex("csrf__token['\"]?\\s*:\\s*['\"]([^'\"]+)['\"]").find(html)?.groupValues?.get(1)
    }

    private fun extractPostId(html: String): String? {
        return Regex("post_id['\"]?\\s*:\\s*['\"]?(\\d+)").find(html)?.groupValues?.get(1)
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = safeGet(url)
        val seriesLink = doc.select("a[href*='/series/']")
            .firstOrNull { a ->
                val href = fixUrl(a.attr("href")).trimEnd('/')
                href.contains("/series/") && a.parents().none { it.tagName() == "header" || it.tagName() == "nav" }
            }?.attr("href")?.let { fixUrl(it) }
        val targetUrl = seriesLink ?: url
        val targetDoc = if (seriesLink != null && seriesLink != url) safeGet(seriesLink, url) else doc

        val title = targetDoc.selectFirst(".post__name")?.text()?.cleanTitle()
            ?: doc.selectFirst(".post__name")?.text()?.cleanTitle()
            ?: doc.select("h1").text().cleanTitle()

        val seasonTabs = targetDoc.select("#seasons__list li[data-season], .seasons__list li[data-season], li[data-season]")
        val isMovie = seasonTabs.isEmpty() && !targetUrl.contains("/series/") && !url.contains("مسلسل")

        val posterUrl = targetDoc.selectFirst(".poster__single img")?.let { it.attr("data-src").ifEmpty { it.attr("src") } }
            ?: targetDoc.selectFirst(".images__loader img")?.let { it.attr("data-src").ifEmpty { it.attr("src") } }
            ?: targetDoc.selectFirst(".poster img")?.let { it.attr("data-src").ifEmpty { it.attr("src") } }
            ?: targetDoc.selectFirst(".single__poster img")?.let { it.attr("data-src").ifEmpty { it.attr("src") } }
            ?: targetDoc.selectFirst("meta[property='og:image']")?.attr("content")
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")

        val synopsis = targetDoc.select(".single__contents").text()
            .replace("قصة العرض :", "")
            .replace("قصة العرض", "")
            .trim()

        val year = targetDoc.select("a[href*='/release-year/']").text().getIntFromText()
            ?: doc.select("a[href*='/release-year/']").text().getIntFromText()
        val tags = targetDoc.select("a[href*='/genre/']").map { it.text() }

        val actors = targetDoc.select("a[href*='/actor/']").mapNotNull {
            val name = it.selectFirst("h3")?.text() ?: return@mapNotNull null
            val image = it.selectFirst("img")?.attr("data-src") ?: it.selectFirst("img")?.attr("src")
            val roleString = it.selectFirst("span")?.text()
            val mainActor = Actor(name, image)
            ActorData(actor = mainActor, roleString = roleString)
        }

        val recommendations = targetDoc.select("a.movie__block").mapNotNull {
            it.toSearchResponse()
        }

        return if (isMovie) {
            newMovieLoadResponse(
                title,
                url,
                TvType.Movie,
                url
            ) {
                this.posterUrl = posterUrl
                this.recommendations = recommendations
                this.plot = synopsis
                this.tags = tags
                this.actors = actors
                this.year = year
            }
        } else {
            val episodes = arrayListOf<Episode>()

            if (seasonTabs.isNotEmpty()) {
                for ((index, tab) in seasonTabs.withIndex()) {
                    val seasonId = tab.attr("data-season")
                    val seasonNumber = tab.text().getIntFromText() ?: (index + 1)

                    if (seasonId.isNotBlank()) {
                        try {
                            val resp = app.post(
                                "$mainUrl/wp-admin/admin-ajax.php",
                                data = mapOf(
                                    "action" to "load_episodes",
                                    "season" to seasonId,
                                    "page" to "1"
                                ),
                                headers = mapOf(
                                    "Referer" to targetUrl,
                                    "User-Agent" to USER_AGENT,
                                    "Content-Type" to "application/x-www-form-urlencoded"
                                )
                            )
                            val episodeDoc = Jsoup.parse(resp.text)
                            for (a in episodeDoc.select("a[href]")) {
                                val href = fixUrl(a.attr("href"))
                                val episodeName = a.text().trim()
                                val episodeNumber = a.selectFirst("b")?.text()?.toIntOrNull()
                                    ?: episodeName.getIntFromText()
                                episodes.add(
                                    newEpisode(href) {
                                        this.name = if (episodeNumber != null) "الحلقة $episodeNumber" else episodeName
                                        this.episode = episodeNumber
                                        this.season = seasonNumber
                                    }
                                )
                            }
                        } catch (e: Exception) {
                            // ignore season episode load error
                        }
                    }
                }
            }

            // Fallback: Check if page itself has episodes listed
            if (episodes.isEmpty()) {
                for (a in targetDoc.select("#episodes_container a, .episodes__list a, .Episodes--List a, a[href*='الحلقة']")) {
                    val href = fixUrl(a.attr("href"))
                    val episodeName = a.text().trim()
                    val episodeNumber = episodeName.getIntFromText()
                    episodes.add(
                        newEpisode(href) {
                            this.name = if (episodeNumber != null) "الحلقة $episodeNumber" else episodeName
                            this.episode = episodeNumber
                            this.season = 1
                        }
                    )
                }
            }

            // Fallback if still empty: add the current URL as episode
            if (episodes.isEmpty() && url.contains("الحلقة")) {
                val epNum = url.getIntFromText()
                episodes.add(
                    newEpisode(url) {
                        this.name = if (epNum != null) "الحلقة $epNum" else title
                        this.episode = epNum
                        this.season = 1
                    }
                )
            }

            val sortedEpisodes = episodes.distinctBy { it.data }
                .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

            newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, sortedEpisodes) {
                this.posterUrl = posterUrl
                this.tags = tags
                this.plot = synopsis
                this.actors = actors
                this.recommendations = recommendations
                this.year = year
            }
        }
    }

    private fun String.cleanTitle(): String {
        return this.replace(")", "")
            .replace("(", "")
            .replace("مشاهدة", "")
            .replace("تحميل", "")
            .replace("فيلم", "")
            .replace("مسلسل", "")
            .replace("مترجم", "")
            .replace("اون لاين", "")
            .trim()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = safeGet(data)
        val watchUrl = doc.select(".watch__btn, a.watch__btn, a[href*='/watch']").attr("href")
        val basePageUrl = data.substringBefore("/watch").trimEnd('/')
        val fullWatchUrl = when {
            watchUrl.isNotEmpty() -> fixUrl(watchUrl).let { if (it.endsWith("/watch")) "$it/" else it }
            data.contains("/watch") -> "${data.trimEnd('/')}/"
            else -> "$basePageUrl/watch/"
        }

        val watchDoc = safeGet(fullWatchUrl, data)

        // 1. Process real servers from watch list
        val serverItems = watchDoc.select("ul#watch li, .watch--servers--list li, .servers__list li, li[data-link], li[data-src], li[data-url]")
        for (li in serverItems) {
            val link = li.attr("data-link").ifBlank { li.attr("data-src") }.ifBlank { li.attr("data-url") }.trim()
            if (link.isNotBlank() && !isAdUrl(link)) {
                processServerLink(link, fullWatchUrl, subtitleCallback, callback)
            }
        }

        // 2. Main video player iframe (ignore ad iframes)
        val mainPlayerIframe = watchDoc.selectFirst("iframe#video_frame, iframe#videoIframe, div.player--iframe iframe, .WatchIframe iframe")?.attr("src")?.trim() ?: ""
        if (mainPlayerIframe.isNotEmpty() && !isAdUrl(mainPlayerIframe)) {
            processServerLink(mainPlayerIframe, fullWatchUrl, subtitleCallback, callback)
        }

        // 3. Downloads section
        val downloadUrl = doc.select(".download__btn, a.download__btn, a[href*='/download']").attr("href")
        if (downloadUrl.isNotEmpty()) {
            try {
                val fullDownloadUrl = fixUrl(downloadUrl.replace("//download", "/download"))
                val downloadDoc = safeGet(fullDownloadUrl, data)
                for (a in downloadDoc.select(".downloads__links__list li a")) {
                    var link = a.attr("href")
                    if (link.contains("/download/?download_url=")) {
                        link = link.substringAfter("download_url=").substringBefore("&")
                    }
                    if (link.contains("%3A%2F%2F") || link.contains("%2F")) {
                        link = runCatching { java.net.URLDecoder.decode(link, "UTF-8") }.getOrDefault(link)
                    }
                    if (link.isNotEmpty() && !isAdUrl(link)) {
                        processServerLink(link, data, subtitleCallback, callback)
                    }
                }
            } catch (e: Exception) {
                // ignore download errors
            }
        }

        return true
    }

    private suspend fun processServerLink(
        src: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        if (src.isEmpty()) return
        var finalUrl = src
        if (finalUrl.contains("/watch/?url=")) {
            finalUrl = finalUrl.substringAfter("url=")
        }
        if (finalUrl.contains("%3A%2F%2F") || finalUrl.contains("%2F")) {
            finalUrl = runCatching { java.net.URLDecoder.decode(finalUrl, "UTF-8") }.getOrDefault(finalUrl)
        }
        if (finalUrl.startsWith("//")) {
            finalUrl = "https:$finalUrl"
        } else if (finalUrl.startsWith("/")) {
            finalUrl = mainUrl + finalUrl
        }
        if (finalUrl.isEmpty() || isAdUrl(finalUrl)) return

        // Decode base64-wrapped embed links (e.g. https://m.myseed.pics/vid/?id=aHR0cHM6... or asd.pics/play/?id=...)
        if ((finalUrl.contains("myseed.pics/vid/") || finalUrl.contains("asd.pics/play/")) && finalUrl.contains("id=")) {
            val b64 = finalUrl.substringAfter("id=").substringBefore("&")
                .replace('-', '+')
                .replace('_', '/')
                .let { if (it.length % 4 == 0) it else it + "=".repeat(4 - it.length % 4) }
            val decoded = runCatching {
                String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)).trim()
            }.getOrNull()
            if (!decoded.isNullOrBlank() && (decoded.startsWith("http://") || decoded.startsWith("https://"))) {
                processServerLink(decoded, referer, subtitleCallback, callback)
                return
            }
        }

        // Direct stream extraction for MySeed /vids.php gateway
        if (finalUrl.contains("/vids.php?t=")) {
            runCatching {
                val gatewayHtml = app.get(finalUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)).text
                val innerSrc = Jsoup.parse(gatewayHtml).selectFirst("iframe[src]")?.attr("src")?.trim()
                if (!innerSrc.isNullOrBlank()) {
                    val innerUrl = if (innerSrc.startsWith("//")) "https:$innerSrc" else innerSrc
                    val playerHtml = app.get(innerUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to finalUrl)).text
                    val m3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(playerHtml)?.value
                    val mp4 = Regex("""https?://[^\s"'<>]+\.mp4[^\s"'<>]*""").find(playerHtml)?.value
                    val stream = m3u8 ?: mp4
                    if (stream != null) {
                        callback(
                            newExtractorLink(
                                "ArabSeed Direct",
                                "ArabSeed Direct",
                                stream,
                                if (stream.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                this.referer = innerUrl
                                this.quality = Qualities.P1080.value
                            }
                        )
                        return
                    }
                    loadExtractor(innerUrl, finalUrl, subtitleCallback, callback)
                }
            }
            return
        }

        // Direct stream extraction for GoVid / Mohix servers
        if (finalUrl.contains("govid") || finalUrl.contains("vidsharing") || finalUrl.contains("fsdcmo") || finalUrl.contains("fdewsdc")) {
            if (extractGovidStream(finalUrl, referer, subtitleCallback, callback)) {
                return
            }
        }

        loadExtractor(finalUrl, referer, subtitleCallback, callback)
    }

    private suspend fun extractGovidStream(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return runCatching {
            var embedUrl: String? = null
            if (url.contains("/e/")) {
                embedUrl = url
            } else if (url.contains("/d/")) {
                embedUrl = url.replace("/d/", "/e/")
            } else if (url.contains("/play/")) {
                val playText = app.get(url, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)).text
                val sss = Regex("""<!--\s*sss(https?://[^\s]+)\s*-->""").find(playText)?.groupValues?.get(1)
                if (!sss.isNullOrBlank()) {
                    embedUrl = sss
                } else {
                    val playDoc = Jsoup.parse(playText)
                    val iframeSrc = playDoc.selectFirst("iframe[referrerpolicy], iframe[src*='/e/'], iframe[src*='voe'], iframe[src*='uqload'], iframe[src*='vidara']")?.attr("src")
                    if (!iframeSrc.isNullOrBlank()) {
                        embedUrl = if (iframeSrc.startsWith("//")) "https:$iframeSrc" else iframeSrc
                    }
                }
            }

            if (embedUrl != null) {
                if (embedUrl.contains("/e/") && embedUrl.contains("govid")) {
                    val embedPage = app.get(embedUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://govid.live/")).text
                    val hex = Regex("""(?:const|var)\s+Mohix\s*=\s*["']([0-9a-fA-F]+)["']""").find(embedPage)?.groupValues?.get(1)
                    if (hex != null) {
                        val decoded = decodeHex(hex)
                        if (decoded.contains(".m3u8") || decoded.contains(".mp4")) {
                            callback(
                                newExtractorLink(
                                    "ArabSeed GoVid",
                                    "ArabSeed GoVid",
                                    decoded,
                                    if (decoded.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = "https://govid.live/"
                                    this.quality = Qualities.P1080.value
                                }
                            )
                            return@runCatching true
                        }
                    }
                } else {
                    loadExtractor(embedUrl, "https://govid.live/", subtitleCallback, callback)
                    return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun decodeHex(hex: String): String {
        val sb = StringBuilder()
        for (i in 0 until hex.length step 2) {
            val str = hex.substring(i, i + 2)
            sb.append(str.toInt(16).toChar())
        }
        return sb.toString()
    }
}

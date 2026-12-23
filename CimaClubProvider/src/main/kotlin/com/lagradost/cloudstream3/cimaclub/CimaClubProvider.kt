package com.lagradost.cloudstream3.cimaclub

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class CimaClubProvider : MainAPI() {

    override var mainUrl = "https://cimaclub.live"
    override var name = "CimaClub"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8"
    )

    override val mainPage = mainPageOf(
        mainUrl to "الرئيسية",
        "$mainUrl/tag/%D8%A7%D9%81%D9%84%D8%A7%D9%85" to "أفلام",
        "$mainUrl/tag/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA" to "مسلسلات",
        "$mainUrl/tag/%D8%A7%D9%86%D9%85%D9%8A" to "أنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) request.data else "${request.data}?p=$page"
        val doc = app.get(url, headers = headers, timeout = 30).document
        val items = doc.select("a.card").mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
        return newHomePageResponse(request.name, items)
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = attr("href").trim()
        if (href.isBlank() || href.startsWith("#")) return null
        val link = fixUrl(href)

        val title = selectFirst(".card__title")?.text()?.trim()
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val poster = selectFirst("img")?.let {
            it.attr("src").ifBlank { it.attr("data-src") }
        }?.takeIf { it.isNotBlank() }

        val cat = selectFirst(".card__cat")?.text()?.trim() ?: ""
        val hasEpisodeBadge = selectFirst(".card__ep") != null
        val type = when {
            cat.contains("انمي") || title.contains("انمي") || link.contains("anime") -> TvType.Anime
            hasEpisodeBadge || cat.contains("مسلسل") || title.contains("مسلسل") -> TvType.TvSeries
            else -> TvType.Movie
        }

        return when (type) {
            TvType.TvSeries, TvType.Anime -> newTvSeriesSearchResponse(title, link, type) {
                this.posterUrl = poster?.let { fixUrl(it) }
            }
            else -> newMovieSearchResponse(title, link, TvType.Movie) {
                this.posterUrl = poster?.let { fixUrl(it) }
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=${query.trim()}"
        val doc = app.get(url, headers = headers, timeout = 30).document
        return doc.select("a.card").mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = headers, timeout = 30).document
        val html = doc.html()

        val title = doc.selectFirst("h1")?.text()?.trim() ?: return null

        val poster = doc.selectFirst(".film__poster img")?.attr("src")
            ?: doc.selectFirst("#player img")?.attr("src")
            ?: Regex(""""image"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)

        val plot = doc.selectFirst(".film__story, .film__desc")?.text()?.trim()
            ?: Regex(""""description"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
                ?.replace("\\\"", "\"")

        val year = Regex("""<time[^>]*datetime="(\d{4})""").find(html)?.groupValues?.get(1)?.toIntOrNull()

        val tags = doc.select(".film__cats a, .film__info a").map { it.text().trim() }
            .filter { it.isNotBlank() }.distinct()

        val metaType = doc.selectFirst(".film__meta li")?.text() ?: ""
        val isSeries = title.contains("مسلسل") || metaType.contains("مسلسل") || url.contains("الحلقة") || url.contains("%d8%a7%d9%84%d8%ad%d9%84%d9%82%d8%a9")
        val epNum = Regex("الحلقة\\s*(\\d+)").find(title)?.groupValues?.get(1)?.toIntOrNull()

        return if (isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, listOf(
                newEpisode(url) {
                    this.name = title
                    this.episode = epNum
                }
            )) {
                this.posterUrl = poster?.let { fixUrl(it) }
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster?.let { fixUrl(it) }
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
    }

    /** The site hides embed URLs as reversed base64 in data-src attributes. */
    private fun decodeSrc(encoded: String): String? {
        if (encoded.isBlank()) return null
        return try {
            val reversed = encoded.reversed()
            String(Base64.decode(reversed, Base64.DEFAULT), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = try {
            app.get(data, headers = headers, timeout = 30).document
        } catch (_: Exception) {
            return false
        }

        val seen = HashSet<String>()
        var found = 0

        val embedUrls = doc.select("[data-src]").map { it.attr("data-src") }
            .mapNotNull { decodeSrc(it) }
            .filter { it.startsWith("http") }
            .distinct()

        for (embedUrl in embedUrls) {
            if (!seen.add(embedUrl)) continue
            try {
                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                    found++
                    callback(link)
                }
            } catch (_: Exception) {
                // try the next mirror
            }
        }

        return found > 0
    }
}

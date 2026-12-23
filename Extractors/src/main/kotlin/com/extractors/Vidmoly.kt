package com.extractors

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * Custom Vidmoly extractor that tolerates single-quoted JWPlayer source lists
 * (e.g. `[{ "file": 'https://...m3u8' }]`) which crash CloudStream's built-in
 * JwPlayerHelper strict JSON parser.
 */
open class Vidmoly : ExtractorApi() {
    override val name = "Vidmoly"
    override val mainUrl = "https://vidmoly.to"
    override val requiresReferer = true

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    private val packerHeader =
        "eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\\\b'+c.toString(a)+'\\\\b','g'),k[c]);return p}('"
    private val packerSplitEnd = "'.split('|'))"

    private fun unpackPacker(html: String): String? {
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

    private fun normalizeUrl(url: String): String {
        val trimmed = url.trim()
        val base = Regex("""^https?://[^/]+""").find(trimmed)?.value ?: mainUrl
        return when {
            trimmed.contains("/embed-") -> trimmed
            trimmed.contains("/w/") -> {
                val id = trimmed.substringAfter("/w/").substringBefore("/").substringBefore("?")
                "$base/embed-$id.html"
            }
            else -> trimmed
        }
    }

    private fun qualityFromUrl(url: String): Int {
        return when {
            url.contains("2160") || url.contains("4k", true) -> Qualities.P2160.value
            url.contains("1080") -> Qualities.P1080.value
            url.contains("720") -> Qualities.P720.value
            url.contains("480") -> Qualities.P480.value
            url.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val targetUrl = normalizeUrl(url)
        val origin = Regex("""^https?://[^/]+""").find(targetUrl)?.value?.plus("/") ?: "$mainUrl/"
        val html = runCatching {
            app.get(
                targetUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to (referer ?: origin)
                )
            ).text
        }.getOrNull() ?: return emptyList()

        val textToScan = unpackPacker(html) ?: html
        val foundUrls = linkedSetOf<String>()

        // Match both single-quoted and double-quoted file values in JWPlayer sources
        Regex("""["']?file["']?\s*:\s*["'](https?://[^"']+\.(?:m3u8|mp4)[^"']*)["']""")
            .findAll(textToScan)
            .forEach { foundUrls.add(it.groupValues[1]) }

        if (foundUrls.isEmpty()) {
            Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
                .findAll(textToScan)
                .forEach { foundUrls.add(it.value) }
        }

        return foundUrls.map { streamUrl ->
            newExtractorLink(
                name,
                name,
                streamUrl,
                if (streamUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = origin
                this.quality = qualityFromUrl(streamUrl)
            }
        }
    }
}

class VidmolyMe : Vidmoly() {
    override val mainUrl = "https://vidmoly.me"
}

class VidmolyNet : Vidmoly() {
    override val mainUrl = "https://vidmoly.net"
}

class VidmolyBiz : Vidmoly() {
    override val mainUrl = "https://vidmoly.biz"
}

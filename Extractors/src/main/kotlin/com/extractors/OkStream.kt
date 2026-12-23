package com.extractors

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * OkStream extractor.
 * okstream.online rejects cross-domain Referer headers with
 * "Video embed restricted for this domain", so requests are sent without
 * the caller's referer and the packed JWPlayer script is unpacked locally.
 */
open class OkStream : ExtractorApi() {
    override val name = "OkStream"
    override val mainUrl = "https://okstream.online"
    override val requiresReferer = false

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

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val page = runCatching {
            app.get(url, headers = mapOf("User-Agent" to userAgent)).text
        }.getOrNull() ?: return emptyList()

        val unpacked = unpackPacker(page) ?: page
        val origin = Regex("""^https?://[^/]+""").find(url)?.value?.plus("/") ?: "$mainUrl/"

        val streamUrl = Regex("""file\s*:\s*["'](https?://[^"']+\.(?:m3u8|mp4)[^"']*)["']""")
            .find(unpacked)?.groupValues?.get(1)
            ?: Regex("""https?://[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*""").find(unpacked)?.value
            ?: return emptyList()

        return listOf(
            newExtractorLink(
                name,
                name,
                streamUrl,
                if (streamUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = origin
                this.quality = when {
                    streamUrl.contains("2160") || streamUrl.contains("4k", true) -> Qualities.P2160.value
                    streamUrl.contains("1080") -> Qualities.P1080.value
                    streamUrl.contains("720") -> Qualities.P720.value
                    streamUrl.contains("480") -> Qualities.P480.value
                    streamUrl.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
            }
        )
    }
}

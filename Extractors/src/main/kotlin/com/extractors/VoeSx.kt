package com.extractors

import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.Requests

open class VoeSx : ExtractorApi() {
    private val app = Requests()
    override val name = "VoeSx"
    override val mainUrl = "https://voe.sx"
    override val requiresReferer = false

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        var text = app.get(url, headers = headers).text

        // Voe rotates domains through a small JS redirect page
        Regex("""window\.location\.href\s*=\s*['"]([^'"]+)['"]""").find(text)
            ?.groupValues?.get(1)?.let { target ->
                text = try {
                    app.get(target, headers = headers).text
                } catch (_: Exception) {
                    text
                }
            }

        val sources = mutableListOf<ExtractorLink>()

        suspend fun add(source: String, type: ExtractorLinkType) {
            if (source.isBlank() || !source.startsWith("http")) return
            if (sources.any { it.url == source }) return
            sources.add(
                newExtractorLink(
                    if (type == ExtractorLinkType.M3U8) "Voe.sx m3u8" else "Voe.sx mp4",
                    this.name,
                    source,
                    type
                ) {
                    this.referer = mainUrl
                }
            )
        }

        // Old player config: 'hls': '...' / 'mp4': '...'
        Regex("""['"]hls['"]\s*:\s*['"]([^'"]+)['"]""").find(text)?.groupValues?.get(1)
            ?.let { add(it.replace("\\/", "/"), ExtractorLinkType.M3U8) }
        Regex("""['"]mp4['"]\s*:\s*['"]([^'"]+)['"]""").find(text)?.groupValues?.get(1)
            ?.let { add(it.replace("\\/", "/"), ExtractorLinkType.VIDEO) }

        // Generic fallbacks
        val unescaped = text.replace("\\/", "/")
        if (sources.none { it.type == ExtractorLinkType.M3U8 }) {
            Regex("""https?://[^"'\s\\]+\.m3u8[^"'\s\\]*""").find(unescaped)?.value
                ?.let { add(it, ExtractorLinkType.M3U8) }
        }
        if (sources.none { it.type == ExtractorLinkType.VIDEO }) {
            Regex("""https?://[^"'\s\\]+\.mp4[^"'\s\\]*""").find(unescaped)?.value
                ?.let { add(it, ExtractorLinkType.VIDEO) }
        }

        return sources
    }
}

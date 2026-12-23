package com.extractors

import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.Requests

/**
 * Rumble embed extractor.
 *
 * The embed page (https://rumble.com/embed/<id>/) is protected by Cloudflare,
 * so it is fetched through a WebView (CloudflareKiller). The page then hides
 * the media URLs inside a JSON config with escaped slashes.
 */
class Rumble : ExtractorApi() {
    private val app = Requests()
    private val cfKiller = CloudflareKiller()

    override val name = "Rumble"
    override val mainUrl = "https://rumble.com"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val html = try {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
                    "Accept-Language" to "en-US,en;q=0.9"
                ),
                interceptor = cfKiller,
                timeout = 60
            ).text
        } catch (_: Exception) {
            return emptyList()
        }

        val unescaped = html.replace("\\/", "/")
        val sources = mutableListOf<ExtractorLink>()

        // Prefer the clean HLS playlist served by rumble itself
        Regex("""https?://rumble\.com/hls-vod/[^"'\s\\]+\.m3u8""")
            .find(unescaped)?.value?.let { hls ->
                sources.add(
                    newExtractorLink(name, "$name HLS", hls, ExtractorLinkType.M3U8) {
                        this.referer = "https://rumble.com/"
                        this.quality = Qualities.P720.value
                    }
                )
            }

        // Progressive mp4 (first match is usually the full file)
        Regex("""https?://[^"'\s\\]+\.mp4""")
            .find(unescaped)?.value?.let { mp4 ->
                sources.add(
                    newExtractorLink(name, "$name mp4", mp4, ExtractorLinkType.VIDEO) {
                        this.referer = "https://rumble.com/"
                        this.quality = Qualities.Unknown.value
                    }
                )
            }

        return sources
    }
}

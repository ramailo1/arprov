package com.extractors

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Vidara extractor (vidara.to).
 * Calls POST /api/stream with {"filecode": "<id>", "device": "web"} to retrieve
 * the HLS master.m3u8 `streaming_url`.
 */
open class Vidara : ExtractorApi() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.to"
    override val requiresReferer = true

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    private fun extractFileCode(url: String): String? {
        return Regex("""/(?:e|v|d)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: url.substringAfterLast("/").substringBefore("?").takeIf { it.isNotBlank() }
    }

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> {
        val filecode = extractFileCode(url) ?: return emptyList()
        val base = Regex("""^https?://[^/]+""").find(url)?.value ?: mainUrl
        val origin = "$base/"

        val jsonText = runCatching {
            val payload = JSONObject()
                .put("filecode", filecode)
                .put("device", "web")
                .toString()
            app.post(
                "$base/api/stream",
                requestBody = payload.toRequestBody("application/json".toMediaType()),
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Content-Type" to "application/json",
                    "Referer" to url
                )
            ).text
        }.getOrNull() ?: return emptyList()

        val streamUrl = runCatching {
            JSONObject(jsonText).optString("streaming_url").takeIf { it.startsWith("http") }
        }.getOrNull() ?: return emptyList()

        return listOf(
            newExtractorLink(
                name,
                name,
                streamUrl,
                if (streamUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = origin
                this.quality = Qualities.Unknown.value
            }
        )
    }
}

package com.extractors

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.BasePlugin

@CloudstreamPlugin
class ExtractorsPlugin : BasePlugin() {
    override fun load() {
        // تسجيل جميع الاستخراجات الأساسية
        registerExtractorAPI(GoStream())
        registerExtractorAPI(Govad())
        registerExtractorAPI(JWPlayer())
        registerExtractorAPI(LinkBox())
        registerExtractorAPI(Moshahda())
        registerExtractorAPI(MyVid())
        registerExtractorAPI(VidHD())
        registerExtractorAPI(VoeSx())
        registerExtractorAPI(Rumble())
        registerExtractorAPI(Aflamy("https://w.aflamy.pro"))
        registerExtractorAPI(Aflamy("https://w.shadwo.pro"))
        registerExtractorAPI(Aflamy("https://w.dazzwo.pro"))
        registerExtractorAPI(Aflamy("https://w.dazwo.pro"))

        // StreamWish / StreamHG and mirrors
        registerExtractorAPI(StreamWish())
        registerExtractorAPI(StreamHg())
        registerExtractorAPI(WishFast())
        registerExtractorAPI(Hanerix())
        registerExtractorAPI(Vibuxer())
        registerExtractorAPI(HgPlayCdn())
        registerExtractorAPI(HgCloud())
        registerExtractorAPI(HgLink())
        registerExtractorAPI(StrWish())
        registerExtractorAPI(Awish())
        registerExtractorAPI(Dwish())
        registerExtractorAPI(Mwish())
        registerExtractorAPI(SwishSrv())

        // StreamRuby and mirrors
        registerExtractorAPI(StreamRuby())
        registerExtractorAPI(StmRuby())
        registerExtractorAPI(RubyStream())

        // MegaMax and mirrors
        registerExtractorAPI(MegaMax())
        registerExtractorAPI(MegaMaxTo())
        registerExtractorAPI(MegaMaxCc())
        registerExtractorAPI(MegaMaxMe())
        registerExtractorAPI(MegaTukTuk())

        // Vidmoly (handles single-quoted JWPlayer source arrays)
        registerExtractorAPI(Vidmoly())
        registerExtractorAPI(VidmolyMe())
        registerExtractorAPI(VidmolyNet())
        registerExtractorAPI(VidmolyBiz())

        // OkStream (omits cross-domain Referer to avoid domain restriction)
        registerExtractorAPI(OkStream())

        // Vidara (uses /api/stream JSON endpoint)
        registerExtractorAPI(Vidara())
    }
}

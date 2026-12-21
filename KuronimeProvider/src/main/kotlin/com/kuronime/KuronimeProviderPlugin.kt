package com.kuronime

import android.content.Context
import com.lagradost.cloudstream3.extractors.*
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KuronimeProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KuronimeProvider())
        try { registerExtractorAPI(PixelDrain()) } catch (_: Throwable) {}
        try { registerExtractorAPI(Gofile()) } catch (_: Throwable) {}
        try { registerExtractorAPI(Krakenfiles()) } catch (_: Throwable) {}
        try { registerExtractorAPI(Mp4Upload()) } catch (_: Throwable) {}
        try { registerExtractorAPI(Mediafire()) } catch (_: Throwable) {}
        try { registerExtractorAPI(BloggerExtractor()) } catch (_: Throwable) {}
    }
}

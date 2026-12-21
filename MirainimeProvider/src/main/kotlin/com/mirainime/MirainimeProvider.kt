package com.mirainime

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import okhttp3.Interceptor
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MirainimeProvider : MainAPI() {
    override var mainUrl = "https://mirainime.com"
    override var name = "Mirainime"
    override var lang = "id"
    override val hasQuickSearch = true
    override val hasMainPage = true
    override val hasDownloadSupport = true

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    override val mainPage = mainPageOf(
        "home:Episode Terbaru" to "Episode Terbaru",
        "home:Sedang Tren" to "Sedang Tren",
        "home:Rating Tertinggi" to "Rating Tertinggi",
        "$mainUrl/ongoing?page=" to "Sedang Tayang",
        "$mainUrl/anime-list?page=" to "Daftar Anime"
    )

    private val jsonMapper = jacksonObjectMapper()

    private val cloudflareKiller: Interceptor? by lazy {
        runCatching {
            Class.forName("com.lagradost.cloudstream3.network.CloudflareKiller")
                .getDeclaredConstructor()
                .newInstance() as Interceptor
        }.onFailure { Log.w("MirainimeProvider", "CloudflareKiller tidak tersedia: ${it.message}") }
            .getOrNull()
    }

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private fun cfCookieHeader(): String {
        val fromKiller = runCatching {
            val cls = Class.forName("com.lagradost.cloudstream3.network.CloudflareKiller")
            val comp = cls.getField("Companion").get(null)
            @Suppress("UNCHECKED_CAST")
            val map = comp.javaClass.getMethod("getSavedCookies").invoke(comp) as Map<String, Map<String, String>>
            map[java.net.URI(mainUrl).host]
        }.getOrNull()
        val fromWebView = runCatching {
            parseCookieString(CookieManager.getInstance().getCookie(mainUrl) ?: "")
        }.getOrDefault(emptyMap())
        val pairs = (fromKiller ?: emptyMap()) + fromWebView
        return pairs.filterKeys { it.startsWith("cf_") || it.startsWith("__cf") }
            .entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun webViewUserAgent(): String? = runCatching {
        val cls = Class.forName("com.lagradost.cloudstream3.network.WebViewResolver")
        val comp = cls.getField("Companion").get(null)
        comp.javaClass.getMethod("getWebViewUserAgent").invoke(comp) as String?
    }.getOrNull()

    private val smartInterceptor: Interceptor? by lazy {
        val killer = cloudflareKiller
        if (killer == null) null else Interceptor { chain ->
            val req = chain.request()
            if (req.header("X-Requested-With") == "XMLHttpRequest") {
                val b = req.newBuilder()
                val cf = cfCookieHeader()
                if (cf.isNotBlank()) {
                    val merged = listOf(req.header("Cookie").orEmpty(), cf).filter { it.isNotBlank() }
                        .joinToString("; ")
                    b.header("Cookie", merged)
                }
                webViewUserAgent()?.let { b.header("User-Agent", it) }
                chain.proceed(b.build())
            } else {
                killer.intercept(chain)
            }
        }
    }

    private val pageHeaders: Map<String, String>
        get() = mapOf(
            "Referer" to "$mainUrl/",
            "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7"
        )

    private val userCookie = ""

    private fun parseCookieString(raw: String): Map<String, String> =
        raw.split(";").mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i).trim() to it.substring(i + 1).trim()
        }.toMap()

    private fun currentActivity(): Activity? {
        val cls = runCatching { Class.forName("com.lagradost.cloudstream3.CommonActivity") }.getOrNull()
            ?: return null
        runCatching {
            val inst = cls.getField("INSTANCE").get(null)
            (cls.getMethod("getActivity").invoke(inst) as? Activity)?.let { return it }
        }
        runCatching { (cls.getMethod("getActivity").invoke(null) as? Activity)?.let { return it } }
        runCatching {
            val comp = cls.getField("Companion").get(null)
            (comp.javaClass.getMethod("getActivity").invoke(comp) as? Activity)?.let { return it }
        }
        return null
    }

    private val gateStateJs = """
        (function(){try{
          if(document.title&&document.title.indexOf('Just a moment')!==-1)return 'challenge';
          if(typeof window.b2PlayerOptions==='undefined')return 'loading';
          var g=document.getElementById('player-gate');
          if(!g||g.classList.contains('hidden'))return 'open';
          return 'closed';
        }catch(e){return 'error'}})();
    """.trimIndent()

    /**
     * Auto-gate: buka halaman episode di WebView, otomatis klik tombol iklan berulang,
     * blokir popup iklan, tunggu Turnstile. Kalau Turnstile butuh user click, dialog
     * diperbesar agar user bisa lihat & klik checkbox. Setelah pass didapat, dialog
     * menutup sendiri dan cookie sesi dikembalikan.
     *
     * @return cookie (nama -> nilai) sesi yang sudah punya pass, atau null jika dibatalkan/timeout.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun passGateAuto(pageUrl: String): Map<String, String>? {
        val activity = currentActivity() ?: run {
            dbg("Activity tidak ditemukan; dialog gate tidak bisa ditampilkan")
            return null
        }
        val cm = CookieManager.getInstance().also { it.setAcceptCookie(true) }
        val main = Handler(Looper.getMainLooper())
        val wvRef = AtomicReference<WebView?>(null)
        val dlgRef = AtomicReference<AlertDialog?>(null)
        val boxRef = AtomicReference<FrameLayout?>(null)
        val cancelled = AtomicBoolean(false)
        val passUntilRef = AtomicReference(0L)
        val verifyingSinceRef = AtomicReference(0L)
        var promoted = false

        val screenH = activity.resources.displayMetrics.heightPixels
        val smallH = (screenH * 0.30f).toInt()
        val bigH = (screenH * 0.65f).toInt()

        // JS auto-click: klik [data-gate-ad] tiap 2 dtk selama belum granted.
        val autoClickJs = """
            (function(){
                try {
                    var g = document.getElementById('player-gate');
                    if (!g) return 'nopage';
                    if (g.classList.contains('hidden')) return 'open';
                    var u = parseInt(g.dataset.passUntil || '0', 10);
                    if (u > Math.floor(Date.now()/1000)) return 'granted';
                    var b = g.querySelector('[data-gate-ad]');
                    if (!b) return 'nobtn';
                    if (b.disabled) {
                        var s = g.querySelector('[data-gate-status]');
                        return 'disabled:' + (s ? s.textContent : '');
                    }
                    b.click();
                    return 'clicked';
                } catch(e) { return 'err:' + e.message; }
            })();
        """.trimIndent()

        main.post {
            try {
                val wv = WebView(activity)
                wvRef.set(wv)
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(true)
                    webViewUserAgent()?.let { userAgentString = it }
                }
                // Blokir popup iklan agar tidak steal focus
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(
                        view: WebView?, isDialog: Boolean, isUserGesture: Boolean,
                        resultMsg: android.os.Message?
                    ): Boolean = false
                }
                wv.webViewClient = WebViewClient()

                val box = FrameLayout(activity)
                boxRef.set(box)
                box.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, smallH))

                val dlg = AlertDialog.Builder(activity)
                    .setTitle("Menyiapkan pemutaran...")
                    .setView(box)
                    .setNegativeButton("Batal") { d, _ -> cancelled.set(true); d.dismiss() }
                    .setOnCancelListener { cancelled.set(true) }
                    .create()
                dlg.show()
                dlgRef.set(dlg)
                wv.loadUrl(pageUrl)
            } catch (t: Throwable) {
                Log.e("MirainimeProvider", "Gagal membuat dialog gate", t)
                cancelled.set(true)
            }
        }

        var result: Map<String, String>? = null
        val start = System.currentTimeMillis()
        var lastClick = 0L

        while (System.currentTimeMillis() - start < 3 * 60_000L && !cancelled.get()) {
            delay(1200)

            if (System.currentTimeMillis() - lastClick > 2000) {
                lastClick = System.currentTimeMillis()
                main.post {
                    wvRef.get()?.evaluateJavascript(autoClickJs) { raw ->
                        val r = raw?.trim('"') ?: ""
                        when {
                            r == "open" || r == "granted" -> passUntilRef.set(1L)
                            r.startsWith("disabled:Memverifikasi") -> {
                                if (verifyingSinceRef.get() == 0L) {
                                    verifyingSinceRef.set(System.currentTimeMillis())
                                }
                            }
                            else -> verifyingSinceRef.set(0L)
                        }
                    }
                }
            }

            // Kalau stuck "Memverifikasi captcha…" > 4 dtk -> Turnstile butuh user click.
            if (!promoted && verifyingSinceRef.get() > 0L &&
                System.currentTimeMillis() - verifyingSinceRef.get() > 4_000
            ) {
                promoted = true
                main.post {
                    dlgRef.get()?.setTitle("Centang 'Verifikasi Anda adalah manusia'")
                    boxRef.get()?.let { box ->
                        box.layoutParams = box.layoutParams?.also { it.height = bigH }
                        box.requestLayout()
                    }
                    wvRef.get()?.let { wv ->
                        wv.layoutParams = wv.layoutParams?.also { it.height = bigH }
                        wv.requestLayout()
                    }
                    dlgRef.get()?.window?.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT, bigH + 200
                    )
                }
                dbg("Gate promoted -> user perlu klik Turnstile checkbox")
            }

            if (passUntilRef.get() > 0L) {
                cm.flush()
                result = parseCookieString(cm.getCookie(mainUrl) ?: "")
                break
            }
        }

        main.post {
            dlgRef.getAndSet(null)?.let { runCatching { it.dismiss() } }
            wvRef.getAndSet(null)?.apply {
                (parent as? ViewGroup)?.removeView(this)
                stopLoading()
                destroy()
            }
        }
        return result
    }

    @Volatile private var savedSession: Map<String, String> = emptyMap()
    @Volatile private var lastCancelMs = 0L
    private val gateMutex = Mutex()

    // =====================================================================
    // Persistent session: simpan cookie hasil gate ke SharedPreferences
    // supaya setelah CloudStream restart, user tidak perlu gate lagi selama
    // pass 120 menit masih hidup.
    // =====================================================================
    private fun persistSession(cookies: Map<String, String>) {
        val ctx = currentActivity()?.applicationContext ?: return
        val prefs = ctx.getSharedPreferences("mirainime_session", Context.MODE_PRIVATE)
        val json = runCatching { jsonMapper.writeValueAsString(cookies) }.getOrNull() ?: return
        prefs.edit()
            .putString("cookies", json)
            .putLong("saved_at", System.currentTimeMillis())
            .apply()
        dbg("persistSession: saved ${cookies.size} cookies")
    }

    private fun loadPersistedSession(): Map<String, String> {
        val ctx = currentActivity()?.applicationContext ?: return emptyMap()
        val prefs = ctx.getSharedPreferences("mirainime_session", Context.MODE_PRIVATE)
        val savedAt = prefs.getLong("saved_at", 0L)
        // Pass 120 menit -> consider expired at 115 menit (margin)
        if (savedAt == 0L || System.currentTimeMillis() - savedAt > 115 * 60_000L) return emptyMap()
        val json = prefs.getString("cookies", null) ?: return emptyMap()
        return runCatching {
            val node = jsonMapper.readTree(json)
            node.fields().asSequence().associate { it.key to it.value.asText() }
        }.getOrDefault(emptyMap())
    }

    private fun webSessionCookies(): Map<String, String> = runCatching {
        parseCookieString(CookieManager.getInstance().getCookie(mainUrl) ?: "")
            .filterKeys { !it.startsWith("cf_") && !it.startsWith("__cf") }
    }.getOrDefault(emptyMap())

    private fun dbg(msg: String) {
        Log.d("MirainimeProvider", msg)
    }

    private fun String.encodeUri(): String = URLEncoder.encode(this, "UTF-8")

    private suspend fun getDoc(url: String): Document {
        var res = app.get(url, headers = pageHeaders, interceptor = smartInterceptor)
        if (res.code == 403 || res.code == 503) {
            res = app.get(url, headers = pageHeaders, interceptor = smartInterceptor)
        }
        return res.document
    }

    private fun getProperAnimeLink(uri: String): String {
        val clean = uri.substringBefore("?").substringBefore("#")
        return if (clean.contains("/episode/")) {
            fixUrl(clean.substringBefore("/episode/"))
        } else {
            fixUrl(clean)
        }
    }

    private fun cleanTitle(raw: String): String {
        var t = raw.replace(Regex("(?i)^\\s*nonton\\s+"), "")
        t = t.substringBefore(" : ").substringBefore(" - Streaming")
        t = t.replace(Regex("(?i)\\s+sub\\s*indo.*$"), "")
        t = t.replace(Regex("(?i)\\s*[-|]?\\s*mirainime\\s*$"), "")
        return t.trim().ifBlank { "Anime" }
    }

    private fun imgUrl(img: Element?): String? {
        if (img == null) return null
        val candidates = listOf("src", "data-src", "data-lazy-src")
        for (a in candidates) {
            val v = img.attr(a)
            if (v.isNotBlank() && !v.startsWith("data:")) return v
        }
        return null
    }

    // ------------------------------------------------------------------ MAIN PAGE

    private fun Element.toCardResult(): SearchResponse? {
        val href = attr("href")
        if (!href.contains("/anime/") || href.endsWith("/download")) return null
        val img = selectFirst("img")
        val title = selectFirst("p")?.text()?.ifBlank { null }
            ?: selectFirst("h3, h2")?.text()?.ifBlank { null }
            ?: img?.attr("alt")?.ifBlank { null }
            ?: attr("title").ifBlank { null }
            ?: return null
        val epNum = Regex("(?i)\\bEP\\s*(\\d+)").find(text())?.groupValues?.get(1)?.toIntOrNull()
        return newAnimeSearchResponse(title.trim(), getProperAnimeLink(href), TvType.Anime) {
            this.posterUrl = fixUrlNull(imgUrl(img))
            if (epNum != null) addSub(epNum)
        }
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val linkElem = this.selectFirst("a[href*=\"/anime/\"]") ?: return null
        val href = getProperAnimeLink(linkElem.attr("href"))
        val title = this.selectFirst("h3 a, h3, h2")?.text()?.ifBlank { null }
            ?: linkElem.attr("title").ifBlank { null }
            ?: this.selectFirst("img")?.attr("alt")?.ifBlank { null }
            ?: return null
        val posterUrl = imgUrl(this.selectFirst("img"))
        val epNum = Regex("(\\d+)\\s*Episode").find(this.text())?.groupValues?.get(1)?.toIntOrNull()
        return newAnimeSearchResponse(title.trim(), href, TvType.Anime) {
            this.posterUrl = fixUrlNull(posterUrl)
            if (epNum != null) addSub(epNum)
        }
    }

    private fun parseListing(document: Document): List<SearchResponse> {
        val cards = document.select(".ctx-card").mapNotNull { it.toSearchResult() }
        if (cards.isNotEmpty()) return cards.distinctBy { it.url }
        return document.select("a[href*=\"/anime/\"]")
            .mapNotNull { it.toCardResult() }
            .distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data.startsWith("home:")) {
            if (page > 1) {
                return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
            }
            val wanted = request.data.removePrefix("home:")
            val doc = getDoc("$mainUrl/")
            val section = doc.select("section").firstOrNull {
                it.selectFirst("h2")?.text()?.trim().equals(wanted, true)
            }
            val items = (section?.select("a[href*=\"/anime/\"]") ?: emptyList<Element>())
                .mapNotNull { it.toCardResult() }
                .distinctBy { it.url }
            return newHomePageResponse(HomePageList(request.name, items), hasNext = false)
        }

        val doc = getDoc(request.data + page)
        val items = parseListing(doc)
        val pagerLinks = doc.select("a[href*=\"page=\"]")
        val hasNext = items.isNotEmpty() && (
                if (pagerLinks.isEmpty()) true
                else pagerLinks.any { it.attr("href").contains("page=${page + 1}") } ||
                        doc.selectFirst("a[rel=next]") != null
                )
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    // ------------------------------------------------------------------ SEARCH

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        return try {
            val res = app.get(
                "$mainUrl/search/live?q=${query.encodeUri()}",
                headers = pageHeaders + mapOf(
                    "Accept" to "application/json",
                    "X-Requested-With" to "XMLHttpRequest"
                ),
                interceptor = smartInterceptor
            )
            val root = jsonMapper.readTree(res.text)
            val arr: JsonNode = when {
                root.isArray -> root
                root.get("data")?.isArray == true -> root.get("data")
                root.get("results")?.isArray == true -> root.get("results")
                else -> return search(query)
            }
            val out = mutableListOf<SearchResponse>()
            for (item in arr) {
                val title = item.get("title")?.asText()?.ifBlank { null } ?: continue
                val itemUrl = (item.get("url") ?: item.get("episode_url"))?.asText()?.ifBlank { null } ?: continue
                val epNum = item.get("episode_label")?.asText()
                    ?.let { Regex("(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                val poster = item.get("poster")?.asText()
                out.add(
                    newAnimeSearchResponse(title, getProperAnimeLink(itemUrl), TvType.Anime) {
                        this.posterUrl = fixUrlNull(poster)
                        if (epNum != null) addSub(epNum)
                    }
                )
            }
            if (out.isEmpty()) search(query) else out.distinctBy { it.url }
        } catch (e: Exception) {
            search(query)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = getDoc("$mainUrl/anime-list?q=${query.encodeUri()}")
        return parseListing(doc)
    }

    // ------------------------------------------------------------------ LOAD

    private fun extractPlayerOptionsJson(html: String): String? {
        val marker = Regex("window\\.b2PlayerOptions\\s*=\\s*").find(html) ?: return null
        var i = marker.range.last + 1
        while (i < html.length && html[i] != '{') i++
        if (i >= html.length) return null
        val start = i
        var depth = 0
        var inString = false
        var escaped = false
        while (i < html.length) {
            val c = html[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return html.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    override suspend fun load(url: String): LoadResponse {
        val animeUrl = getProperAnimeLink(url)
        val document = getDoc(animeUrl)
        val docHtml = document.html()

        val rawTitle = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?: document.selectFirst("h1, h2")?.text()
            ?: document.title()
        val title = cleanTitle(rawTitle)

        val posterUrl = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst("img[alt*=poster i]")?.attr("src")

        val synopsis = document.selectFirst("[itemprop=description]")?.text()?.ifBlank { null }
            ?: document.selectFirst("meta[name=description]")?.attr("content")

        val genres = document.select("a[href*=\"/genre/\"]").map { it.text().trim() }
            .filter { it.isNotBlank() }.distinct()

        val isOngoing = document.select("span.rounded-full")
            .any { it.text().trim().equals("Ongoing", true) }
        val status = if (isOngoing) ShowStatus.Ongoing else ShowStatus.Completed

        val slug = animeUrl.substringAfter("/anime/").trim('/')
        val episodesList = mutableListOf<Episode>()

        fun parsePlayerOptions(html: String) {
            val jsonString = extractPlayerOptionsJson(html) ?: return
            try {
                val node = jsonMapper.readTree(jsonString)
                val epSlug = node.get("slug")?.asText()?.ifBlank { null } ?: slug
                node.get("episodes")?.forEach { ep ->
                    val epNum = ep.get("episode_number")?.asInt() ?: return@forEach
                    val epTitle = ep.get("title")?.asText()?.ifBlank { null }
                    episodesList.add(
                        newEpisode("$mainUrl/anime/$epSlug/episode/$epNum") {
                            this.name = epTitle ?: "Episode $epNum"
                            this.episode = epNum
                        }
                    )
                }
            } catch (_: Exception) {
            }
        }

        parsePlayerOptions(docHtml)

        if (episodesList.isEmpty()) {
            val firstEpUrl = document.selectFirst("a[href*=\"/episode/\"]")?.attr("href")?.let { fixUrl(it) }
                ?: "$mainUrl/anime/$slug/episode/1"
            try {
                val res = app.get(firstEpUrl, headers = pageHeaders, interceptor = smartInterceptor)
                parsePlayerOptions(res.text)
            } catch (_: Exception) {
            }
        }

        if (episodesList.isEmpty()) {
            document.select("a[href*=\"/episode/\"]").forEach { elem ->
                val epUrl = fixUrl(elem.attr("href"))
                if (epUrl.endsWith("/download")) return@forEach
                val epNum = Regex("/episode/(\\d+)").find(epUrl)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@forEach
                episodesList.add(
                    newEpisode(epUrl) {
                        this.name = "Episode $epNum"
                        this.episode = epNum
                    }
                )
            }
        }

        return newAnimeLoadResponse(title, animeUrl, TvType.Anime) {
            this.posterUrl = fixUrlNull(posterUrl)
            this.plot = synopsis
            this.tags = genres
            this.showStatus = status
            addEpisodes(DubStatus.Subbed, episodesList.distinctBy { it.data }.sortedBy { it.episode ?: 0 })
        }
    }

    // ------------------------------------------------------------------ LOAD LINKS

    private fun qualityFromLabel(label: String?): Int {
        val l = label?.lowercase() ?: return Qualities.Unknown.value
        return when {
            l.contains("2160") || l.contains("4k") -> Qualities.P2160.value
            l.contains("1080") -> Qualities.P1080.value
            l.contains("720") -> Qualities.P720.value
            l.contains("480") -> Qualities.P480.value
            l.contains("360") -> Qualities.P360.value
            l.contains("240") -> Qualities.P240.value
            else -> Qualities.Unknown.value
        }
    }

    private val urlKeys = setOf(
        "url", "src", "file", "link", "source", "stream", "stream_url", "streamurl",
        "hls", "hlsurl", "hls_url", "m3u8", "playlist", "download", "download_url",
        "direct", "direct_url", "video", "video_url", "embed", "embed_url", "mirror", "mirror_url"
    )

    private val ignoreKeys = setOf(
        "poster", "posterurl", "thumbnail", "thumb", "image", "logo", "logourl", "cover",
        "prevurl", "nexturl", "gridurl", "avatar", "banner", "ad_url", "adurl", "share_url",
        "spriteurl"
    )

    private val labelKeys = listOf("resolution", "quality", "label", "res", "size", "name", "title", "server", "host")

    private data class FoundUrl(val url: String, val label: String?, val isSubtitle: Boolean)

    private fun harvestUrls(node: JsonNode?, parentLabel: String?, key: String?, out: MutableList<FoundUrl>) {
        if (node == null || node.isNull) return
        when {
            node.isObject -> {
                val ownLabel = labelKeys.firstNotNullOfOrNull { k ->
                    node.get(k)?.takeIf { it.isTextual || it.isNumber }?.asText()?.ifBlank { null }
                }
                val label = when {
                    ownLabel != null && parentLabel != null && key?.contains("alternate", true) == true ->
                        "$parentLabel (Mirror)"
                    ownLabel != null -> ownLabel
                    else -> parentLabel
                }
                node.fields().forEach { (k, v) -> harvestUrls(v, label, k, out) }
            }
            node.isArray -> {
                val lbl = if (key?.contains("alternate", true) == true && parentLabel != null)
                    "$parentLabel (Mirror)" else parentLabel
                node.forEach { harvestUrls(it, lbl, key, out) }
            }
            node.isTextual -> {
                val k = key?.lowercase() ?: return
                if (k in ignoreKeys) return
                val v = node.asText().trim().replace("\\/", "/")
                if (v.isBlank()) return
                val looksLikeUrl = v.startsWith("http") || v.startsWith("//") ||
                        (v.startsWith("/") && k in urlKeys)
                if (!looksLikeUrl) return
                val lower = v.lowercase().substringBefore("?")
                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                    lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".svg")
                ) return
                val isSub = lower.endsWith(".vtt") || lower.endsWith(".srt") || lower.endsWith(".ass") ||
                        k.contains("subtitle") || k.contains("caption")
                if (isSub || k in urlKeys || k.contains("url") || k.contains("hls") ||
                    lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".mkv")
                ) {
                    val lbl = when {
                        k.contains("hls") || k == "m3u8" -> parentLabel ?: "Auto (HLS)"
                        else -> parentLabel
                    }
                    out.add(FoundUrl(v, lbl, isSub))
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val slugEpMatch = Regex("/anime/([^/?#]+)/episode/(\\d+)").find(data)
            ?: Regex("/embed/([^/?#]+)/(\\d+)").find(data)
            ?: return false
        val urlSlug = slugEpMatch.groupValues[1]
        val epNum = slugEpMatch.groupValues[2].toIntOrNull() ?: 1

        var foundLinks = false
        val addedUrls = mutableSetOf<String>()

        // ---------- Sesi cookie ----------
        val cookieJar = mutableMapOf<String, String>()
        cookieJar.putAll(parseCookieString(userCookie))

        // NEW: kalau savedSession (RAM) kosong, coba load dari SharedPreferences
        // (persist antar restart CloudStream selama pass 120 menit masih hidup).
        if (savedSession.isEmpty()) {
            val persisted = loadPersistedSession()
            if (persisted.isNotEmpty()) {
                savedSession = persisted
                dbg("Loaded persisted session (${persisted.size} cookies)")
            }
        }
        cookieJar.putAll(savedSession)

        fun xsrfFromCookie(): String? =
            cookieJar["XSRF-TOKEN"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }

        fun cookieHeader(): String = cookieJar.entries.joinToString("; ") { "${it.key}=${it.value}" }

        suspend fun sGet(url: String, extra: Map<String, String> = emptyMap()): NiceResponse {
            val res = app.get(
                url,
                headers = pageHeaders + extra,
                cookies = cookieJar.toMap(),
                interceptor = smartInterceptor
            )
            cookieJar.putAll(res.cookies)
            return res
        }

        suspend fun sPostJson(url: String, body: Map<String, Any?>, extra: Map<String, String>): NiceResponse {
            val res = app.post(
                url,
                headers = pageHeaders + extra,
                cookies = cookieJar.toMap(),
                json = body,
                interceptor = smartInterceptor
            )
            cookieJar.putAll(res.cookies)
            return res
        }

        // ---------- Helper link ----------
        fun isHtmlWebpageUrl(url: String): Boolean {
            val clean = url.lowercase().substringBefore("?")
            return clean.endsWith("/download") ||
                    clean.endsWith("/embed") ||
                    clean.contains("mirainime.com/anime/") ||
                    clean.contains("mirainime.com/embed/") ||
                    clean.contains("auctionr.org") ||
                    clean.contains("bauval.org")
        }

        fun isDirectVideoUrl(url: String): Boolean {
            val clean = url.lowercase()
            return clean.contains(".mp4") || clean.contains(".m3u8") ||
                    clean.contains(".mkv") || clean.contains(".webm") ||
                    clean.contains("inline=true") ||
                    clean.contains("/stream/") || clean.contains("/video/") ||
                    clean.contains("suguha") || clean.contains("suzune") ||
                    clean.contains("ichinose") || clean.contains("arianeglenys") ||
                    clean.contains("kurapika") || clean.contains("erisboreas") ||
                    clean.contains("mirainime.com/storage/") ||
                    clean.contains("b2.mirainime") || clean.contains("dl.mirainime") ||
                    clean.contains("stream.mirainime") || clean.contains("my.id")
        }

        suspend fun addDirectLink(label: String, qualityVal: Int, url: String, isHls: Boolean = false) {
            val cleanUrl = fixUrl(if (url.startsWith("//")) "https:$url" else url)
            if (cleanUrl.isBlank() || !cleanUrl.startsWith("http")) return
            if (isHtmlWebpageUrl(cleanUrl)) return
            if (!addedUrls.add(cleanUrl)) return

            val linkType = if (isHls || cleanUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8
            else ExtractorLinkType.VIDEO
            val linkHeaders = mutableMapOf(
                "User-Agent" to userAgent,
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl
            )
            if (cleanUrl.contains("mirainime")) {
                val webCookie = runCatching {
                    val cm = CookieManager.getInstance()
                    cm.getCookie(cleanUrl)?.ifBlank { null } ?: cm.getCookie(mainUrl)?.ifBlank { null }
                }.getOrNull()
                val cookie = webCookie ?: cookieHeader().ifBlank { null }
                if (cookie != null) linkHeaders["Cookie"] = cookie
            }
            dbg("link: $label -> ${cleanUrl.take(120)}")
            callback(
                newExtractorLink(
                    "Mirainime",
                    "Mirainime $label",
                    cleanUrl,
                    linkType
                ) {
                    this.quality = qualityVal
                    this.referer = "$mainUrl/"
                    this.headers = linkHeaders
                }
            )
            foundLinks = true
        }

        suspend fun resolveDownloadLink(href: String): String {
            val fixHref = fixUrl(href)
            if (!fixHref.startsWith("http")) return ""
            val paramRegex = Regex("[?&](?:url|link|target|data|dest|redirect|to)=([^&]+)")
            val paramValue = paramRegex.find(fixHref)?.groupValues?.get(1)
            if (!paramValue.isNullOrBlank()) {
                val decodedUrl = runCatching { URLDecoder.decode(paramValue, "UTF-8") }.getOrDefault(paramValue)
                if (decodedUrl.startsWith("http")) return decodedUrl
                val b64Decoded = runCatching {
                    String(java.util.Base64.getDecoder().decode(decodedUrl), Charsets.UTF_8)
                }.getOrNull()
                if (b64Decoded != null && b64Decoded.startsWith("http")) return b64Decoded
            }
            if (fixHref.contains("mirainime.com") && !isDirectVideoUrl(fixHref)) {
                try {
                    val res = app.get(fixHref, headers = pageHeaders, interceptor = smartInterceptor)
                    if (res.url.isNotBlank() && res.url != fixHref && res.url.startsWith("http")) return res.url
                } catch (_: Exception) {
                }
            }
            return fixHref
        }

        suspend fun processUrl(url: String, label: String?, referer: String) {
            val cleanUrl = fixUrl(if (url.startsWith("//")) "https:$url" else url)
            if (cleanUrl.isBlank() || cleanUrl.contains("javascript:") || !cleanUrl.startsWith("http")) return
            if (addedUrls.contains(cleanUrl) || isHtmlWebpageUrl(cleanUrl)) return
            if (cleanUrl.contains("/themes/", true) ||
                cleanUrl.contains("animethemes.moe", true) ||
                Regex("-(OP|ED)\\d+[a-z]*\\.(webm|mp4)", RegexOption.IGNORE_CASE).containsMatchIn(cleanUrl)
            ) {
                dbg("skip theme (OP/ED): $cleanUrl")
                return
            }
            val lbl = label?.ifBlank { null } ?: "Server"
            val q = qualityFromLabel(lbl).takeIf { it != Qualities.Unknown.value }
                ?: qualityFromLabel(cleanUrl)

            if (isDirectVideoUrl(cleanUrl)) {
                addDirectLink(lbl, q, cleanUrl)
            } else {
                val loaded = runCatching { loadExtractor(cleanUrl, referer, subtitleCallback, callback) }
                    .getOrDefault(false)
                addedUrls.add(cleanUrl)
                if (loaded) foundLinks = true
            }
        }

        var gateRequired = false
        var gatePassedByUser = false

        suspend fun processStreamJson(text: String, referer: String) {
            val trimmed = text.trim()
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return
            val root = runCatching { jsonMapper.readTree(trimmed) }.getOrNull() ?: return

            if (root.get("error")?.asText() == "gate_required") {
                gateRequired = true
                return
            }

            val before = foundLinks
            for (arrName in listOf("stream_urls", "gdriveSources", "sources")) {
                val arr = root.get(arrName)
                if (arr == null || !arr.isArray) continue
                for (src in arr) {
                    val res = src.get("resolution")?.asText()?.ifBlank { null }
                        ?: src.get("quality")?.asText()?.ifBlank { null }
                        ?: src.get("label")?.asText()?.ifBlank { null }
                    val label = res ?: "Server"
                    val q = qualityFromLabel(label)
                    src.get("url")?.asText()?.takeIf { it.isNotBlank() }?.let {
                        addDirectLink(label, q, it)
                    }
                    var idx = 1
                    val alternates = src.get("alternates")
                    if (alternates != null && alternates.isArray) {
                        for (alt in alternates) {
                            val altUrl = if (alt.isTextual) alt.asText() else alt.get("url")?.asText()
                            if (!altUrl.isNullOrBlank()) {
                                addDirectLink("$label Mirror ${idx++}", q, altUrl)
                            }
                        }
                    }
                }
            }

            val hls = (root.get("hlsUrl") ?: root.get("hls_url"))
                ?.takeIf { it.isTextual }?.asText()?.ifBlank { null }
            if (hls != null) addDirectLink("Auto (HLS)", Qualities.Unknown.value, hls, isHls = true)

            (root.get("subtitles") ?: root.get("subtitle"))?.takeIf { it.isArray }?.forEach { sub ->
                val u = sub.get("url")?.asText() ?: sub.get("file")?.asText()
                if (!u.isNullOrBlank()) {
                    val l = sub.get("label")?.asText() ?: sub.get("lang")?.asText() ?: "Indonesia"
                    subtitleCallback(SubtitleFile(l, fixUrl(u)))
                }
            }

            if (foundLinks == before) {
                val found = mutableListOf<FoundUrl>()
                harvestUrls(root, null, null, found)
                for (f in found) {
                    if (f.isSubtitle) subtitleCallback(SubtitleFile(f.label ?: "Indonesia", fixUrl(f.url)))
                    else processUrl(f.url, f.label, referer)
                }
            }
        }

        // ---------- 1. Buka halaman episode (cookie, CSRF, token stream, gerbang) ----------
        val epPageCandidates = listOf(
            "$mainUrl/anime/$urlSlug/episode/$epNum",
            "$mainUrl/anime/$urlSlug-sub-indo/episode/$epNum"
        ).distinct()

        var epPageUrl = epPageCandidates.first()
        var realSlug = urlSlug
        var epId: String? = null
        var csrfToken: String? = null
        var xStreamToken: String? = null
        var mirrorToken: String? = null
        var grantUrl = "$mainUrl/player/gate/ad"
        var passUntil = 0L
        var clicksRequired = 4
        var downloadUrlFromPage: String? = null
        var epDocHtml = ""

        fun parsePage(html: String, doc: Document) {
            csrfToken = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.ifBlank { null }
                ?: Regex("window\\.csrfToken\\s*=\\s*'([^']+)'").find(html)?.groupValues?.get(1)
                ?: csrfToken

            val gate = doc.selectFirst("#player-gate")
            gate?.attr("data-episode-id")?.ifBlank { null }?.let { epId = it }
            gate?.attr("data-grant-url")?.ifBlank { null }?.let { grantUrl = it }
            passUntil = gate?.attr("data-pass-until")?.toLongOrNull() ?: passUntil
            clicksRequired = gate?.attr("data-ad-clicks-required")?.toIntOrNull() ?: clicksRequired
            downloadUrlFromPage = doc.selectFirst("a#download-link")?.attr("href")?.ifBlank { null }
                ?: downloadUrlFromPage

            extractPlayerOptionsJson(html)?.let { json ->
                runCatching {
                    val node = jsonMapper.readTree(json)
                    realSlug = node.get("slug")?.asText()?.ifBlank { null } ?: realSlug
                    if (epId.isNullOrBlank()) epId = node.get("episodeId")?.asText()?.ifBlank { null }
                    val tokens = node.get("streamTokens")
                    val exp = tokens?.get("exp")?.asText()
                    val sig = tokens?.get("sigs")?.get(epNum.toString())?.asText()
                    if (!exp.isNullOrBlank() && !sig.isNullOrBlank()) xStreamToken = "$exp.$sig"
                    mirrorToken = node.get("mirrorToken")?.asText()?.ifBlank { null } ?: mirrorToken
                }
            }
        }

        for (candidate in epPageCandidates) {
            try {
                val res = sGet(candidate)
                dbg("episode page ${res.code} $candidate")
                if (res.code >= 400) continue
                epPageUrl = candidate
                epDocHtml = res.text
                parsePage(epDocHtml, res.document)
                break
            } catch (e: Exception) {
                dbg("episode page error: ${e.message}")
            }
        }

        fun ajaxHeaders(referer: String = epPageUrl): Map<String, String> {
            val h = mutableMapOf(
                "Accept" to "application/json, text/plain, */*",
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to referer
            )
            csrfToken?.let { h["X-CSRF-TOKEN"] = it }
            xsrfFromCookie()?.let { h["X-XSRF-TOKEN"] = it }
            xStreamToken?.let { h["X-Stream-Token"] = it }
            mirrorToken?.let { h["X-Mirror-Token"] = it }
            return h
        }

        Regex("https?:\\\\?/\\\\?/[^\"'\\s<>]+?\\.(?:m3u8|mp4)[^\"'\\s<>]*").findAll(epDocHtml).forEach {
            val u = it.value.replace("\\/", "/")
            if (!isHtmlWebpageUrl(u)) processUrl(u, null, epPageUrl)
        }

        // ---------- 2. Endpoint stream (dipakai pemutar web asli) ----------
        val slugs = listOf(realSlug, urlSlug, "$urlSlug-sub-indo").distinct()

        suspend fun tryStreamEndpoints() {
            val endpoints = buildList {
                slugs.forEach {
                    add("$mainUrl/anime/$it/episode/$epNum/streams")
                    add("$mainUrl/anime/$it/episode/$epNum/json?preflight=1")
                }
            }.distinct()
            for (endpoint in endpoints) {
                try {
                    val res = sGet(endpoint, ajaxHeaders())
                    dbg("GET ${res.code} $endpoint")
                    if (res.code == 401 || res.code == 403) {
                        val body = res.text.replace(Regex("\\s+"), " ").take(220)
                        dbg("  body: $body | server=${res.headers["server"]} cookies=${cookieJar.keys}")
                        gateRequired = true
                        if (gatePassedByUser) continue else break
                    }
                    if (res.code < 400) processStreamJson(res.text, epPageUrl)
                } catch (e: Exception) {
                    dbg("endpoint error $endpoint: ${e.message}")
                }
                if (foundLinks) break
            }
        }

        suspend fun refreshWithSession() {
            runCatching {
                val fresh = sGet(epPageUrl)
                if (fresh.code < 400) {
                    epDocHtml = fresh.text
                    parsePage(epDocHtml, fresh.document)
                }
                dbg("pass-until=$passUntil sekarang=${System.currentTimeMillis() / 1000} cookies=${cookieJar.keys}")
            }
        }

        tryStreamEndpoints()

        if (!foundLinks && gateRequired) {
            gateMutex.withLock {
                // Langkah 1: WebView mungkin sudah punya sesi yang lolos gerbang.
                cookieJar.putAll(webSessionCookies())
                gateRequired = false
                gatePassedByUser = true
                refreshWithSession()
                tryStreamEndpoints()

                // Langkah 2: auto-gate (klik iklan otomatis; Turnstile tetap butuh user click).
                val recentlyCancelled = System.currentTimeMillis() - lastCancelMs < 60_000L
                if (!foundLinks && gateRequired && !recentlyCancelled) {
                    dbg("Pass tidak ada/kedaluwarsa -> auto-gate attempt")
                    val cookies = passGateAuto(epPageUrl)
                    if (cookies == null) {
                        lastCancelMs = System.currentTimeMillis()
                    } else {
                        cookies.filterKeys { !it.startsWith("cf_") && !it.startsWith("__cf") }
                            .forEach { (k, v) -> cookieJar[k] = v }
                        gateRequired = false
                        refreshWithSession()
                        tryStreamEndpoints()
                    }
                }
            }
        }

        // Simpan sesi yang terbukti berhasil untuk pemutaran berikutnya.
        if (foundLinks) {
            savedSession = cookieJar.filterKeys { !it.startsWith("cf_") && !it.startsWith("__cf") }.toMap()
            persistSession(savedSession)
            dbg("Session saved (${savedSession.size} cookies)")
        } else if (gateRequired) {
            savedSession = emptyMap()
        }

        if (!foundLinks && (gateRequired || passUntil <= System.currentTimeMillis() / 1000)) {
            dbg(
                "Gerbang iklan belum terbuka (dibatalkan/timeout). Putar lagi lalu selesaikan gerbang di dialog."
            )
        }

        // ---------- 4. Halaman embed (/embed/slug/ep) ----------
        if (!foundLinks && !gateRequired) {
            val embedUrls = slugs.map { "$mainUrl/embed/$it/$epNum" }.distinct()
            for (embedUrl in embedUrls) {
                try {
                    val res = sGet(embedUrl, mapOf("Referer" to epPageUrl))
                    if (res.code >= 400) continue
                    val embedHtml = res.text
                    val embedDoc = res.document

                    val jsonUrl = Regex("jsonUrl[\"']?\\s*:\\s*[\"']([^\"']+)[\"']").find(embedHtml)
                        ?.groupValues?.get(1)?.replace("\\/", "/")
                    val token = Regex("streamToken[\"']?\\s*:\\s*[\"']([^\"']+)[\"']").find(embedHtml)
                        ?.groupValues?.get(1)
                    if (!jsonUrl.isNullOrBlank()) {
                        val h = ajaxHeaders(embedUrl).toMutableMap()
                        token?.let { h["X-Stream-Token"] = it }
                        try {
                            val jr = sGet(fixUrl(jsonUrl), h)
                            if (jr.code < 400) processStreamJson(jr.text, embedUrl)
                        } catch (_: Exception) {
                        }
                    }

                    extractPlayerOptionsJson(embedHtml)?.let { processStreamJson(it, embedUrl) }

                    for (elem in embedDoc.select("video[src], video source[src], source[src], iframe[src], [data-src]")) {
                        val src = elem.attr("src").ifBlank { elem.attr("data-src") }
                        if (src.isBlank() || src.contains("about:blank")) continue
                        val size = elem.attr("size").ifBlank { elem.attr("data-size") }
                            .ifBlank { elem.attr("label") }.ifBlank { elem.attr("data-quality") }
                        processUrl(src, size.ifBlank { null }?.let { if (it.all(Char::isDigit)) "${it}p" else it }, embedUrl)
                    }

                    Regex("https?:\\\\?/\\\\?/[^\"'\\s<>]+?\\.(?:m3u8|mp4)[^\"'\\s<>]*").findAll(embedHtml).forEach {
                        processUrl(it.value.replace("\\/", "/"), null, embedUrl)
                    }

                    if (foundLinks) break
                } catch (_: Exception) {
                }
            }
        }

        // ---------- 5. Halaman download ----------
        if (!foundLinks && !gateRequired) {
            val downloadUrls = (listOfNotNull(downloadUrlFromPage) +
                    slugs.map { "$mainUrl/anime/$it/episode/$epNum/download" }).distinct()
            for (dlUrl in downloadUrls) {
                try {
                    val res = sGet(dlUrl, mapOf("Referer" to epPageUrl))
                    if (res.code >= 400) continue
                    for (link in res.document.select("a[href]")) {
                        val rawHref = link.attr("href").trim()
                        if (rawHref.isBlank() || rawHref.contains("javascript:")) continue
                        val href = fixUrl(rawHref)
                        if (!href.startsWith("http") || href == dlUrl) continue

                        val resolvedUrl = resolveDownloadLink(href)
                        if (resolvedUrl.isBlank() || isHtmlWebpageUrl(resolvedUrl)) continue

                        val combinedText = "${link.text()} ${link.parent()?.text() ?: ""}"
                        val label = Regex("(\\d{3,4})p?").find(combinedText)?.groupValues?.get(1)?.let { "${it}p" }
                            ?: link.text().ifBlank { "Download" }

                        processUrl(resolvedUrl, label, dlUrl)
                    }
                    if (foundLinks) break
                } catch (_: Exception) {
                }
            }
        }

        return foundLinks
    }
}

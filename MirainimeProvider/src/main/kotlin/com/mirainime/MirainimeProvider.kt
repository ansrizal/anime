package com.mirainime

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay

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

    // ==================================================================
    // AUTO-SOLVE GERBANG IKLAN (baru)
    // ==================================================================

    /**
     * Auto-solve gerbang iklan lewat WebView kecil:
     * 1. Load halaman episode (mewarisi session/cookie)
     * 2. Render Turnstile sendiri (sitekey sama dengan situs)
     * 3. Tap native ke checkbox Turnstile bila perlu
     * 4. Setelah token didapat, POST 4x ke /player/gate/ad (same-origin)
     * 5. Server balas granted=true -> pass 120 menit
     *
     * Return: map cookie sesi jika sukses, null jika gagal/timeout.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun solveGateInWebView(epPageUrl: String): Map<String, String>? {
        val activity = currentActivity()
        if (activity == null) {
            dbg("solveGateInWebView: activity tidak tersedia")
            return null
        }
        val main = Handler(Looper.getMainLooper())
        val cm = CookieManager.getInstance().also { it.setAcceptCookie(true) }
        val wvRef = AtomicReference<WebView?>(null)
        val dlgRef = AtomicReference<AlertDialog?>(null)
        val state = AtomicReference("pending")   // pending | done | failed

        main.post {
            try {
                val wv = WebView(activity)
                wvRef.set(wv)
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(true)
                    useWideViewPort = false
                    loadWithOverviewMode = false
                    userAgentString = webViewUserAgent() ?: userAgent
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        view?.evaluateJavascript(turnstileAndGrantJs(), null)
                    }
                }

                val box = FrameLayout(activity)
                val w = (activity.resources.displayMetrics.widthPixels * 0.7f).toInt()
                val h = (activity.resources.displayMetrics.heightPixels * 0.55f).toInt()
                box.addView(wv, FrameLayout.LayoutParams(w, h))

                val dlg = AlertDialog.Builder(activity)
                    .setTitle("Memeriksa keamanan otomatis…")
                    .setView(box)
                    .setCancelable(false)
                    .create()
                dlg.show()
                dlgRef.set(dlg)
                wv.loadUrl(epPageUrl)
            } catch (t: Throwable) {
                Log.e("MirainimeProvider", "solveGateInWebView create failed", t)
                state.set("failed")
            }
        }

        val start = System.currentTimeMillis()
        var lastTapAt = 0L
        var consecutiveTimeouts = 0

        while (System.currentTimeMillis() - start < 90_000L && state.get() == "pending") {
            delay(1500)

            val resRef = AtomicReference<String?>(null)
            val latch = CountDownLatch(1)
            main.post {
                val wv = wvRef.get()
                if (wv == null) {
                    latch.countDown()
                    return@post
                }
                try {
                    wv.evaluateJavascript(
                        "(function(){ return JSON.stringify(window.__miraGate || {}); })()"
                    ) { r -> resRef.set(r); latch.countDown() }
                } catch (t: Throwable) {
                    latch.countDown()
                }
            }

            if (!latch.await(2, TimeUnit.SECONDS)) {
                consecutiveTimeouts++
                if (consecutiveTimeouts >= 5) {
                    dbg("solveGateInWebView: JS tidak respons -> abort")
                    state.set("failed")
                }
                continue
            }
            consecutiveTimeouts = 0

            val raw = resRef.get() ?: continue
            val jsonStr = runCatching {
                raw.trim('"').replace("\\\"", "\"")
            }.getOrNull() ?: continue
            val node = runCatching { jsonMapper.readTree(jsonStr) }.getOrNull() ?: continue

            when (node.get("state")?.asText()) {
                "done"   -> { dbg("solveGateInWebView: grant sukses"); state.set("done") }
                "failed" -> { dbg("solveGateInWebView: grant gagal");  state.set("failed") }
            }

            if (state.get() == "pending" && System.currentTimeMillis() - lastTapAt > 2500) {
                lastTapAt = System.currentTimeMillis()
                main.post { wvRef.get()?.let { tryClickTurnstileCheckbox(it) } }
            }
        }

        cm.flush()
        val cookies = parseCookieString(cm.getCookie(mainUrl) ?: "")

        main.post {
            dlgRef.getAndSet(null)?.let { runCatching { it.dismiss() } }
            wvRef.getAndSet(null)?.apply {
                (parent as? ViewGroup)?.removeView(this)
                stopLoading()
                destroy()
            }
        }

        return if (state.get() == "done") cookies else null
    }

    /** JS yang diinjeksi: render Turnstile lalu POST 4x ke /player/gate/ad. */
    private fun turnstileAndGrantJs(): String = """
        (function(){
          if (window.__miraGate) return;
          window.__miraGate = {state: 'pending', token: '', passUntil: 0};

          function getCsrf() {
            return (window.csrfToken) ||
              (document.querySelector('meta[name=csrf-token]') || {}).content || '';
          }
          function getEpId() {
            var o = window.b2PlayerOptions;
            if (o && o.episodeId) return o.episodeId;
            var g = document.getElementById('player-gate');
            return (g && g.dataset && g.dataset.episodeId) || '';
          }

          async function doGrant(token) {
            try {
              var csrf = getCsrf(), epId = getEpId();
              if (!csrf || !epId) { window.__miraGate.state = 'failed'; return; }

              async function post(tok) {
                try {
                  var res = await fetch('/player/gate/ad', {
                    method: 'POST',
                    headers: {
                      'Content-Type': 'application/json',
                      'Accept': 'application/json',
                      'X-CSRF-TOKEN': csrf,
                      'X-Requested-With': 'XMLHttpRequest'
                    },
                    credentials: 'same-origin',
                    body: JSON.stringify({episode_id: epId, 'cf-turnstile-response': tok})
                  });
                  return await res.json();
                } catch(e) { return null; }
              }

              // POST #1 dengan token
              var d = await post(token);
              if (d && d.ok && d.granted) {
                window.__miraGate.state = 'done';
                window.__miraGate.passUntil = d.pass_until || 0;
                return;
              }
              // POST #2-4 tanpa token (server ingat captcha_verified)
              if (d && d.ok) {
                for (var i = 0; i < 3; i++) {
                  await new Promise(function(r){ setTimeout(r, 400); });
                  d = await post('');
                  if (d && d.ok && d.granted) {
                    window.__miraGate.state = 'done';
                    window.__miraGate.passUntil = d.pass_until || 0;
                    return;
                  }
                }
              }
              window.__miraGate.state = 'failed';
            } catch(e) { window.__miraGate.state = 'failed'; }
          }

          function tryRender() {
            if (!window.turnstile || typeof window.turnstile.render !== 'function') {
              setTimeout(tryRender, 500); return;
            }
            var el = document.getElementById('player-gate-turnstile');
            if (!el) { setTimeout(tryRender, 500); return; }

            try {
              var wid = window.turnstile.render(el, {
                sitekey: '0x4AAAAAADjDMxQAEaM9kn02',
                action: 'player_gate',
                theme: 'dark',
                size: 'flexible',
                callback: function(token) {
                  if (token && window.__miraGate.state === 'pending' && !window.__miraGate.token) {
                    window.__miraGate.token = token;
                    doGrant(token);
                  }
                }
              });
              window.__miraGate.widgetId = wid;
              var poll = setInterval(function(){
                try {
                  var t = window.turnstile.getResponse(wid);
                  if (t && window.__miraGate.state === 'pending' && !window.__miraGate.token) {
                    clearInterval(poll);
                    window.__miraGate.token = t;
                    doGrant(t);
                  }
                } catch(e) {}
              }, 1000);
            } catch(e) {
              setTimeout(tryRender, 1000);
            }
          }
          tryRender();
        })();
    """.trimIndent()

    /** Kirim tap native ke iframe Turnstile (checkbox) agar dianggap klik asli. */
    private fun tryClickTurnstileCheckbox(wv: WebView) {
        val js = """
            (function(){
              var iframes = document.querySelectorAll('iframe[src*="challenges.cloudflare.com"]');
              for (var i = 0; i < iframes.length; i++) {
                var r = iframes[i].getBoundingClientRect();
                if (r.width > 20 && r.height > 20) {
                  return JSON.stringify({x: r.left + 30, y: r.top + r.height/2});
                }
              }
              return 'null';
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { raw ->
            val s = raw?.trim('"')?.replace("\\\"", "\"") ?: return@evaluateJavascript
            if (s == "null") return@evaluateJavascript
            val m = Regex("\"x\":([0-9.]+),\"y\":([0-9.]+)").find(s) ?: return@evaluateJavascript
            val x = m.groupValues[1].toFloat()
            val y = m.groupValues[2].toFloat()
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
            val up   = android.view.MotionEvent.obtain(t, t + 80, android.view.MotionEvent.ACTION_UP, x, y, 0)
            wv.dispatchTouchEvent(down)
            wv.postDelayed({ wv.dispatchTouchEvent(up) }, 80)
        }
    }

    /** Fallback manual: dialog WebView besar untuk pengguna (kode lama). */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun passGateWithUser(pageUrl: String): Map<String, String>? {
        val activity = currentActivity()
        if (activity == null) {
            dbg("Activity CloudStream tidak ditemukan; dialog gerbang tidak bisa ditampilkan")
            return null
        }
        val cm = CookieManager.getInstance().also { it.setAcceptCookie(true) }
        val main = Handler(Looper.getMainLooper())
        val wvRef = AtomicReference<WebView?>(null)
        val dlgRef = AtomicReference<AlertDialog?>(null)
        val cancelled = AtomicBoolean(false)
        val state = AtomicReference("")

        main.post {
            try {
                val wv = WebView(activity)
                wvRef.set(wv)
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(true)
                    webViewUserAgent()?.let { userAgentString = it }
                }
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(
                        view: WebView?, isDialog: Boolean, isUserGesture: Boolean,
                        resultMsg: android.os.Message?
                    ): Boolean {
                        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                        val popup = WebView(activity)
                        popup.webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                v: WebView?, r: WebResourceRequest?
                            ): WebResourceResponse =
                                WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        transport.webView = popup
                        resultMsg.sendToTarget()
                        return true
                    }
                }
                wv.webViewClient = WebViewClient()

                val box = FrameLayout(activity)
                val h = (activity.resources.displayMetrics.heightPixels * 0.7f).toInt()
                box.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
                val dlg = AlertDialog.Builder(activity)
                    .setTitle("Lewati gerbang iklan, video akan diputar otomatis")
                    .setView(box)
                    .setNegativeButton("Batal") { d, _ -> cancelled.set(true); d.dismiss() }
                    .setOnCancelListener { cancelled.set(true) }
                    .create()
                dlg.show()
                dlgRef.set(dlg)
                wv.loadUrl(pageUrl)
            } catch (t: Throwable) {
                Log.e("MirainimeProvider", "Gagal membuat dialog gerbang", t)
                cancelled.set(true)
            }
        }

        var result: Map<String, String>? = null
        val start = System.currentTimeMillis()
        var last = ""
        while (System.currentTimeMillis() - start < 5 * 60_000L && !cancelled.get()) {
            delay(1000)
            main.post {
                wvRef.get()?.evaluateJavascript(gateStateJs) { r -> state.set(r?.trim('"') ?: "") }
            }
            val st = state.get()
            if (st != last) { last = st; dbg("gerbang: $st") }
            if (st == "open") {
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

        val cookieJar = mutableMapOf<String, String>()
        cookieJar.putAll(parseCookieString(userCookie))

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

        tryStreamEndpoints()

        // ============ AUTO-SOLVE GERBANG ============
        if (!foundLinks && gateRequired) {
            dbg("Gerbang iklan tertutup -> auto-solve via WebView")

            val cm = CookieManager.getInstance()
            cookieJar.forEach { (k, v) ->
                runCatching { cm.setCookie(epPageUrl, "$k=$v") }
            }
            runCatching { cm.flush() }

            var cookies = solveGateInWebView(epPageUrl)
            if (cookies == null) {
                dbg("Auto-solve gagal -> fallback ke dialog manual")
                cookies = passGateWithUser(epPageUrl)
            }

            if (cookies != null) {
                cookies.filterKeys { !it.startsWith("cf_") && !it.startsWith("__cf") }
                    .forEach { (k, v) -> cookieJar[k] = v }
                gateRequired = false
                gatePassedByUser = true

                runCatching {
                    val fresh = sGet(epPageUrl)
                    dbg("episode page (sesudah gerbang) ${fresh.code} cookies=${cookieJar.keys}")
                    if (fresh.code < 400) {
                        epDocHtml = fresh.text
                        parsePage(epDocHtml, fresh.document)
                        dbg("pass-until=$passUntil sekarang=${System.currentTimeMillis() / 1000} stream-token=${xStreamToken?.take(18)}")
                    }
                }
                tryStreamEndpoints()
            }
        }

        if (!foundLinks && (gateRequired || passUntil <= System.currentTimeMillis() / 1000)) {
            dbg("Gerbang iklan belum terbuka (dibatalkan/timeout).")
        }

        // Halaman embed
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

        // Halaman download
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

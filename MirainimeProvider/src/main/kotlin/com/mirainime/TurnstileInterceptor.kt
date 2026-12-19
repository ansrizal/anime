package com.mirainime

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Message
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Interceptor yang membuat OkHttp dan WebView memakai SATU sesi cookie yang sama
 * (CookieManager Android). Ini penting karena:
 *  - cf_clearance diterbitkan untuk WebView,
 *  - izin "gerbang iklan" disimpan di sesi server (cookie mirainime-session),
 *  - stream hanya dilayani kalau request memakai sesi yang sudah diberi izin.
 */
class TurnstileInterceptor(
    @Suppress("unused") private val sessionCookie: String = "mirainime-session"
) : Interceptor {

    companion object {
        private const val TAG = "MirainimeTurnstile"
        private const val SOLVE_TIMEOUT_MS = 25_000L
        private const val NO_CF_FALLBACK_MS = 12_000L
        private const val RESOLVE_COOLDOWN_MS = 60_000L
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        // Hanya satu WebView penyelesai tantangan pada satu waktu.
        private val solveLock = Any()
        private val lastSolved = ConcurrentHashMap<String, Long>()

        private val GATE_JS = """
            (function() {
                try {
                    if (document.title && document.title.indexOf('Just a moment') !== -1) return 'challenge';
                    var gate = document.getElementById('player-gate');
                    if (!gate || gate.classList.contains('hidden')) return 'hidden';
                    var adBtn = gate.querySelector('[data-gate-ad]');
                    var st = gate.querySelector('[data-gate-status]');
                    var ts = document.querySelector('iframe[src*="challenges.cloudflare.com"]') ? 'iframe'
                           : (document.querySelector('.cf-turnstile') ? 'div' : 'none');
                    var info = 'waiting|btn=' + (adBtn ? (adBtn.disabled ? 'disabled' : 'enabled') : 'none')
                        + '|status=' + (st ? (st.textContent || '').trim().substring(0, 80) : '')
                        + '|turnstile=' + ts + '|vis=' + document.visibilityState;
                    if (adBtn && !adBtn.disabled) { adBtn.click(); }
                    return info;
                } catch (e) { return 'error|' + e; }
            })();
        """.trimIndent()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val domainUrl = "${original.url.scheme}://${original.url.host}"

        val cm = try {
            CookieManager.getInstance().also { it.setAcceptCookie(true) }
        } catch (_: Throwable) {
            return chain.proceed(original)
        }

        // POST dan lainnya: cukup sinkronkan cookie, tidak perlu WebView.
        if (original.method != "GET") return proceedSynced(chain, original, cm, domainUrl)

        val first = proceedSynced(chain, original, cm, domainUrl)
        if (first.code != 401 && first.code != 403 && first.code != 503) return first

        val loadUrl = pageToLoad(original.url.toString())
        val now = System.currentTimeMillis()
        if (now - (lastSolved[loadUrl] ?: 0L) < RESOLVE_COOLDOWN_MS) return first

        val context = appContext() ?: return first
        first.close()

        val ua = original.header("User-Agent") ?: DEFAULT_UA
        val ok = synchronized(solveLock) {
            solveInWebView(context, cm, domainUrl, loadUrl, ua)
        }
        lastSolved[loadUrl] = System.currentTimeMillis()
        Log.d(TAG, "WebView solve ok=$ok untuk $loadUrl")

        return proceedSynced(
            chain,
            original.newBuilder().header("User-Agent", ua).build(),
            cm,
            domainUrl
        )
    }

    // ------------------------------------------------------------------

    private fun proceedSynced(
        chain: Interceptor.Chain,
        req: Request,
        cm: CookieManager,
        domainUrl: String
    ): Response {
        val merged = mergeCookies(req.header("Cookie"), cm.getCookie(domainUrl))
        val builder = req.newBuilder()
        if (merged != null) builder.header("Cookie", merged)
        val resp = chain.proceed(builder.build())
        // Simpan Set-Cookie ke CookieManager agar WebView & OkHttp tetap satu sesi.
        resp.headers("Set-Cookie").forEach { runCatching { cm.setCookie(domainUrl, it) } }
        return resp
    }

    /** Cookie dari CookieManager (paling baru) menimpa cookie yang dikirim request. */
    private fun mergeCookies(requestCookie: String?, webCookie: String?): String? {
        val map = LinkedHashMap<String, String>()
        fun parse(raw: String?) {
            raw?.split(";")?.forEach { part ->
                val i = part.indexOf('=')
                if (i > 0) map[part.substring(0, i).trim()] = part.substring(i + 1).trim()
            }
        }
        parse(requestCookie)
        parse(webCookie)
        return if (map.isEmpty()) null else map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun pageToLoad(url: String): String =
        if (url.contains("/json") || url.contains("/streams") || url.contains("/download")) {
            url.substringBefore("/json").substringBefore("/streams").substringBefore("/download")
        } else url

    private fun appContext(): Context? = try {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun solveInWebView(
        context: Context,
        cm: CookieManager,
        domainUrl: String,
        loadUrl: String,
        userAgent: String
    ): Boolean {
        val handler = Handler(Looper.getMainLooper())
        val webViewRef = AtomicReference<WebView?>(null)
        val popups = CopyOnWriteArrayList<WebView>()
        val pageLoaded = AtomicBoolean(false)
        val gateState = AtomicReference("")

        handler.post {
            try {
                val wv = WebView(context)
                webViewRef.set(wv)
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(true)
                    userAgentString = userAgent
                }
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                        Log.d(TAG, "console: ${m.message()} (${m.sourceId().substringAfterLast('/')}:${m.lineNumber()})")
                        return true
                    }

                    // Tombol iklan biasanya memanggil window.open(); jika diblokir, situs tidak menghitung klik.
                    // Beri jendela kosong (tanpa memuat iklan) supaya window.open() "berhasil".
                    override fun onCreateWindow(
                        view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
                    ): Boolean {
                        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                        val popup = WebView(context)
                        popup.settings.javaScriptEnabled = true
                        popup.webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                v: WebView?, r: WebResourceRequest?
                            ): WebResourceResponse =
                                WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        popups.add(popup)
                        Log.d(TAG, "window.open() ditangkap (popup iklan diblokir)")
                        transport.webView = popup
                        resultMsg.sendToTarget()
                        return true
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        cm.flush()
                        pageLoaded.set(true)
                        Log.d(TAG, "onPageFinished: $url")
                    }

                    override fun onReceivedHttpError(
                        view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?
                    ) {
                        if (request?.isForMainFrame == true) {
                            Log.d(TAG, "main frame HTTP ${errorResponse?.statusCode} ${request.url}")
                        }
                    }
                }
                // Beri ukuran & status "resumed" agar Turnstile/JS situs menganggap halaman terlihat.
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
                )
                wv.layout(0, 0, 1080, 1920)
                wv.onResume()
                wv.resumeTimers()
                wv.loadUrl(loadUrl)
            } catch (t: Throwable) {
                Log.e(TAG, "Gagal membuat WebView", t)
            }
        }

        val start = System.currentTimeMillis()
        var hiddenStreak = 0
        var lastLogged = ""
        var ok = false

        while (System.currentTimeMillis() - start < SOLVE_TIMEOUT_MS) {
            Thread.sleep(500)

            if (pageLoaded.get()) {
                handler.post {
                    webViewRef.get()?.evaluateJavascript(GATE_JS) { r ->
                        gateState.set(r?.trim('"') ?: "")
                    }
                }
            }
            cm.flush()

            val raw = gateState.get()
            if (raw != lastLogged) {
                lastLogged = raw
                Log.d(TAG, "gate state: $raw")
            }
            val key = raw.substringBefore('|')

            val cookies = cm.getCookie(domainUrl) ?: ""
            val elapsed = System.currentTimeMillis() - start
            val hasClearance = cookies.contains("cf_clearance")
            val noCfFallback = elapsed >= NO_CF_FALLBACK_MS

            if (pageLoaded.get() && key == "hidden") hiddenStreak++ else hiddenStreak = 0
            if (hiddenStreak >= 2 && (hasClearance || noCfFallback)) {
                ok = true
                break
            }
        }

        handler.post {
            webViewRef.getAndSet(null)?.apply {
                stopLoading()
                destroy()
            }
            popups.forEach { runCatching { it.destroy() } }
            popups.clear()
        }
        cm.flush()
        return ok
    }
}

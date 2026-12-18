package com.mirainime

import android.annotation.SuppressLint
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.atomic.AtomicReference

class TurnstileInterceptor(private val targetCookie: String = "mirainime-session") : Interceptor {

    @SuppressLint("SetJavaScriptEnabled", "WebViewClientOnReceivedSslError")
    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val url = originalRequest.url.toString()
        val domainUrl = "${originalRequest.url.scheme}://${originalRequest.url.host}"
        val cookieManager = CookieManager.getInstance()

        cookieManager.setAcceptCookie(true)

        val existingCookies = cookieManager.getCookie(domainUrl) ?: ""

        val initialResponse = chain.proceed(
            originalRequest.newBuilder()
                .apply {
                    if (existingCookies.isNotBlank()) {
                        header("Cookie", existingCookies)
                    }
                }
                .build()
        )

        // Return if not 403/401 gate_required
        if (initialResponse.code != 403 && initialResponse.code != 401 && initialResponse.code != 503) {
            return initialResponse
        }
        initialResponse.close()

        @Suppress("PrivateApi")
        val context = (try {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? android.content.Context
        } catch (_: Throwable) {
            null
        }) ?: return chain.proceed(originalRequest)

        val handler = Handler(Looper.getMainLooper())
        val userAgentRef = AtomicReference(
            originalRequest.header("User-Agent")
                ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        )
        val webViewRef = AtomicReference<WebView?>(null)

        val loadUrl = if (url.contains("/json") || url.contains("/streams") || url.contains("/download")) {
            url.substringBefore("/json").substringBefore("/streams").substringBefore("/download")
        } else {
            url
        }

        handler.post {
            val wv = WebView(context)
            webViewRef.set(wv)
            cookieManager.setAcceptThirdPartyCookies(wv, true)

            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                userAgentString = userAgentRef.get()
            }

            wv.webViewClient = object : WebViewClient() {
                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    handler?.proceed()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    cookieManager.flush()
                    // Auto-click player-gate ad button to trigger Turnstile verification
                    view?.evaluateJavascript(
                        """
                        (function() {
                            var gate = document.getElementById('player-gate');
                            if (!gate || gate.classList.contains('hidden')) return;
                            var adBtn = gate.querySelector('[data-gate-ad]');
                            if (adBtn && !adBtn.disabled) {
                                adBtn.click();
                            }
                        })();
                        """.trimIndent(), null
                    )
                }
            }
            wv.loadUrl(loadUrl)
        }

        repeat(20) { // Poll up to 10 seconds
            Thread.sleep(500)
            handler.post {
                webViewRef.get()?.evaluateJavascript(
                    """
                    (function() {
                        var gate = document.getElementById('player-gate');
                        if (!gate || gate.classList.contains('hidden')) return 'hidden';
                        var adBtn = gate.querySelector('[data-gate-ad]');
                        var statusEl = gate.querySelector('[data-gate-status]');
                        var statusText = statusEl ? statusEl.textContent : '';
                        if (adBtn && !adBtn.disabled) {
                            adBtn.click();
                        }
                        return 'waiting';
                    })();
                    """.trimIndent(), null
                )
            }
            cookieManager.flush()
            val cookies = cookieManager.getCookie(domainUrl) ?: ""
            if (cookies.contains("mirainime-session") || cookies.contains("laravel_session")) {
                // Keep checking until cookies synced
            }
        }

        handler.post {
            webViewRef.getAndSet(null)?.apply {
                stopLoading()
                destroy()
            }
        }

        val finalCookies = cookieManager.getCookie(domainUrl) ?: ""
        return chain.proceed(
            originalRequest.newBuilder()
                .apply {
                    if (finalCookies.isNotBlank()) {
                        header("Cookie", finalCookies)
                    }
                }
                .header("User-Agent", userAgentRef.get())
                .build()
        )
    }
}

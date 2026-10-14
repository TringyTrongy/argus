package dev.sago.app.net

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.JsonParser
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** A page's title and main text, as read for the model. */
data class Page(val url: String, val title: String, val text: String)

/**
 * Reads a web page the way a browser shows it: a hidden Android WebView (the phone's Chrome engine,
 * so pages built with JavaScript work too) loads it without images, and a small script keeps the
 * part with the most paragraph text, the article rather than menus and footers. The model calls
 * this when search snippets don't hold the answer, as ChatGPT and Claude read their results.
 *
 * The whole read counts as one call to [NetworkTracker], so the lamp is lit while it runs. WebView's
 * own metrics and Safe Browsing lookups are off in the manifest (no network use besides search).
 * Cookies are dropped after each read; the page never reaches the screen.
 */
class PageReader(private val context: Context, private val network: NetworkTracker) {

    private val main = Handler(Looper.getMainLooper())

    suspend fun read(url: String): Page? = network.track {
        val t0 = System.nanoTime()
        val page = withTimeoutOrNull(TIMEOUT_MS) { load(url) }
        Log.i(TAG, "Read %s: %s in %.0f ms".format(url.take(80), page?.let { "${it.text.length} chars" } ?: "nothing", (System.nanoTime() - t0) / 1e6))
        page
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun load(url: String): Page? = suspendCancellableCoroutine { cont ->
        var view: WebView? = null
        fun finish(page: Page?) {
            val v = view ?: return
            view = null
            v.stopLoading()
            v.destroy()
            CookieManager.getInstance().removeAllCookies(null)
            if (cont.isActive) cont.resume(page)
        }
        main.post {
            val v = WebView(context.applicationContext)
            view = v
            v.settings.apply {
                javaScriptEnabled = true
                blockNetworkImage = true
                loadsImagesAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = true
            }
            // Laid out like a phone screen, so pages that size their content to the window render it.
            v.layout(0, 0, 1080, 2340)
            v.webViewClient = object : WebViewClient() {
                private var done = false
                override fun onPageFinished(w: WebView, loaded: String) {
                    if (done) return
                    done = true
                    // A moment for scripts that fill the page after load.
                    main.postDelayed({
                        val current = view ?: return@postDelayed
                        current.evaluateJavascript(EXTRACT) { result -> finish(parse(loaded, result)) }
                    }, SETTLE_MS)
                }
            }
            v.loadUrl(url)
        }
        cont.invokeOnCancellation { main.post { finish(null) } }
    }

    private fun parse(url: String, result: String?): Page? = runCatching {
        // evaluateJavascript hands back a JSON string literal holding our JSON.
        val json = JsonParser.parseString(JsonParser.parseString(result ?: return null).asString).asJsonObject
        val text = json.get("text")?.asString?.trim().orEmpty()
        if (text.length < MIN_CHARS) null else Page(url, json.get("title")?.asString.orEmpty(), text.take(MAX_CHARS))
    }.getOrNull()

    private companion object {
        const val TAG = "Sago"
        const val TIMEOUT_MS = 7_000L
        const val SETTLE_MS = 400L
        const val MIN_CHARS = 200
        /** About 650 tokens: with the results and the answer it stays under the model's safe context (Assistant.SAFE_CONTEXT_TOKENS). */
        const val MAX_CHARS = 2_400

        /**
         * The smallest block that holds at least 80% of the page's paragraph text (the article, not
         * its menus), as plain lines. Not the block with the most paragraphs: mobile Wikipedia puts
         * each section in its own box, and that picked "History" over the lead and the infobox.
         */
        val EXTRACT = """
            (function () {
              document.querySelectorAll('script,style,noscript,nav,header,footer,aside,form,iframe,svg,button,select').forEach(function (e) { e.remove(); });
              var score = new Map(), total = 0;
              document.querySelectorAll('p').forEach(function (p) {
                var n = (p.textContent || '').length;
                total += n;
                for (var e = p.parentElement; e; e = e.parentElement) score.set(e, (score.get(e) || 0) + n);
              });
              var root = document.body, rootLen = total;
              if (total > 300) score.forEach(function (len, el) { if (len >= 0.8 * total && len < rootLen) { root = el; rootLen = len; } });
              var lines = [];
              root.querySelectorAll('h1,h2,h3,p,li,td').forEach(function (e) {
                var t = (e.textContent || '').replace(/\s+/g, ' ').trim();
                if (t.length > 25) lines.push(t);
              });
              var text = lines.length ? lines.join('\n') : (document.body.textContent || '').replace(/\s+/g, ' ');
              return JSON.stringify({ title: document.title || '', text: text.slice(0, 8000) });
            })();
        """.trimIndent()
    }
}

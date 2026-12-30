package com.silentpulse.messenger.feature.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import com.silentpulse.messenger.feature.drivemode.SpeechLog as Log

/**
 * Asks an AI search page a question in an invisible browser and passes its answer on while it is being written.
 * No account or API key is needed.
 *
 * When a page changes, only the selectors in [Source] should need an update. assets/web_answer.js reads the text and
 * [AnswerCollector] decides what is finished. The pages' domains must be listed in network_security_config.xml.
 *
 * Use on the main thread only.
 */
class WebAiSearchScraper(private val context: Context) {

    /**
     * @property round one question with its answer, or null if the page has only one
     * @property complete what the round matches once its answer is finished, or null if the page does not tell
     */
    enum class Source(val address: String, val round: String?, val answer: String, val complete: String?) {
        LEO("https://search.brave.com/ask?q=", ".tap-round", ".llm-output", ".is-complete"),
        BING("https://www.bing.com/search?setlang=en&q=", null, ".answer_container .cht_mdroot", null)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val views = mutableMapOf<Source, WebView>()
    private val script by lazy { context.assets.open("web_answer.js").bufferedReader().use { it.readText() } }
    /** Changes with every question, so that nothing from an earlier one is mistaken for the answer. */
    private var question = 0

    val enabled: Boolean
        get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    /**
     * @param onText receives the answer in order, a few finished sentences at a time
     * @param onEnd is called once, after the last text. Neither is called any more after [cancel] or another question.
     */
    fun ask(query: String, source: Source, onText: (String) -> Unit, onEnd: (AnswerCollector.End) -> Unit) {
        cancel()
        if (!enabled) return onEnd(AnswerCollector.End.NONE)
        val current = question
        val view = views.getOrPut(source, ::createView)
        val collector = AnswerCollector(source.complete != null, SystemClock.elapsedRealtime())
        val config = JSONObject().put("round", source.round).put("answer", source.answer).put("complete", source.complete)
        val readAnswer = script.replace("__CONFIG__", config.toString())

        fun poll() {
            if (current != question) return
            view.evaluateJavascript(readAnswer) { result ->
                if (current != question) return@evaluateJavascript
                val update = collector.add(AnswerSnapshot.parse(result), SystemClock.elapsedRealtime())
                update.texts.forEach(onText)
                if (update.end == null) mainHandler.postDelayed(::poll, POLL_MS) else {
                    Log.d(TAG, "answer_ended source=$source end=${update.end}")
                    cancel()
                    onEnd(update.end)
                }
            }
        }

        view.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame || current != question) return
                Log.w(TAG, "page_failed source=$source code=${error.errorCode}")
                cancel()
                onEnd(AnswerCollector.End.NONE)
            }
        }
        // The previous page stays readable until the new one arrives
        view.evaluateJavascript("window.silentPulseStale = true") {
            if (current != question) return@evaluateJavascript
            view.loadUrl(source.address + java.net.URLEncoder.encode(query, "UTF-8"))
            poll()
        }
    }

    /** Stops the current question, including the page that is still writing. */
    fun cancel() {
        question++
        views.values.forEach { it.stopLoading() }
    }

    fun destroy() {
        cancel()
        views.values.forEach { it.destroy() }
        views.clear()
    }

    /** Forgets everything Bing stored on this device, so that the next question starts afresh. */
    fun clearBingSession(onDone: () -> Unit) {
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
        WebStorage.getInstance().deleteAllData()
        discard(Source.BING)
        onDone()
    }

    /** Forgets everything Brave stored on this device. Other sites are not touched. */
    fun clearLeoSession(onDone: () -> Unit) {
        val cookies = CookieManager.getInstance()
        cookies.getCookie("https://search.brave.com").orEmpty().split(";").map { it.substringBefore("=").trim() }
            .filter { it.isNotEmpty() }.forEach { name ->
                cookies.setCookie("https://search.brave.com", "$name=; Max-Age=0; Path=/")
                cookies.setCookie("https://brave.com", "$name=; Max-Age=0; Path=/")
            }
        cookies.flush()
        discard(Source.LEO)
        onDone()
    }

    private fun discard(source: Source) {
        cancel()
        views.remove(source)?.apply {
            clearCache(true)
            clearHistory()
            clearFormData()
            destroy()
        }
    }

    private fun createView() = WebView(context).apply {
        webChromeClient = DiagnosticFreeWebChromeClient()
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = USER_AGENT
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        // It is never shown, but pages leave out content when they have no size
        val exactly = View.MeasureSpec.EXACTLY
        measure(View.MeasureSpec.makeMeasureSpec(WIDTH, exactly), View.MeasureSpec.makeMeasureSpec(HEIGHT, exactly))
        layout(0, 0, WIDTH, HEIGHT)
    }

    /** Only reports in-memory state flags. Never collects pages, queries or answers, or alters the conversation. */
    fun debugDump(@Suppress("UNUSED_PARAMETER") query: String, onDone: (String) -> Unit) {
        if (!com.silentpulse.messenger.BuildConfig.DEBUG) {
            onDone("Debug dump is only available in debug builds.")
            return
        }
        onDone("AI diagnostics: enabled=$enabled open=${views.keys}")
    }

    companion object {
        private const val TAG = "WebAiScraper"
        private const val PREFS = "silentpulse_assistant"
        private const val KEY_ENABLED = "web_ai_scraper_enabled"
        private const val POLL_MS = 400L
        private const val WIDTH = 1080
        private const val HEIGHT = 2400
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Pixel 9) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        /** While disabled, the assistant answers questions with DuckDuckGo and Wikipedia instead. */
        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        }
    }
}

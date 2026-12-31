package com.silentpulse.messenger.feature.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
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
     * @property input the text field for the next question, or null if the page cannot hold a conversation
     * @property send the button that sends the text field
     */
    enum class Source(
        val label: String, val site: String, val path: String, val round: String?, val answer: String, val complete: String?,
        val input: String? = null, val send: String? = null
    ) {
        LEO("Brave", "https://search.brave.com", "/ask?q=", ".tap-round", ".llm-output", ".is-complete",
            "#tap-input-field", ".tap-input-primary-button[aria-label=\"Ask\"]"),
        BING("Bing", "https://www.bing.com", "/search?setlang=en&q=", null, ".answer_container .cht_mdroot", null)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val views = mutableMapOf<Source, WebView>()
    private val answerScript by lazy { asset("web_answer.js") }
    private val followUpScript by lazy { asset("web_follow_up.js") }
    val conversation = WebConversation(SystemClock::elapsedRealtime)
    private val destroyPages = Runnable(::destroy)
    /** Changes with every question, so that nothing from an earlier one is mistaken for the answer. */
    private var question = 0

    val enabled: Boolean
        get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    /**
     * @param followUp continues the conversation on the open page if possible. Otherwise a new one starts.
     * @param onText receives the answer in order, a few finished sentences at a time
     * @param onEnd is called once, after the last text. Neither is called any more after [cancel] or another question.
     */
    fun ask(
        query: String, source: Source, followUp: Boolean, onText: (String) -> Unit, onEnd: (AnswerCollector.End) -> Unit
    ) {
        cancel()
        mainHandler.removeCallbacks(destroyPages)
        if (!enabled) return onEnd(AnswerCollector.End.NONE)
        val current = question
        val view = views.getOrPut(source, ::createView)
        val collector = AnswerCollector(source.complete != null, SystemClock.elapsedRealtime())
        val config = JSONObject().put("round", source.round).put("answer", source.answer).put("complete", source.complete)
        val readAnswer = answerScript.replace("__CONFIG__", config.toString())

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

        fun fail() {
            cancel()
            onEnd(AnswerCollector.End.NONE)
        }

        view.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame || current != question) return
                Log.w(TAG, "page_failed source=$source code=${error.errorCode}")
                fail()
            }

            /** Android may end the page's process at any time to free memory. Without this, the app would end too. */
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "page_process_gone source=$source")
                views.values.remove(view)
                view.destroy()
                if (current == question) fail()
                return true
            }
        }
        fun load() {
            // The previous page stays readable until the new one arrives
            view.evaluateJavascript("window.silentPulseStale = true") {
                if (current != question) return@evaluateJavascript
                view.loadUrl(source.site + source.path + java.net.URLEncoder.encode(query, "UTF-8"))
                poll()
            }
        }

        if (!followUp || source.input == null) return load()
        val next = JSONObject().put("question", query).put("round", source.round)
            .put("input", source.input).put("send", source.send)
        view.evaluateJavascript(followUpScript.replace("__CONFIG__", next.toString())) { accepted ->
            if (current != question) return@evaluateJavascript
            if (accepted == "true") poll() else load()
        }
    }

    private fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }

    /**
     * Stops passing on the current answer. A page that can hold a conversation finishes it silently, because it would
     * otherwise forget the question.
     */
    fun cancel() {
        question++
        views.forEach { (source, view) -> if (source.input == null) view.stopLoading() }
    }

    /** Keeps the pages for as long as the conversation can continue, because it lives in them. */
    fun release() {
        cancel()
        conversation.waiting()
        mainHandler.removeCallbacks(destroyPages)
        if (conversation.isOpen) mainHandler.postDelayed(destroyPages, WebConversation.LONGEST_SILENCE_MS) else destroy()
    }

    fun destroy() {
        cancel()
        conversation.end()
        views.values.forEach { it.destroy() }
        views.clear()
    }

    /** Forgets everything [sources] stored on this device. Other sites, such as a signed-in mailbox, are not touched. */
    fun clearHistory(sources: List<Source>, onDone: () -> Unit) {
        val source = sources.firstOrNull() ?: return onDone()
        conversation.end()
        discard(source)
        val cookies = CookieManager.getInstance()
        cookies.getCookie(source.site).orEmpty().split(";").map { it.substringBefore("=").trim() }
            .filter { it.isNotEmpty() }.forEach { name ->
                // A cookie is only replaced by one with the same domain
                val domain = Uri.parse(source.site).host.orEmpty()
                listOf("", "; Domain=$domain", "; Domain=${domain.substringAfter('.')}").forEach {
                    cookies.setCookie(source.site, "$name=; Max-Age=0; Path=/; Secure$it")
                }
            }
        cookies.flush()
        // Only a page of the same site can erase its storage, where Brave keeps its list of conversations
        val eraser = createView()
        eraser.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                view.webViewClient = WebViewClient()
                view.evaluateJavascript(ERASE_STORAGE) {
                    // Databases are erased in the background
                    mainHandler.postDelayed({ view.destroy() }, ERASE_MS)
                    clearHistory(sources.drop(1), onDone)
                }
            }
        }
        eraser.loadDataWithBaseURL(source.site + "/", "<html></html>", "text/html", "UTF-8", null)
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

        @SuppressLint("StaticFieldLeak") // It only holds the application's context
        private var shared: WebAiSearchScraper? = null

        /** Outlives the assistant, which a hardware button starts for one question at a time. */
        fun shared(context: Context): WebAiSearchScraper =
            shared ?: WebAiSearchScraper(context.applicationContext).also { shared = it }

        private const val PREFS = "silentpulse_assistant"
        private const val KEY_ENABLED = "web_ai_scraper_enabled"
        private const val POLL_MS = 400L
        private const val ERASE_MS = 2_000L
        private const val ERASE_STORAGE = "localStorage.clear(); sessionStorage.clear();" +
            "indexedDB.databases().then(function (all) { all.forEach(function (d) { indexedDB.deleteDatabase(d.name); }); });"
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

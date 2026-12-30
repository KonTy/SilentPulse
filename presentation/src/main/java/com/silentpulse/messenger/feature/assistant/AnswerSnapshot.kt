package com.silentpulse.messenger.feature.assistant

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * What a web page showed of an AI answer at one moment. Produced by assets/web_answer.js.
 *
 * @property stale the page still shows the previous question
 * @property complete the page itself says that the answer is finished
 * @property blocks paragraphs, headings, list items and table rows in reading order. The last may be half written.
 */
data class AnswerSnapshot(val stale: Boolean, val complete: Boolean, val blocks: List<String>) {
    companion object {
        /** @param result what WebView.evaluateJavascript returned: a JSON string that contains JSON */
        fun parse(result: String?): AnswerSnapshot? = try {
            val json = JSONObject(JSONTokener(result.orEmpty()).nextValue() as? String ?: "")
            val blocks = json.optJSONArray("blocks") ?: JSONArray()
            AnswerSnapshot(json.optBoolean("stale"), json.optBoolean("complete"), List(blocks.length(), blocks::getString))
        } catch (_: JSONException) {
            null
        }
    }
}

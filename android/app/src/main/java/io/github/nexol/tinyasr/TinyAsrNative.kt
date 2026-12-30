package io.github.nexol.tinyasr

import org.json.JSONArray
import org.json.JSONObject

data class AsrWord(
    val text: String,
    val start: Float,
    val end: Float,
    val join: Boolean
)

sealed class SessionEvent {
    data class Commit(val words: List<AsrWord>) : SessionEvent()
    data class Replace(val words: List<AsrWord>) : SessionEvent()
    data class Partial(val open: List<AsrWord>, val tail: List<AsrWord>) : SessionEvent()
    data class Eou(val at: Float, val p: Float) : SessionEvent()
}

object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativePinBigCores(): Int

    @JvmStatic external fun nativeLoadModels(
        asrPath: String,
        vadPath: String,
        paraPath: String?,
        threads: Int
    ): Long

    @JvmStatic external fun nativeFreeModels(handle: Long)
    @JvmStatic external fun nativeModelLangs(handle: Long): Array<String>

    @JvmStatic external fun nativeSessionNew(
        modelHandle: Long,
        lang: String,
        beam: Int,
        lowCpu: Boolean
    ): Long

    @JvmStatic external fun nativeSessionPush(
        sessionHandle: Long,
        pcm: FloatArray,
        length: Int
    ): String

    @JvmStatic external fun nativeSessionFinish(sessionHandle: Long): String
    @JvmStatic external fun nativeSessionFree(sessionHandle: Long)

    @JvmStatic external fun nativeFileNew(
        modelHandle: Long,
        lang: String,
        beam: Int
    ): Long

    @JvmStatic external fun nativeFilePush(
        fileHandle: Long,
        pcm: FloatArray,
        length: Int
    )

    @JvmStatic external fun nativeFileFinish(fileHandle: Long)
    @JvmStatic external fun nativeFileNext(fileHandle: Long): String?
    @JvmStatic external fun nativeFileProgress(fileHandle: Long): Float
    @JvmStatic external fun nativeFileFree(fileHandle: Long)

    @JvmStatic external fun nativeLidLoad(
        lidPath: String,
        vadPath: String?,
        threads: Int
    ): Long

    @JvmStatic external fun nativeLidDetect(
        lidHandle: Long,
        pcm: FloatArray,
        length: Int,
        candidates: String?
    ): String?

    @JvmStatic external fun nativeLidFree(lidHandle: Long)

    fun parseWords(json: String?): List<AsrWord> {
        if (json.isNullOrBlank()) return emptyList()
        return parseWordsArray(JSONArray(json))
    }

    private fun parseWordsArray(arr: JSONArray?): List<AsrWord> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<AsrWord>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            out.add(
                AsrWord(
                    text = obj.optString("text", ""),
                    start = obj.optDouble("start", 0.0).toFloat(),
                    end = obj.optDouble("end", 0.0).toFloat(),
                    join = obj.optBoolean("join", false)
                )
            )
        }
        return out
    }

    fun parseSessionEvents(json: String?): List<SessionEvent> {
        if (json.isNullOrBlank() || json == "[]") return emptyList()
        val arr = JSONArray(json)
        val out = ArrayList<SessionEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val obj: JSONObject = arr.optJSONObject(i) ?: continue
            when (obj.optString("type")) {
                "commit" -> out.add(SessionEvent.Commit(parseWordsArray(obj.optJSONArray("words"))))
                "replace" -> out.add(SessionEvent.Replace(parseWordsArray(obj.optJSONArray("words"))))
                "partial" -> out.add(
                    SessionEvent.Partial(
                        open = parseWordsArray(obj.optJSONArray("open")),
                        tail = parseWordsArray(obj.optJSONArray("tail"))
                    )
                )
                "eou" -> out.add(
                    SessionEvent.Eou(
                        at = obj.optDouble("at", 0.0).toFloat(),
                        p = obj.optDouble("p", 0.0).toFloat()
                    )
                )
            }
        }
        return out
    }

    fun formatWords(words: List<AsrWord>, withTimestamps: Boolean = false): String {
        if (words.isEmpty()) return ""
        if (!withTimestamps) {
            val sb = StringBuilder()
            var needSpace = false
            for (w in words) {
                if (w.text == "\n" || w.text == "\n\n") {
                    sb.append(w.text)
                    needSpace = false
                } else {
                    if (needSpace && !w.join) sb.append(' ')
                    sb.append(w.text)
                    needSpace = true
                }
            }
            return sb.toString()
        }

        // Group into sentence / paragraph lines with leading [MM:SS] timestamps
        val sb = StringBuilder()
        var lineStart: Float? = null
        val line = StringBuilder()
        var needSpace = false

        fun flushLine(extraNewline: Boolean) {
            if (line.isNotEmpty()) {
                val ts = formatTime(lineStart ?: 0f)
                if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
                sb.append('[').append(ts).append("] ").append(line)
                if (extraNewline) sb.append('\n')
                line.clear()
                lineStart = null
                needSpace = false
            }
        }

        for (w in words) {
            if (w.text == "\n" || w.text == "\n\n") {
                flushLine(w.text == "\n\n")
                continue
            }
            if (lineStart == null) lineStart = w.start
            if (needSpace && !w.join) line.append(' ')
            line.append(w.text)
            needSpace = true
            if (w.text.endsWith(".") || w.text.endsWith("?") || w.text.endsWith("!") ||
                w.text.endsWith("。") || w.text.endsWith("？") || w.text.endsWith("！")
            ) {
                flushLine(false)
            }
        }
        flushLine(false)
        return sb.toString()
    }

    fun formatTime(sec: Float): String {
        val total = sec.toInt().coerceAtLeast(0)
        val m = total / 60
        val s = total % 60
        return String.format("%02d:%02d", m, s)
    }
}

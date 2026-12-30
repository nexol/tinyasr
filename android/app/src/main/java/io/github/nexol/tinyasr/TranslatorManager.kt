package io.github.nexol.tinyasr

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class TranslateMode(
    val label: String,
    val shortLabel: String,
    val presetAsrLang: String?,
    val targetLang: String?
) {
    OFF("번역 꺼짐 (원문 그대로)", "번역 OFF", null, null),
    EN_TO_KO("영어 → 한국어 번역", "영→한 번역", "en", "ko"),
    KO_TO_EN("한국어 → 영어 번역", "한→영 번역", "ko", "en"),
    KO_TO_ZH("한국어 → 중국어(간체) 번역", "한→중 번역", "ko", "zh"),
    ZH_TO_KO("중국어(간체) → 한국어 번역", "중→한 번역", "zh-Hans", "ko"),
    KO_TO_JA("한국어 → 일본어 번역", "한→일 번역", "ko", "ja"),
    JA_TO_KO("일본어 → 한국어 번역", "일→한 번역", "ja", "ko"),
    EN_TO_ZH("영어 → 중국어(간체) 번역", "영→중 번역", "en", "zh"),
    EN_TO_JA("영어 → 일본어 번역", "영→일 번역", "en", "ja"),
    CURRENT_TO_KO("현재 언어 → 한국어 번역", "→한국어 번역", null, "ko")
}

object TranslatorManager {
    private val cache = ConcurrentHashMap<String, Translator>()
    private val readyPairs = ConcurrentHashMap<String, Boolean>()

    fun toMlKitLang(tinyAsrCode: String): String? {
        val base = tinyAsrCode.substringBefore('-').substringBefore('_').lowercase()
        return when (base) {
            "ko" -> TranslateLanguage.KOREAN
            "en" -> TranslateLanguage.ENGLISH
            "ja" -> TranslateLanguage.JAPANESE
            "zh", "yue" -> TranslateLanguage.CHINESE
            "es" -> TranslateLanguage.SPANISH
            "fr" -> TranslateLanguage.FRENCH
            "de" -> TranslateLanguage.GERMAN
            "it" -> TranslateLanguage.ITALIAN
            "pt" -> TranslateLanguage.PORTUGUESE
            "ru" -> TranslateLanguage.RUSSIAN
            "uk" -> TranslateLanguage.UKRAINIAN
            "vi" -> TranslateLanguage.VIETNAMESE
            "th" -> TranslateLanguage.THAI
            "id" -> TranslateLanguage.INDONESIAN
            "ms" -> TranslateLanguage.MALAY
            "ar" -> TranslateLanguage.ARABIC
            "hi" -> TranslateLanguage.HINDI
            "tr" -> TranslateLanguage.TURKISH
            "pl" -> TranslateLanguage.POLISH
            "nl" -> TranslateLanguage.DUTCH
            "sv" -> TranslateLanguage.SWEDISH
            "fa" -> TranslateLanguage.PERSIAN
            "he" -> TranslateLanguage.HEBREW
            "el" -> TranslateLanguage.GREEK
            else -> null
        }
    }

    private fun getTranslator(srcMl: String, dstMl: String): Translator {
        val key = "$srcMl->$dstMl"
        return cache.getOrPut(key) {
            val opts = TranslatorOptions.Builder()
                .setSourceLanguage(srcMl)
                .setTargetLanguage(dstMl)
                .build()
            Translation.getClient(opts)
        }
    }

    suspend fun ensureReady(srcTinyCode: String, dstTinyCode: String) {
        val srcMl = toMlKitLang(srcTinyCode)
            ?: throw IllegalArgumentException("지원하지 않는 번역 원본 언어: $srcTinyCode")
        val dstMl = toMlKitLang(dstTinyCode)
            ?: throw IllegalArgumentException("지원하지 않는 번역 대상 언어: $dstTinyCode")
        if (srcMl == dstMl) return
        val key = "$srcMl->$dstMl"
        if (readyPairs[key] == true) return
        val translator = getTranslator(srcMl, dstMl)
        val conditions = DownloadConditions.Builder().build()
        translator.downloadModelIfNeeded(conditions).awaitTask()
        readyPairs[key] = true
    }

    suspend fun translate(text: String, srcTinyCode: String, dstTinyCode: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val srcMl = toMlKitLang(srcTinyCode) ?: return text
        val dstMl = toMlKitLang(dstTinyCode) ?: return text
        if (srcMl == dstMl) return trimmed
        ensureReady(srcTinyCode, dstTinyCode)
        val translator = getTranslator(srcMl, dstMl)
        return translator.translate(trimmed).awaitTask()
    }

    fun closeAll() {
        for (t in cache.values) {
            try { t.close() } catch (_: Exception) {}
        }
        cache.clear()
        readyPairs.clear()
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { e ->
            if (cont.isActive) cont.resumeWithException(e)
        }
    }
}

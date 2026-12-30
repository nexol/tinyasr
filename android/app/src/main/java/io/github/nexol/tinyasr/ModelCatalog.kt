package io.github.nexol.tinyasr

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

data class LanguageEntry(
    val code: String,
    val label: String,
    val modelFile: String,
    val sizeMb: Int,
    val bundled: Boolean = false
)

object ModelCatalog {
    const val BASE_URL = "https://nexol.github.io/tinyasr/models/"

    const val VAD_FILE = "silero_vad.onnx"
    const val PARA_FILE = "tinypar.tpar"
    const val LID_FILE = "tinylid.bin"
    const val AUTO_CODE = "auto"

    val LANGUAGES = listOf(
        LanguageEntry("ko", "한국어", "ko.tzf", 36, bundled = true),
        LanguageEntry("en", "영어 (English)", "en-ru-uk.tzf", 33, bundled = true),
        LanguageEntry("ja", "일본어 (日本語)", "ja.tzf", 37),
        LanguageEntry("zh-Hans", "중국어 간체 (中文简体)", "zh.tzf", 37),
        LanguageEntry("zh-Hant", "중국어 번체 (中文繁體)", "zh.tzf", 37),
        LanguageEntry("yue", "광둥어 (粵語)", "yue.tzf", 38),
        LanguageEntry("es", "스페인어 (Español)", "en-es-it-pt.tzf", 32),
        LanguageEntry("fr", "프랑스어 (Français)", "fr-de.tzf", 32),
        LanguageEntry("de", "독일어 (Deutsch)", "fr-de.tzf", 32),
        LanguageEntry("it", "이탈리아어 (Italiano)", "en-es-it-pt.tzf", 32),
        LanguageEntry("pt", "포르투갈어 (Português)", "en-es-it-pt.tzf", 32),
        LanguageEntry("ru", "러시아어 (Русский)", "en-ru-uk.tzf", 33, bundled = true),
        LanguageEntry("uk", "우크라이나어 (Українська)", "en-ru-uk.tzf", 33, bundled = true),
        LanguageEntry("vi", "베트남어 (Tiếng Việt)", "vi.tzf", 35),
        LanguageEntry("th", "태국어 (ไทย)", "th-lo.tzf", 35),
        LanguageEntry("id", "인도네시아어 (Bahasa Indonesia)", "id-ms.tzf", 31),
        LanguageEntry("ms", "말레이어 (Bahasa Melayu)", "id-ms.tzf", 31),
        LanguageEntry("ar", "아랍어 (العربية)", "ar.tzf", 31),
        LanguageEntry("hi", "힌디어 (हिन्दी)", "hi-mr-ur.tzf", 32),
        LanguageEntry("tr", "터키어 (Türkçe)", "tr-az.tzf", 31),
        LanguageEntry("pl", "폴란드어 (Polski)", "pl-cs-sk.tzf", 32),
        LanguageEntry("nl", "네덜란드어 (Nederlands)", "nl-sv-no-da-is-af.tzf", 37),
        LanguageEntry("sv", "스웨덴어 (Svenska)", "nl-sv-no-da-is-af.tzf", 37),
        LanguageEntry("uz-Latn", "우즈베크어 (Oʻzbek)", "uz.tzf", 34),
        LanguageEntry("fa", "페르시아어 (فارسی)", "fa.tzf", 36),
        LanguageEntry("he", "히브리어 (עברית)", "he.tzf", 36),
        LanguageEntry("el", "그리스어 (Ελληνικά)", "el.tzf", 34)
    )

    fun modelsDir(context: Context): File {
        val dir = File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun modelFile(context: Context, fileName: String): File = File(modelsDir(context), fileName)

    fun isInstalled(context: Context, fileName: String): Boolean {
        val f = modelFile(context, fileName)
        return f.exists() && f.length() > 1024
    }

    fun isBundledFile(fileName: String): Boolean =
        fileName == "ko.tzf" || fileName == "en-ru-uk.tzf"

    fun findByCode(code: String): LanguageEntry? =
        LANGUAGES.firstOrNull { it.code.equals(code, ignoreCase = true) }
            ?: LANGUAGES.firstOrNull { it.code.substringBefore('-').equals(code.substringBefore('-'), ignoreCase = true) }

    fun installedLanguages(context: Context): List<LanguageEntry> =
        LANGUAGES.filter { isInstalled(context, it.modelFile) }

    fun ensureBundledAssets(context: Context, onProgress: (String) -> Unit) {
        val bundled = listOf(
            VAD_FILE to "VAD 음성 감지 모델 준비 중...",
            PARA_FILE to "문단 분리 모델 준비 중...",
            LID_FILE to "언어 자동 감지 모델 준비 중...",
            "ko.tzf" to "한국어 모델 압축 해제 중 (최초 1회)...",
            "en-ru-uk.tzf" to "영어 모델 압축 해제 중 (최초 1회)..."
        )
        for ((name, msg) in bundled) {
            val dst = modelFile(context, name)
            if (dst.exists() && dst.length() > 1024) continue
            onProgress(msg)
            val tmp = File(dst.parentFile, "$name.tmp")
            context.assets.open("models/$name.gz.bin").use { raw ->
                GZIPInputStream(BufferedInputStream(raw, 65536)).use { gz ->
                    FileOutputStream(tmp).use { out ->
                        gz.copyTo(out, 65536)
                    }
                }
            }
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                throw IllegalStateException("모델 파일 저장 실패: $name")
            }
        }
    }

    fun downloadModel(
        context: Context,
        fileName: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val dst = modelFile(context, fileName)
        if (dst.exists() && dst.length() > 1024) return dst

        val tmpGz = File(dst.parentFile, "$fileName.gz.tmp")
        val tmpOut = File(dst.parentFile, "$fileName.tmp")
        try {
            val url = URL("$BASE_URL$fileName.gz")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("모델 다운로드 실패 (HTTP $code): $fileName")
            }
            val total = conn.contentLengthLong
            var readTotal = 0L
            conn.inputStream.use { input ->
                FileOutputStream(tmpGz).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        onProgress(readTotal, total)
                    }
                }
            }
            conn.disconnect()

            // Unpack gzip into final model file
            onProgress(-1L, total)
            tmpGz.inputStream().use { fis ->
                GZIPInputStream(BufferedInputStream(fis, 65536)).use { gz ->
                    FileOutputStream(tmpOut).use { out ->
                        gz.copyTo(out, 65536)
                    }
                }
            }
            tmpGz.delete()
            if (dst.exists()) dst.delete()
            if (!tmpOut.renameTo(dst)) {
                throw IllegalStateException("모델 저장 실패: $fileName")
            }
            return dst
        } finally {
            if (tmpGz.exists()) tmpGz.delete()
            if (tmpOut.exists()) tmpOut.delete()
        }
    }

    fun deleteModel(context: Context, fileName: String): Boolean {
        if (isBundledFile(fileName)) return false
        val f = modelFile(context, fileName)
        return f.exists() && f.delete()
    }
}

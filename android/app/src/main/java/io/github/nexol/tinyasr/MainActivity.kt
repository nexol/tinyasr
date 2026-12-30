package io.github.nexol.tinyasr

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class TranslatedSegment(
    val source: String,
    val translated: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var btnLanguage: MaterialButton
    private lateinit var btnTranslate: MaterialButton
    private lateinit var btnKeyboard: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var scrollTranscript: ScrollView
    private lateinit var transcriptContainer: LinearLayout
    private lateinit var tvPlaceholder: TextView
    private lateinit var tvCommitted: TextView
    private lateinit var tvLivePartial: TextView
    private lateinit var scrollControls: View
    private lateinit var btnScrollTop: MaterialButton
    private lateinit var btnScrollBottom: MaterialButton
    private lateinit var btnCopy: MaterialButton
    private lateinit var btnShare: MaterialButton
    private lateinit var btnSecondaryToggle: MaterialButton
    private lateinit var btnClear: MaterialButton
    private lateinit var rowMeter: View
    private lateinit var tvTimer: TextView
    private lateinit var audioLevelBar: LinearProgressIndicator
    private lateinit var btnRecord: MaterialButton
    private lateinit var btnFile: MaterialButton

    private var selectedLangCode: String = "ko"
    private var translateMode: TranslateMode = TranslateMode.OFF
    private var showTimestamps: Boolean = false
    private var showOriginalWithTranslation: Boolean = true
    private var isBusy: Boolean = false
    private val isRecording = AtomicBoolean(false)

    // Smooth scroll state — prevents fighting user scroll and eliminates TextView focus jumps
    private var autoFollowBottom: Boolean = true
    private var programmaticScrollUntilMs: Long = 0L
    private var scrollPending: Boolean = false
    private val smoothScrollRunnable = Runnable {
        scrollPending = false
        val maxScroll = maxOf(0, transcriptContainer.height - scrollTranscript.height)
        updateScrollControls(scrollTranscript.scrollY, maxScroll)
        if (autoFollowBottom && maxScroll > scrollTranscript.scrollY) {
            programmaticScrollUntilMs = SystemClock.elapsedRealtime() + 300L
            scrollTranscript.smoothScrollTo(0, maxScroll)
        }
    }

    private val committedWords = mutableListOf<AsrWord>()
    private var partialOpenWords: List<AsrWord> = emptyList()
    private var partialTailWords: List<AsrWord> = emptyList()

    private val translatedSegments = mutableListOf<TranslatedSegment>()
    private var livePartialSource: String = ""
    private var livePartialTranslated: String = ""
    private var lastPartialTranslateMs: Long = 0L
    private var partialTranslateJob: Job? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startRecording()
        } else {
            Toast.makeText(this, "마이크 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            transcribeFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnLanguage = findViewById(R.id.btnLanguage)
        btnTranslate = findViewById(R.id.btnTranslate)
        btnKeyboard = findViewById(R.id.btnKeyboard)
        tvStatus = findViewById(R.id.tvStatus)
        progressBar = findViewById(R.id.progressBar)
        scrollTranscript = findViewById(R.id.scrollTranscript)
        transcriptContainer = findViewById(R.id.transcriptContainer)
        tvPlaceholder = findViewById(R.id.tvPlaceholder)
        tvCommitted = findViewById(R.id.tvCommitted)
        tvLivePartial = findViewById(R.id.tvLivePartial)
        scrollControls = findViewById(R.id.scrollControls)
        btnScrollTop = findViewById(R.id.btnScrollTop)
        btnScrollBottom = findViewById(R.id.btnScrollBottom)
        btnCopy = findViewById(R.id.btnCopy)
        btnShare = findViewById(R.id.btnShare)
        btnSecondaryToggle = findViewById(R.id.btnSecondaryToggle)
        btnClear = findViewById(R.id.btnClear)
        rowMeter = findViewById(R.id.rowMeter)
        tvTimer = findViewById(R.id.tvTimer)
        audioLevelBar = findViewById(R.id.audioLevelBar)
        btnRecord = findViewById(R.id.btnRecord)
        btnFile = findViewById(R.id.btnFile)

        setupSmoothScrolling()

        btnLanguage.setOnClickListener { showLanguageDialog() }
        btnTranslate.setOnClickListener { showTranslateModeDialog() }
        btnKeyboard.setOnClickListener { showKeyboardSetupDialog() }
        btnRecord.setOnClickListener { onRecordClicked() }
        btnFile.setOnClickListener {
            if (!isBusy && !isRecording.get()) {
                filePickerLauncher.launch(arrayOf("audio/*", "video/*"))
            }
        }
        btnCopy.setOnClickListener { copyTranscript() }
        btnShare.setOnClickListener { shareTranscript() }
        btnSecondaryToggle.setOnClickListener {
            if (translateMode == TranslateMode.OFF) {
                showTimestamps = !showTimestamps
            } else {
                showOriginalWithTranslation = !showOriginalWithTranslation
            }
            updateSecondaryToggleLabel()
            renderCommitted()
            renderLivePartial()
        }
        btnClear.setOnClickListener {
            if (!isRecording.get()) {
                clearTranscript()
            }
        }

        updateSecondaryToggleLabel()
        initializeModels()
    }

    private fun setupSmoothScrolling() {
        scrollTranscript.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            val maxScroll = maxOf(0, transcriptContainer.height - scrollTranscript.height)
            val now = SystemClock.elapsedRealtime()
            if (now > programmaticScrollUntilMs) {
                if (scrollY < oldScrollY - 8 && (maxScroll - scrollY) > 100) {
                    autoFollowBottom = false
                } else if ((maxScroll - scrollY) <= 72) {
                    autoFollowBottom = true
                }
            }
            updateScrollControls(scrollY, maxScroll)
        }

        btnScrollTop.setOnClickListener {
            autoFollowBottom = false
            programmaticScrollUntilMs = SystemClock.elapsedRealtime() + 350L
            scrollTranscript.smoothScrollTo(0, 0)
        }

        btnScrollBottom.setOnClickListener {
            autoFollowBottom = true
            val maxScroll = maxOf(0, transcriptContainer.height - scrollTranscript.height)
            programmaticScrollUntilMs = SystemClock.elapsedRealtime() + 350L
            scrollTranscript.smoothScrollTo(0, maxScroll)
        }
    }

    private fun updateScrollControls(scrollY: Int, maxScroll: Int) {
        if (maxScroll <= 100) {
            scrollControls.visibility = View.GONE
            return
        }
        scrollControls.visibility = View.VISIBLE
        btnScrollTop.visibility = if (scrollY > 90) View.VISIBLE else View.GONE
        btnScrollBottom.visibility = if ((maxScroll - scrollY) > 90) View.VISIBLE else View.GONE
    }

    private fun scheduleSmoothFollow() {
        if (!scrollPending) {
            scrollPending = true
            scrollTranscript.post(smoothScrollRunnable)
        }
    }

    private fun setStreamingTextLock(locked: Boolean) {
        if (locked) {
            // Prevent TextView selection/focus from firing bringPointIntoView(0) and yanking ScrollView to top
            tvCommitted.clearFocus()
            tvCommitted.setTextIsSelectable(false)
            scrollTranscript.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } else {
            scrollTranscript.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            tvCommitted.setTextIsSelectable(true)
        }
    }

    override fun onDestroy() {
        isRecording.set(false)
        partialTranslateJob?.cancel()
        scrollTranscript.removeCallbacks(smoothScrollRunnable)
        super.onDestroy()
    }

    private fun clearTranscript() {
        committedWords.clear()
        partialOpenWords = emptyList()
        partialTailWords = emptyList()
        translatedSegments.clear()
        livePartialSource = ""
        livePartialTranslated = ""
        autoFollowBottom = true
        renderCommitted()
        renderLivePartial()
        scrollTranscript.scrollTo(0, 0)
        scrollControls.visibility = View.GONE
    }

    private fun initializeModels() {
        setBusy(true, "온디바이스 모델 준비 중...")
        progressBar.isIndeterminate = true
        progressBar.visibility = View.VISIBLE

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    AsrEngine.ensureInitialized(applicationContext, "ko.tzf") { msg ->
                        runOnUiThread { tvStatus.text = msg }
                    }
                }
                updateLanguageButton()
                updateTranslateButton()
                progressBar.visibility = View.GONE
                setBusy(
                    false,
                    "준비 완료 · 한국어/영어 내장 (오프라인 · v${AsrEngine.nativeVersion}, ${AsrEngine.nativeThreads}스레드)"
                )
            } catch (e: Exception) {
                progressBar.visibility = View.GONE
                setBusy(false, "초기화 오류: ${e.message}")
                btnRecord.isEnabled = false
                btnFile.isEnabled = false
            }
        }
    }

    private fun targetTranslationLang(sourceLang: String): String? {
        val dst = translateMode.targetLang ?: return null
        val srcBase = sourceLang.substringBefore('-').lowercase()
        val dstBase = dst.substringBefore('-').lowercase()
        return if (srcBase == dstBase) null else dst
    }

    private fun updateLanguageButton() {
        val text = if (selectedLangCode == ModelCatalog.AUTO_CODE) {
            "자동 감지 ▾"
        } else {
            val entry = ModelCatalog.findByCode(selectedLangCode)
            val shortName = entry?.label?.substringBefore(" (") ?: selectedLangCode
            "$shortName ▾"
        }
        btnLanguage.text = text
    }

    private fun updateTranslateButton() {
        btnTranslate.text = "${translateMode.shortLabel} ▾"
        if (translateMode == TranslateMode.OFF) {
            btnTranslate.setTextColor(ContextCompat.getColor(this, android.R.color.tab_indicator_text))
        } else {
            btnTranslate.setTextColor(Color.parseColor("#2563EB"))
        }
        updateSecondaryToggleLabel()
    }

    private fun updateSecondaryToggleLabel() {
        btnSecondaryToggle.text = if (translateMode == TranslateMode.OFF) {
            if (showTimestamps) "시간표시 ON" else "시간표시 OFF"
        } else {
            if (showOriginalWithTranslation) "원문 함께 ON" else "번역만 보기"
        }
    }

    private fun showTranslateModeDialog() {
        if (isBusy || isRecording.get()) return
        val modes = TranslateMode.entries.toTypedArray()
        val labels = modes.map { m ->
            val mark = if (m == translateMode) "✓ " else ""
            "$mark${m.label}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("실시간 온디바이스 번역 (한·영·중·일)")
            .setItems(labels) { _, which ->
                applyTranslateMode(modes[which])
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun applyTranslateMode(mode: TranslateMode) {
        translateMode = mode
        updateTranslateButton()

        if (mode == TranslateMode.OFF) {
            tvStatus.text = "번역 꺼짐 · 원문 그대로 표시"
            renderCommitted()
            renderLivePartial()
            return
        }

        val desiredLang = mode.presetAsrLang ?: if (selectedLangCode == "ko") "en" else selectedLangCode
        val targetDst = mode.targetLang ?: "ko"

        setBusy(true, "음성 인식 및 번역 모델 준비 중...")
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = true

        lifecycleScope.launch {
            try {
                // 1. Ensure required ASR model is downloaded & loaded
                if (desiredLang != ModelCatalog.AUTO_CODE) {
                    val entry = ModelCatalog.findByCode(desiredLang) ?: ModelCatalog.LANGUAGES.first()
                    if (!ModelCatalog.isInstalled(applicationContext, entry.modelFile)) {
                        withContext(Dispatchers.IO) {
                            ModelCatalog.downloadModel(applicationContext, entry.modelFile) { dl, total ->
                                runOnUiThread {
                                    if (dl < 0) {
                                        progressBar.isIndeterminate = true
                                        tvStatus.text = "${entry.label} 모델 압축 해제 중..."
                                    } else if (total > 0) {
                                        val pct = ((dl * 100) / total).toInt().coerceIn(0, 100)
                                        progressBar.isIndeterminate = false
                                        progressBar.progress = pct
                                        tvStatus.text = "${entry.label} 음성 모델 다운로드 중... ($pct%)"
                                    }
                                }
                            }
                        }
                    }
                    runOnUiThread {
                        progressBar.isIndeterminate = true
                        tvStatus.text = "${entry.label} 음성 모델 불러오는 중..."
                    }
                    withContext(AsrEngine.dispatcher) {
                        AsrEngine.ensureModelLoadedOnWorker(applicationContext, entry.modelFile)
                    }
                    selectedLangCode = entry.code
                    updateLanguageButton()
                }

                // 2. Ensure ML Kit on-device translation pack is downloaded
                runOnUiThread {
                    progressBar.isIndeterminate = true
                    tvStatus.text = "오프라인 번역 모델 준비 중 (최초 1회 약 30 MB)..."
                }
                val srcForPack = if (desiredLang == ModelCatalog.AUTO_CODE) "en" else desiredLang
                withContext(Dispatchers.IO) {
                    TranslatorManager.ensureReady(srcForPack, targetDst)
                }
                progressBar.visibility = View.GONE
                setBusy(false, "준비 완료 · ${mode.label} (오프라인 준비됨)")
                renderCommitted()
                renderLivePartial()
            } catch (e: Exception) {
                progressBar.visibility = View.GONE
                translateMode = TranslateMode.OFF
                updateTranslateButton()
                setBusy(false, "번역 모델 준비 실패: ${e.message}")
                Toast.makeText(
                    this@MainActivity,
                    "번역 모델 다운로드 실패 (최초 1회 인터넷 필요): ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showKeyboardSetupDialog() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        val statusMsg = if (enabled) {
            "TinyASR 음성 번역 키보드가 활성화되어 있습니다.\n\n카카오톡·메모장·브라우저 등 어떤 입력창에서든 키보드 전환(🌐)으로 'TinyASR 음성 번역 키보드'를 선택해 영↔한, 한↔중(간체), 한↔일 실시간 번역 타이핑을 바로 사용할 수 있습니다."
        } else {
            "다른 앱(카카오톡, 메모장, 크롬 등)의 입력창에 실시간 번역 타이핑을 쓰려면 키보드를 활성화하세요.\n\n1단계: '키보드 활성화 설정 열기'에서 [TinyASR 음성 번역 키보드] 켜기\n2단계: 입력창에서 키보드 전환(🌐) → TinyASR 선택"
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("TinyASR 음성 번역 키보드 (IME)")
            .setMessage(statusMsg)
            .setPositiveButton("키보드 활성화 설정 열기") { _, _ ->
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
            .setNeutralButton("키보드 선택기 열기") { _, _ ->
                imm.showInputMethodPicker()
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showLanguageDialog() {
        if (isBusy || isRecording.get()) return

        val installed = ModelCatalog.installedLanguages(this)
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (installed.size >= 2) {
            val mark = if (selectedLangCode == ModelCatalog.AUTO_CODE) "✓ " else ""
            items.add("${mark}자동 감지 (설치된 ${installed.size}개 언어)")
            actions.add {
                selectedLangCode = ModelCatalog.AUTO_CODE
                updateLanguageButton()
                tvStatus.text = "준비 완료 · 자동 감지 모드 (${installed.joinToString(", ") { it.code }})"
            }
        }

        for (lang in ModelCatalog.LANGUAGES) {
            val isInst = ModelCatalog.isInstalled(this, lang.modelFile)
            val selected = selectedLangCode == lang.code
            val badge = when {
                lang.bundled -> "내장"
                isInst -> "설치됨"
                else -> "다운로드 ~${lang.sizeMb} MB"
            }
            val mark = if (selected) "✓ " else ""
            items.add("$mark${lang.label}  [$badge]")
            actions.add {
                if (isInst) {
                    switchLanguage(lang)
                } else {
                    confirmAndDownloadLanguage(lang)
                }
            }
        }

        val removableFiles = ModelCatalog.LANGUAGES
            .map { it.modelFile }
            .distinct()
            .filter { !ModelCatalog.isBundledFile(it) && ModelCatalog.isInstalled(this, it) }
        if (removableFiles.isNotEmpty()) {
            items.add("🗑 추가 다운로드 모델 삭제...")
            actions.add { showDeleteModelsDialog(removableFiles) }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("음성 인식 언어 선택")
            .setItems(items.toTypedArray()) { _, which ->
                actions[which].invoke()
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showDeleteModelsDialog(files: List<String>) {
        val labels = files.map { file ->
            val langs = ModelCatalog.LANGUAGES.filter { it.modelFile == file }.joinToString(", ") {
                it.label.substringBefore(" (")
            }
            val sizeMb = ModelCatalog.modelFile(this, file).length() / (1024 * 1024)
            "$langs ($file · ${sizeMb} MB)"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("삭제할 모델 선택")
            .setItems(labels) { _, which ->
                val target = files[which]
                lifecycleScope.launch {
                    withContext(AsrEngine.dispatcher) {
                        AsrEngine.unloadIfLoadedOnWorker(target)
                    }
                    ModelCatalog.deleteModel(applicationContext, target)
                    val curEntry = ModelCatalog.findByCode(selectedLangCode)
                    if (curEntry?.modelFile == target || selectedLangCode == ModelCatalog.AUTO_CODE) {
                        switchLanguage(ModelCatalog.LANGUAGES.first())
                    }
                    Toast.makeText(this@MainActivity, "모델을 삭제했습니다.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun confirmAndDownloadLanguage(lang: LanguageEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle("${lang.label} 모델 다운로드")
            .setMessage("약 ${lang.sizeMb} MB를 다운로드하여 기기에 저장합니다.\n저장 후에는 인터넷 없이 오프라인으로 동작합니다.")
            .setPositiveButton("다운로드") { _, _ -> downloadAndSwitchLanguage(lang) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun downloadAndSwitchLanguage(lang: LanguageEntry) {
        setBusy(true, "${lang.label} 모델 다운로드 중...")
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = false
        progressBar.progress = 0

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    ModelCatalog.downloadModel(applicationContext, lang.modelFile) { dl, total ->
                        runOnUiThread {
                            if (dl < 0) {
                                progressBar.isIndeterminate = true
                                tvStatus.text = "${lang.label} 모델 압축 해제 중..."
                            } else if (total > 0) {
                                val pct = ((dl * 100) / total).toInt().coerceIn(0, 100)
                                progressBar.isIndeterminate = false
                                progressBar.progress = pct
                                val dlMb = dl / (1024f * 1024f)
                                val totMb = total / (1024f * 1024f)
                                tvStatus.text = String.format(
                                    "%s 모델 다운로드 중... %.1f / %.1f MB (%d%%)",
                                    lang.label, dlMb, totMb, pct
                                )
                            }
                        }
                    }
                }
                tvStatus.text = "${lang.label} 모델 불러오는 중..."
                progressBar.isIndeterminate = true
                withContext(AsrEngine.dispatcher) {
                    AsrEngine.ensureModelLoadedOnWorker(applicationContext, lang.modelFile)
                }
                selectedLangCode = lang.code
                updateLanguageButton()
                progressBar.visibility = View.GONE
                setBusy(false, "준비 완료 · ${lang.label} (오프라인)")
            } catch (e: Exception) {
                progressBar.visibility = View.GONE
                setBusy(false, "다운로드 실패: ${e.message}")
                Toast.makeText(this@MainActivity, "다운로드 실패: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun switchLanguage(lang: LanguageEntry) {
        setBusy(true, "${lang.label} 모델 불러오는 중...")
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = true

        lifecycleScope.launch {
            try {
                withContext(AsrEngine.dispatcher) {
                    AsrEngine.ensureModelLoadedOnWorker(applicationContext, lang.modelFile)
                }
                selectedLangCode = lang.code
                updateLanguageButton()
                progressBar.visibility = View.GONE
                setBusy(false, "준비 완료 · ${lang.label} (오프라인)")
            } catch (e: Exception) {
                progressBar.visibility = View.GONE
                setBusy(false, "모델 로드 실패: ${e.message}")
            }
        }
    }

    private fun onRecordClicked() {
        if (isRecording.get()) {
            stopRecording()
            return
        }
        if (isBusy) return
        val perm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
        if (perm != PackageManager.PERMISSION_GRANTED) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startRecording()
    }

    private fun startRecording() {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Toast.makeText(this, "마이크 초기화 실패", Toast.LENGTH_SHORT).show()
            return
        }
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf * 2, sampleRate * 2)
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            Toast.makeText(this, "마이크를 열 수 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        isRecording.set(true)
        autoFollowBottom = true
        setStreamingTextLock(true)

        btnRecord.text = "■  녹음 중지"
        btnRecord.setBackgroundColor(Color.parseColor("#DC2626"))
        btnFile.isEnabled = false
        btnLanguage.isEnabled = false
        btnTranslate.isEnabled = false
        btnKeyboard.isEnabled = false
        btnClear.isEnabled = false
        rowMeter.visibility = View.VISIBLE
        tvTimer.text = "00:00"
        audioLevelBar.progress = 0
        tvStatus.text = if (translateMode == TranslateMode.OFF) {
            "실시간 음성 인식 중..."
        } else {
            "실시간 ${translateMode.label} 중..."
        }

        val queue = LinkedBlockingQueue<FloatArray>()
        val startTimeMs = SystemClock.elapsedRealtime()

        val captureThread = Thread({
            val shortBuf = ShortArray(1600) // 100 ms
            try {
                audioRecord.startRecording()
                while (isRecording.get()) {
                    val n = audioRecord.read(shortBuf, 0, shortBuf.size)
                    if (n > 0) {
                        val floats = FloatArray(n)
                        var sumSq = 0.0
                        for (i in 0 until n) {
                            val v = shortBuf[i] / 32768f
                            floats[i] = v
                            sumSq += v * v
                        }
                        queue.offer(floats)
                        val rms = sqrt(sumSq / n)
                        val level = (rms * 420.0).toInt().coerceIn(0, 100)
                        val elapsedSec = ((SystemClock.elapsedRealtime() - startTimeMs) / 1000L).toInt()
                        runOnUiThread {
                            audioLevelBar.progress = level
                            tvTimer.text = String.format("%02d:%02d", elapsedSec / 60, elapsedSec % 60)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { audioRecord.stop() } catch (_: Exception) {}
                audioRecord.release()
                queue.offer(FloatArray(0))
            }
        }, "tinyasr-mic")
        captureThread.start()

        lifecycleScope.launch {
            val baseCommittedCount = committedWords.size
            val baseSegmentCount = translatedSegments.size
            var activeSrcLang = selectedLangCode
            try {
                withContext(AsrEngine.dispatcher) {
                    var sessionHandle = 0L
                    val autoBuffer = mutableListOf<FloatArray>()
                    var autoBufferedSamples = 0

                    if (activeSrcLang != ModelCatalog.AUTO_CODE) {
                        val entry = ModelCatalog.findByCode(activeSrcLang) ?: ModelCatalog.LANGUAGES.first()
                        val mh = AsrEngine.ensureModelLoadedOnWorker(applicationContext, entry.modelFile)
                        activeSrcLang = entry.code
                        sessionHandle = TinyAsrNative.nativeSessionNew(mh, entry.code, 4, false)
                    } else {
                        runOnUiThread { tvStatus.text = "언어 자동 감지 중..." }
                    }

                    suspend fun applyEvents(json: String) {
                        val events = TinyAsrNative.parseSessionEvents(json)
                        if (events.isEmpty()) return
                        val dstLang = targetTranslationLang(activeSrcLang)

                        for (ev in events) {
                            when (ev) {
                                is SessionEvent.Commit -> {
                                    // Translate BEFORE updating UI so tvCommitted never flashes raw English then jumps height!
                                    val chunkText = TinyAsrNative.formatWords(ev.words, false).trim()
                                    val translatedChunk = if (dstLang != null && chunkText.isNotEmpty()) {
                                        try {
                                            withContext(Dispatchers.IO) {
                                                TranslatorManager.translate(chunkText, activeSrcLang, dstLang)
                                            }
                                        } catch (_: Exception) {
                                            chunkText
                                        }
                                    } else null

                                    withContext(Dispatchers.Main.immediate) {
                                        committedWords.addAll(ev.words)
                                        if (translatedChunk != null) {
                                            translatedSegments.add(TranslatedSegment(chunkText, translatedChunk))
                                        }
                                        renderCommitted()
                                    }
                                }
                                is SessionEvent.Replace -> {
                                    val fullText = TinyAsrNative.formatWords(ev.words, false).trim()
                                    val needReplaceSeg = dstLang != null &&
                                        translatedSegments.size == baseSegmentCount &&
                                        fullText.isNotEmpty()
                                    val translatedFull = if (needReplaceSeg) {
                                        try {
                                            withContext(Dispatchers.IO) {
                                                TranslatorManager.translate(fullText, activeSrcLang, dstLang!!)
                                            }
                                        } catch (_: Exception) {
                                            fullText
                                        }
                                    } else null

                                    withContext(Dispatchers.Main.immediate) {
                                        while (committedWords.size > baseCommittedCount) {
                                            committedWords.removeAt(committedWords.lastIndex)
                                        }
                                        committedWords.addAll(ev.words)
                                        if (translatedFull != null) {
                                            translatedSegments.add(TranslatedSegment(fullText, translatedFull))
                                        }
                                        renderCommitted()
                                    }
                                }
                                is SessionEvent.Partial -> {
                                    withContext(Dispatchers.Main.immediate) {
                                        partialOpenWords = ev.open
                                        partialTailWords = ev.tail
                                        if (dstLang == null) {
                                            renderLivePartial()
                                        } else {
                                            val partialSrc = TinyAsrNative.formatWords(ev.open + ev.tail, false).trim()
                                            if (partialSrc != livePartialSource) {
                                                livePartialSource = partialSrc
                                                if (partialSrc.isEmpty()) {
                                                    livePartialTranslated = ""
                                                    partialTranslateJob?.cancel()
                                                    renderLivePartial()
                                                } else {
                                                    val now = SystemClock.elapsedRealtime()
                                                    if (now - lastPartialTranslateMs >= 320L) {
                                                        lastPartialTranslateMs = now
                                                        partialTranslateJob?.cancel()
                                                        partialTranslateJob = lifecycleScope.launch {
                                                            val tr = try {
                                                                withContext(Dispatchers.IO) {
                                                                    TranslatorManager.translate(partialSrc, activeSrcLang, dstLang)
                                                                }
                                                            } catch (_: Exception) {
                                                                ""
                                                            }
                                                            if (livePartialSource == partialSrc) {
                                                                livePartialTranslated = tr
                                                                renderLivePartial()
                                                            }
                                                        }
                                                    } else if (livePartialTranslated.isEmpty()) {
                                                        renderLivePartial()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                is SessionEvent.Eou -> Unit
                            }
                        }
                    }

                    suspend fun startAutoSessionIfReady(force: Boolean) {
                        if (sessionHandle != 0L) return
                        if (!force && autoBufferedSamples < 40000) return
                        val merged = FloatArray(autoBufferedSamples)
                        var off = 0
                        for (arr in autoBuffer) {
                            System.arraycopy(arr, 0, merged, off, arr.size)
                            off += arr.size
                        }
                        val installed = ModelCatalog.installedLanguages(applicationContext)
                        val candidates = installed.joinToString(",") { it.code }
                        val lh = AsrEngine.currentLidHandle()
                        val detected = if (lh != 0L && merged.isNotEmpty()) {
                            TinyAsrNative.nativeLidDetect(lh, merged, merged.size, candidates)
                        } else null
                        val chosenCode = detected?.substringBefore(':') ?: installed.first().code
                        val chosenEntry = ModelCatalog.findByCode(chosenCode) ?: installed.first()
                        val mh = AsrEngine.ensureModelLoadedOnWorker(applicationContext, chosenEntry.modelFile)
                        activeSrcLang = chosenEntry.code
                        sessionHandle = TinyAsrNative.nativeSessionNew(mh, chosenEntry.code, 4, false)
                        runOnUiThread {
                            val probStr = detected?.substringAfter(':')?.toFloatOrNull()
                                ?.let { String.format(" (%.0f%%)", it * 100f) } ?: ""
                            tvStatus.text = "실시간 인식 중 · 자동 감지: ${chosenEntry.label}$probStr"
                        }
                        for (arr in autoBuffer) {
                            applyEvents(TinyAsrNative.nativeSessionPush(sessionHandle, arr, arr.size))
                        }
                        autoBuffer.clear()
                    }

                    try {
                        while (true) {
                            val chunk = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                            if (chunk.isEmpty()) break
                            if (sessionHandle == 0L) {
                                autoBuffer.add(chunk)
                                autoBufferedSamples += chunk.size
                                startAutoSessionIfReady(false)
                            } else {
                                applyEvents(TinyAsrNative.nativeSessionPush(sessionHandle, chunk, chunk.size))
                            }
                        }
                        if (sessionHandle == 0L && autoBufferedSamples > 0) {
                            startAutoSessionIfReady(true)
                        }
                        if (sessionHandle != 0L) {
                            runOnUiThread { tvStatus.text = "최종 문장 보정 중..." }
                            applyEvents(TinyAsrNative.nativeSessionFinish(sessionHandle))
                        }
                    } finally {
                        if (sessionHandle != 0L) {
                            TinyAsrNative.nativeSessionFree(sessionHandle)
                        }
                    }
                }
            } catch (e: Exception) {
                tvStatus.text = "녹음 인식 오류: ${e.message}"
            } finally {
                partialTranslateJob?.cancel()
                partialOpenWords = emptyList()
                partialTailWords = emptyList()
                livePartialSource = ""
                livePartialTranslated = ""
                renderCommitted()
                renderLivePartial()
                setStreamingTextLock(false)
                resetRecordingUi()
            }
        }
    }

    private fun stopRecording() {
        isRecording.set(false)
        btnRecord.isEnabled = false
        tvStatus.text = "녹음 마무리 중..."
    }

    private fun resetRecordingUi() {
        isRecording.set(false)
        btnRecord.isEnabled = true
        btnRecord.text = "●  녹음 시작"
        btnRecord.setBackgroundColor(Color.parseColor("#2563EB"))
        btnFile.isEnabled = true
        btnLanguage.isEnabled = true
        btnTranslate.isEnabled = true
        btnKeyboard.isEnabled = true
        btnClear.isEnabled = true
        rowMeter.visibility = View.GONE
        val modeNote = if (translateMode == TranslateMode.OFF) {
            ModelCatalog.findByCode(selectedLangCode)?.label ?: selectedLangCode
        } else {
            translateMode.label
        }
        tvStatus.text = "완료 · $modeNote (오프라인)"
    }

    private fun transcribeFile(uri: Uri) {
        val displayName = resolveFileName(uri)
        setBusy(true, "파일 디코딩 중: $displayName")
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = true
        clearTranscript()
        setStreamingTextLock(true)

        lifecycleScope.launch {
            val tStart = SystemClock.elapsedRealtime()
            try {
                val chunks = mutableListOf<FloatArray>()
                var totalSamples = 0
                val durationSec = withContext(Dispatchers.IO) {
                    AudioFileDecoder.decodeTo16kMono(applicationContext, uri) { buf, count ->
                        chunks.add(buf.copyOf(count))
                        totalSamples += count
                    }
                }
                if (totalSamples == 0) {
                    throw IllegalStateException("오디오 데이터가 비어 있습니다.")
                }

                val resultMsg = withContext(AsrEngine.dispatcher) {
                    val tInferStart = SystemClock.elapsedRealtime()
                    val targetEntry: LanguageEntry
                    var detectedNote = ""

                    if (selectedLangCode == ModelCatalog.AUTO_CODE) {
                        runOnUiThread { tvStatus.text = "언어 자동 감지 중..." }
                        val sampleCap = minOf(totalSamples, 16000 * 25)
                        val probe = FloatArray(sampleCap)
                        var off = 0
                        for (c in chunks) {
                            val take = minOf(c.size, sampleCap - off)
                            if (take <= 0) break
                            System.arraycopy(c, 0, probe, off, take)
                            off += take
                        }
                        val installed = ModelCatalog.installedLanguages(applicationContext)
                        val candidates = installed.joinToString(",") { it.code }
                        val lh = AsrEngine.currentLidHandle()
                        val det = if (lh != 0L) {
                            TinyAsrNative.nativeLidDetect(lh, probe, probe.size, candidates)
                        } else null
                        val code = det?.substringBefore(':') ?: installed.first().code
                        targetEntry = ModelCatalog.findByCode(code) ?: installed.first()
                        val prob = det?.substringAfter(':')?.toFloatOrNull()
                        detectedNote = if (prob != null) {
                            String.format("자동 감지 %s (%.0f%%) · ", targetEntry.label.substringBefore(" ("), prob * 100f)
                        } else ""
                    } else {
                        targetEntry = ModelCatalog.findByCode(selectedLangCode) ?: ModelCatalog.LANGUAGES.first()
                    }

                    val dstLang = targetTranslationLang(targetEntry.code)
                    if (dstLang != null) {
                        runOnUiThread { tvStatus.text = "번역 모델 준비 중..." }
                        withContext(Dispatchers.IO) {
                            TranslatorManager.ensureReady(targetEntry.code, dstLang)
                        }
                    }

                    val mh = AsrEngine.ensureModelLoadedOnWorker(applicationContext, targetEntry.modelFile)
                    val fileHandle = TinyAsrNative.nativeFileNew(mh, targetEntry.code, 4)

                    suspend fun handlePiece(words: List<AsrWord>) {
                        if (words.isEmpty()) return
                        val pieceText = TinyAsrNative.formatWords(words, false).trim()
                        val translated = if (dstLang != null && pieceText.isNotEmpty()) {
                            try {
                                withContext(Dispatchers.IO) {
                                    TranslatorManager.translate(pieceText, targetEntry.code, dstLang)
                                }
                            } catch (_: Exception) {
                                pieceText
                            }
                        } else null

                        withContext(Dispatchers.Main.immediate) {
                            committedWords.addAll(words)
                            if (translated != null) {
                                translatedSegments.add(TranslatedSegment(pieceText, translated))
                            }
                            renderCommitted()
                        }
                    }

                    try {
                        runOnUiThread {
                            progressBar.isIndeterminate = false
                            progressBar.progress = 0
                            tvStatus.text = "${detectedNote}전사 중: $displayName (${TinyAsrNative.formatTime(durationSec)})"
                        }
                        var pushed = 0
                        for (chunk in chunks) {
                            TinyAsrNative.nativeFilePush(fileHandle, chunk, chunk.size)
                            pushed += chunk.size
                            while (true) {
                                val pieceJson = TinyAsrNative.nativeFileNext(fileHandle) ?: break
                                handlePiece(TinyAsrNative.parseWords(pieceJson))
                            }
                            val pct = ((pushed.toFloat() / totalSamples.toFloat()) * 85f).toInt().coerceIn(0, 95)
                            runOnUiThread { progressBar.progress = pct }
                        }
                        TinyAsrNative.nativeFileFinish(fileHandle)
                        while (true) {
                            val pieceJson = TinyAsrNative.nativeFileNext(fileHandle) ?: break
                            handlePiece(TinyAsrNative.parseWords(pieceJson))
                        }
                    } finally {
                        TinyAsrNative.nativeFileFree(fileHandle)
                    }

                    val inferSec = ((SystemClock.elapsedRealtime() - tInferStart) / 1000.0).coerceAtLeast(0.01)
                    val totalSec = ((SystemClock.elapsedRealtime() - tStart) / 1000.0).coerceAtLeast(0.01)
                    val xrt = durationSec / inferSec
                    val suffix = if (dstLang != null) " → ${dstLang.uppercase()} 번역" else ""
                    String.format(
                        "완료 · %s%s%s (%.1f초 / %.2f초, %.1f× 실시간 · 총 %.2f초)",
                        detectedNote,
                        targetEntry.label.substringBefore(" ("),
                        suffix,
                        durationSec,
                        inferSec,
                        xrt,
                        totalSec
                    )
                }

                progressBar.visibility = View.GONE
                setBusy(false, resultMsg)
            } catch (e: Exception) {
                progressBar.visibility = View.GONE
                setBusy(false, "파일 전사 실패: ${e.message}")
                Toast.makeText(this@MainActivity, "파일 전사 실패: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                setStreamingTextLock(false)
            }
        }
    }

    private fun resolveFileName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return uri.lastPathSegment ?: "audio"
    }

    private fun renderCommitted() {
        val ssb = SpannableStringBuilder()
        if (translateMode == TranslateMode.OFF || translatedSegments.isEmpty()) {
            val committed = TinyAsrNative.formatWords(committedWords, showTimestamps)
            if (committed.isNotEmpty()) ssb.append(committed)
        } else {
            for ((idx, seg) in translatedSegments.withIndex()) {
                if (idx > 0) ssb.append(if (showOriginalWithTranslation) "\n\n" else " ")
                if (showOriginalWithTranslation) {
                    ssb.append(seg.translated).append("\n")
                    val origStart = ssb.length
                    ssb.append(seg.source)
                    ssb.setSpan(
                        ForegroundColorSpan(Color.parseColor("#64748B")),
                        origStart,
                        ssb.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                } else {
                    ssb.append(seg.translated)
                }
            }
        }

        if (ssb.isEmpty()) {
            tvCommitted.text = ""
            tvCommitted.visibility = View.GONE
        } else {
            tvCommitted.text = ssb
            tvCommitted.visibility = View.VISIBLE
        }
        updatePlaceholderVisibility()
        scheduleSmoothFollow()
    }

    private fun renderLivePartial() {
        val ssb = SpannableStringBuilder()
        if (translateMode == TranslateMode.OFF) {
            val partial = TinyAsrNative.formatWords(partialOpenWords + partialTailWords, false)
            if (partial.isNotEmpty()) ssb.append(partial)
        } else if (livePartialSource.isNotEmpty()) {
            val shown = livePartialTranslated.ifBlank { livePartialSource }
            ssb.append(shown)
            if (showOriginalWithTranslation && livePartialTranslated.isNotBlank()) {
                ssb.append("\n")
                val srcStart = ssb.length
                ssb.append(livePartialSource)
                ssb.setSpan(
                    ForegroundColorSpan(Color.parseColor("#64748B")),
                    srcStart,
                    ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        if (ssb.isEmpty()) {
            tvLivePartial.text = ""
            tvLivePartial.visibility = View.GONE
        } else {
            tvLivePartial.text = ssb
            tvLivePartial.visibility = View.VISIBLE
        }
        updatePlaceholderVisibility()
        scheduleSmoothFollow()
    }

    private fun updatePlaceholderVisibility() {
        val hasContent = tvCommitted.visibility == View.VISIBLE || tvLivePartial.visibility == View.VISIBLE
        tvPlaceholder.visibility = if (hasContent) View.GONE else View.VISIBLE
    }

    private fun copyTranscript() {
        val text = if (translateMode != TranslateMode.OFF && translatedSegments.isNotEmpty() && !showOriginalWithTranslation) {
            translatedSegments.joinToString(" ") { it.translated }
        } else {
            tvCommitted.text?.toString()?.trim().orEmpty()
        }
        if (text.isEmpty()) {
            Toast.makeText(this, "복사할 내용이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TinyASR Transcript", text))
        Toast.makeText(this, "클립보드에 복사했습니다.", Toast.LENGTH_SHORT).show()
    }

    private fun shareTranscript() {
        val text = tvCommitted.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "공유할 내용이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "텍스트 공유"))
    }

    private fun setBusy(busy: Boolean, statusMsg: String) {
        isBusy = busy
        tvStatus.text = statusMsg
        btnRecord.isEnabled = !busy
        btnFile.isEnabled = !busy
        btnLanguage.isEnabled = !busy
        btnTranslate.isEnabled = !busy
        btnKeyboard.isEnabled = !busy
    }
}

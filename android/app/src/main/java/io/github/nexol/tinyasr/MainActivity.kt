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
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var btnLanguage: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var scrollTranscript: ScrollView
    private lateinit var tvTranscript: TextView
    private lateinit var btnCopy: MaterialButton
    private lateinit var btnShare: MaterialButton
    private lateinit var btnTimestamp: MaterialButton
    private lateinit var btnClear: MaterialButton
    private lateinit var rowMeter: View
    private lateinit var tvTimer: TextView
    private lateinit var audioLevelBar: LinearProgressIndicator
    private lateinit var btnRecord: MaterialButton
    private lateinit var btnFile: MaterialButton

    // Single native worker thread pinned to big cores for optimal tinyasr performance
    private val asrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tinyasr-worker").apply { priority = Thread.MAX_PRIORITY }
    }
    private val asrDispatcher = asrExecutor.asCoroutineDispatcher()

    private var nativeThreads: Int = 2
    private var loadedModelFile: String? = null
    private var modelHandle: Long = 0L
    private var lidHandle: Long = 0L

    private var selectedLangCode: String = "ko"
    private var showTimestamps: Boolean = false
    private var isBusy: Boolean = false
    private val isRecording = AtomicBoolean(false)

    private val committedWords = mutableListOf<AsrWord>()
    private var partialOpenWords: List<AsrWord> = emptyList()
    private var partialTailWords: List<AsrWord> = emptyList()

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
        tvStatus = findViewById(R.id.tvStatus)
        progressBar = findViewById(R.id.progressBar)
        scrollTranscript = findViewById(R.id.scrollTranscript)
        tvTranscript = findViewById(R.id.tvTranscript)
        btnCopy = findViewById(R.id.btnCopy)
        btnShare = findViewById(R.id.btnShare)
        btnTimestamp = findViewById(R.id.btnTimestamp)
        btnClear = findViewById(R.id.btnClear)
        rowMeter = findViewById(R.id.rowMeter)
        tvTimer = findViewById(R.id.tvTimer)
        audioLevelBar = findViewById(R.id.audioLevelBar)
        btnRecord = findViewById(R.id.btnRecord)
        btnFile = findViewById(R.id.btnFile)

        btnLanguage.setOnClickListener { showLanguageDialog() }
        btnRecord.setOnClickListener { onRecordClicked() }
        btnFile.setOnClickListener {
            if (!isBusy && !isRecording.get()) {
                filePickerLauncher.launch(arrayOf("audio/*", "video/*"))
            }
        }
        btnCopy.setOnClickListener { copyTranscript() }
        btnShare.setOnClickListener { shareTranscript() }
        btnTimestamp.setOnClickListener {
            showTimestamps = !showTimestamps
            btnTimestamp.text = if (showTimestamps) "시간표시 ON" else "시간표시 OFF"
            renderTranscript()
        }
        btnClear.setOnClickListener {
            if (!isRecording.get()) {
                committedWords.clear()
                partialOpenWords = emptyList()
                partialTailWords = emptyList()
                renderTranscript()
            }
        }

        initializeModels()
    }

    override fun onDestroy() {
        isRecording.set(false)
        val mh = modelHandle
        val lh = lidHandle
        modelHandle = 0L
        lidHandle = 0L
        asrExecutor.execute {
            if (mh != 0L) TinyAsrNative.nativeFreeModels(mh)
            if (lh != 0L) TinyAsrNative.nativeLidFree(lh)
        }
        asrExecutor.shutdown()
        super.onDestroy()
    }

    private fun initializeModels() {
        setBusy(true, "온디바이스 모델 준비 중...")
        progressBar.isIndeterminate = true
        progressBar.visibility = View.VISIBLE

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    ModelCatalog.ensureBundledAssets(applicationContext) { msg ->
                        runOnUiThread { tvStatus.text = msg }
                    }
                }
                val info = withContext(asrDispatcher) {
                    val big = TinyAsrNative.nativePinBigCores()
                    nativeThreads = if (big > 0) big.coerceIn(1, 4) else 2
                    val vadPath = ModelCatalog.modelFile(applicationContext, ModelCatalog.VAD_FILE).absolutePath
                    val lidPath = ModelCatalog.modelFile(applicationContext, ModelCatalog.LID_FILE).absolutePath
                    lidHandle = TinyAsrNative.nativeLidLoad(lidPath, vadPath, nativeThreads)
                    ensureModelLoadedOnWorker("ko.tzf")
                    val ver = TinyAsrNative.nativeVersion()
                    Pair(ver, nativeThreads)
                }
                updateLanguageButton()
                progressBar.visibility = View.GONE
                setBusy(false, "준비 완료 · 한국어 (오프라인 · v${info.first}, ${info.second}스레드)")
            } catch (e: Exception) {
                progressBar.visibility = View.GONE
                setBusy(false, "초기화 오류: ${e.message}")
                btnRecord.isEnabled = false
                btnFile.isEnabled = false
            }
        }
    }

    private fun ensureModelLoadedOnWorker(modelFile: String) {
        if (loadedModelFile == modelFile && modelHandle != 0L) return
        if (modelHandle != 0L) {
            TinyAsrNative.nativeFreeModels(modelHandle)
            modelHandle = 0L
            loadedModelFile = null
        }
        val asrPath = ModelCatalog.modelFile(applicationContext, modelFile).absolutePath
        val vadPath = ModelCatalog.modelFile(applicationContext, ModelCatalog.VAD_FILE).absolutePath
        val paraPath = ModelCatalog.modelFile(applicationContext, ModelCatalog.PARA_FILE).absolutePath
        modelHandle = TinyAsrNative.nativeLoadModels(asrPath, vadPath, paraPath, nativeThreads)
        loadedModelFile = modelFile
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
            .filter { it != "ko.tzf" && ModelCatalog.isInstalled(this, it) }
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
                    withContext(asrDispatcher) {
                        if (loadedModelFile == target && modelHandle != 0L) {
                            TinyAsrNative.nativeFreeModels(modelHandle)
                            modelHandle = 0L
                            loadedModelFile = null
                        }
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
                withContext(asrDispatcher) {
                    ensureModelLoadedOnWorker(lang.modelFile)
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
                withContext(asrDispatcher) {
                    ensureModelLoadedOnWorker(lang.modelFile)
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
        btnRecord.text = "■  녹음 중지"
        btnRecord.setBackgroundColor(Color.parseColor("#DC2626"))
        btnFile.isEnabled = false
        btnLanguage.isEnabled = false
        btnClear.isEnabled = false
        rowMeter.visibility = View.VISIBLE
        tvTimer.text = "00:00"
        audioLevelBar.progress = 0
        tvStatus.text = "실시간 음성 인식 중..."

        val queue = LinkedBlockingQueue<FloatArray>()
        val startTimeMs = SystemClock.elapsedRealtime()

        // High-priority audio capture thread (never blocks on inference)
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
                queue.offer(FloatArray(0)) // EOF sentinel
            }
        }, "tinyasr-mic")
        captureThread.start()

        // Inference coroutine on pinned worker thread
        lifecycleScope.launch {
            val baseCommittedCount = committedWords.size
            try {
                withContext(asrDispatcher) {
                    var activeLang = selectedLangCode
                    var sessionHandle = 0L
                    val autoBuffer = mutableListOf<FloatArray>()
                    var autoBufferedSamples = 0

                    if (activeLang != ModelCatalog.AUTO_CODE) {
                        val entry = ModelCatalog.findByCode(activeLang) ?: ModelCatalog.LANGUAGES.first()
                        ensureModelLoadedOnWorker(entry.modelFile)
                        sessionHandle = TinyAsrNative.nativeSessionNew(modelHandle, entry.code, 4, false)
                    } else {
                        runOnUiThread { tvStatus.text = "언어 자동 감지 중..." }
                    }

                    fun applyEvents(json: String) {
                        val events = TinyAsrNative.parseSessionEvents(json)
                        if (events.isEmpty()) return
                        runOnUiThread {
                            for (ev in events) {
                                when (ev) {
                                    is SessionEvent.Commit -> {
                                        committedWords.addAll(ev.words)
                                    }
                                    is SessionEvent.Replace -> {
                                        while (committedWords.size > baseCommittedCount) {
                                            committedWords.removeAt(committedWords.lastIndex)
                                        }
                                        committedWords.addAll(ev.words)
                                    }
                                    is SessionEvent.Partial -> {
                                        partialOpenWords = ev.open
                                        partialTailWords = ev.tail
                                    }
                                    is SessionEvent.Eou -> Unit
                                }
                            }
                            renderTranscript()
                        }
                    }

                    fun startAutoSessionIfReady(force: Boolean) {
                        if (sessionHandle != 0L) return
                        if (!force && autoBufferedSamples < 40000) return // wait ~2.5s
                        val merged = FloatArray(autoBufferedSamples)
                        var off = 0
                        for (arr in autoBuffer) {
                            System.arraycopy(arr, 0, merged, off, arr.size)
                            off += arr.size
                        }
                        val installed = ModelCatalog.installedLanguages(applicationContext)
                        val candidates = installed.joinToString(",") { it.code }
                        val detected = if (lidHandle != 0L && merged.isNotEmpty()) {
                            TinyAsrNative.nativeLidDetect(lidHandle, merged, merged.size, candidates)
                        } else null
                        val chosenCode = detected?.substringBefore(':') ?: installed.first().code
                        val chosenEntry = ModelCatalog.findByCode(chosenCode) ?: installed.first()
                        ensureModelLoadedOnWorker(chosenEntry.modelFile)
                        sessionHandle = TinyAsrNative.nativeSessionNew(modelHandle, chosenEntry.code, 4, false)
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
                            if (chunk.isEmpty()) break // EOF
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
                partialOpenWords = emptyList()
                partialTailWords = emptyList()
                renderTranscript()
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
        btnClear.isEnabled = true
        rowMeter.visibility = View.GONE
        val label = if (selectedLangCode == ModelCatalog.AUTO_CODE) {
            "자동 감지"
        } else {
            ModelCatalog.findByCode(selectedLangCode)?.label ?: selectedLangCode
        }
        tvStatus.text = "완료 · $label (오프라인)"
    }

    private fun transcribeFile(uri: Uri) {
        val displayName = resolveFileName(uri)
        setBusy(true, "파일 디코딩 중: $displayName")
        progressBar.visibility = View.VISIBLE
        progressBar.isIndeterminate = true

        committedWords.clear()
        partialOpenWords = emptyList()
        partialTailWords = emptyList()
        renderTranscript()

        lifecycleScope.launch {
            val tStart = SystemClock.elapsedRealtime()
            try {
                // Step 1: Decode audio/video to 16 kHz mono PCM chunks
                val chunks = mutableListOf<FloatArray>()
                var totalSamples = 0
                val durationSec = withContext(Dispatchers.IO) {
                    AudioFileDecoder.decodeTo16kMono(applicationContext, uri) { buf, count ->
                        val copy = buf.copyOf(count)
                        chunks.add(copy)
                        totalSamples += count
                    }
                }
                if (totalSamples == 0) {
                    throw IllegalStateException("오디오 데이터가 비어 있습니다.")
                }

                // Step 2: Run tinyasr_file transcription on pinned worker thread
                val resultMsg = withContext(asrDispatcher) {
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
                        val det = if (lidHandle != 0L) {
                            TinyAsrNative.nativeLidDetect(lidHandle, probe, probe.size, candidates)
                        } else null
                        val code = det?.substringBefore(':') ?: installed.first().code
                        targetEntry = ModelCatalog.findByCode(code) ?: installed.first()
                        val prob = det?.substringAfter(':')?.toFloatOrNull()
                        detectedNote = if (prob != null) {
                            String.format("자동 감지 %s (%.0f%%) · ", targetEntry.label.substringBefore(" ("), prob * 100f)
                        } else {
                            ""
                        }
                    } else {
                        targetEntry = ModelCatalog.findByCode(selectedLangCode) ?: ModelCatalog.LANGUAGES.first()
                    }

                    ensureModelLoadedOnWorker(targetEntry.modelFile)
                    val fileHandle = TinyAsrNative.nativeFileNew(modelHandle, targetEntry.code, 4)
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
                                val words = TinyAsrNative.parseWords(pieceJson)
                                if (words.isNotEmpty()) {
                                    runOnUiThread {
                                        committedWords.addAll(words)
                                        renderTranscript()
                                    }
                                }
                            }
                            val pct = ((pushed.toFloat() / totalSamples.toFloat()) * 85f).toInt().coerceIn(0, 95)
                            runOnUiThread { progressBar.progress = pct }
                        }
                        TinyAsrNative.nativeFileFinish(fileHandle)
                        while (true) {
                            val pieceJson = TinyAsrNative.nativeFileNext(fileHandle) ?: break
                            val words = TinyAsrNative.parseWords(pieceJson)
                            if (words.isNotEmpty()) {
                                runOnUiThread {
                                    committedWords.addAll(words)
                                    renderTranscript()
                                }
                            }
                        }
                    } finally {
                        TinyAsrNative.nativeFileFree(fileHandle)
                    }

                    val inferSec = ((SystemClock.elapsedRealtime() - tInferStart) / 1000.0).coerceAtLeast(0.01)
                    val totalSec = ((SystemClock.elapsedRealtime() - tStart) / 1000.0).coerceAtLeast(0.01)
                    val xrt = durationSec / inferSec
                    String.format(
                        "완료 · %s%s (%.1f초 오디오 / 추론 %.2f초, %.1f× 실시간 · 총 %.2f초)",
                        detectedNote,
                        targetEntry.label.substringBefore(" ("),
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

    private fun renderTranscript() {
        val committed = TinyAsrNative.formatWords(committedWords, showTimestamps)
        val partialList = partialOpenWords + partialTailWords
        val partial = TinyAsrNative.formatWords(partialList, false)

        if (committed.isEmpty() && partial.isEmpty()) {
            tvTranscript.text = ""
            return
        }

        val ssb = SpannableStringBuilder()
        if (committed.isNotEmpty()) {
            ssb.append(committed)
        }
        if (partial.isNotEmpty()) {
            if (ssb.isNotEmpty() && !ssb.endsWith("\n") && !ssb.endsWith(" ")) {
                ssb.append(if (showTimestamps) "\n" else " ")
            }
            val start = ssb.length
            ssb.append(partial)
            ssb.setSpan(
                ForegroundColorSpan(Color.parseColor("#64748B")),
                start,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        tvTranscript.text = ssb
        scrollTranscript.post { scrollTranscript.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyTranscript() {
        val text = tvTranscript.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "복사할 내용이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TinyASR Transcript", text))
        Toast.makeText(this, "클립보드에 복사했습니다.", Toast.LENGTH_SHORT).show()
    }

    private fun shareTranscript() {
        val text = tvTranscript.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "공유할 내용이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "전사 텍스트 공유"))
    }

    private fun setBusy(busy: Boolean, statusMsg: String) {
        isBusy = busy
        tvStatus.text = statusMsg
        btnRecord.isEnabled = !busy
        btnFile.isEnabled = !busy
        btnLanguage.isEnabled = !busy
    }
}

package io.github.nexol.tinyasr

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class ImeVoiceMode(
    val buttonLabel: String,
    val micPrompt: String,
    val hintText: String,
    val asrLang: String,
    val modelFile: String,
    val translateTo: String?
) {
    EN_TO_KO(
        buttonLabel = "영 → 한 번역",
        micPrompt = "●  영어로 말하기",
        hintText = "영어로 말하면 입력창에 한국어로 실시간 타이핑됩니다",
        asrLang = "en",
        modelFile = "en-ru-uk.tzf",
        translateTo = "ko"
    ),
    KO_TO_EN(
        buttonLabel = "한 → 영 번역",
        micPrompt = "●  한국어로 말하기",
        hintText = "한국어로 말하면 입력창에 영어로 실시간 타이핑됩니다",
        asrLang = "ko",
        modelFile = "ko.tzf",
        translateTo = "en"
    ),
    KO_TO_ZH(
        buttonLabel = "한 → 중 번역",
        micPrompt = "●  한국어로 말하기",
        hintText = "한국어로 말하면 입력창에 중국어(간체)로 실시간 타이핑됩니다",
        asrLang = "ko",
        modelFile = "ko.tzf",
        translateTo = "zh"
    ),
    ZH_TO_KO(
        buttonLabel = "중 → 한 번역",
        micPrompt = "●  중국어로 말하기",
        hintText = "중국어로 말하면 입력창에 한국어로 실시간 타이핑됩니다",
        asrLang = "zh-Hans",
        modelFile = "zh.tzf",
        translateTo = "ko"
    ),
    KO_TO_JA(
        buttonLabel = "한 → 일 번역",
        micPrompt = "●  한국어로 말하기",
        hintText = "한국어로 말하면 입력창에 일본어로 실시간 타이핑됩니다",
        asrLang = "ko",
        modelFile = "ko.tzf",
        translateTo = "ja"
    ),
    JA_TO_KO(
        buttonLabel = "일 → 한 번역",
        micPrompt = "●  일본어로 말하기",
        hintText = "일본어로 말하면 입력창에 한국어로 실시간 타이핑됩니다",
        asrLang = "ja",
        modelFile = "ja.tzf",
        translateTo = "ko"
    ),
    KO_DIRECT(
        buttonLabel = "한국어 받아쓰기",
        micPrompt = "●  한국어로 말하기",
        hintText = "한국어로 말하면 입력창에 바로 받아쓰기됩니다",
        asrLang = "ko",
        modelFile = "ko.tzf",
        translateTo = null
    ),
    EN_DIRECT(
        buttonLabel = "영어 받아쓰기",
        micPrompt = "●  영어로 말하기",
        hintText = "영어로 말하면 입력창에 바로 받아쓰기됩니다",
        asrLang = "en",
        modelFile = "en-ru-uk.tzf",
        translateTo = null
    )
}

class TinyAsrImeService : InputMethodService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val isRecording = AtomicBoolean(false)

    private var btnMode: Button? = null
    private var tvStatus: TextView? = null
    private var tvPreview: TextView? = null
    private var btnMic: Button? = null

    private var currentMode: ImeVoiceMode = ImeVoiceMode.EN_TO_KO
    private var lastPartialTranslateMs: Long = 0L
    private var partialJob: Job? = null
    private var preloadJob: Job? = null

    override fun onCreateInputView(): View {
        val view = layoutInflater.inflate(R.layout.ime_view, null)
        btnMode = view.findViewById(R.id.imeBtnMode)
        tvStatus = view.findViewById(R.id.imeTvStatus)
        tvPreview = view.findViewById(R.id.imeTvPreview)
        btnMic = view.findViewById(R.id.imeBtnMic)

        val btnSwitchKb: Button = view.findViewById(R.id.imeBtnSwitchKb)
        val btnSpace: Button = view.findViewById(R.id.imeBtnSpace)
        val btnEnter: Button = view.findViewById(R.id.imeBtnEnter)
        val btnBackspace: Button = view.findViewById(R.id.imeBtnBackspace)

        btnMode?.setOnClickListener {
            if (!isRecording.get()) {
                val modes = ImeVoiceMode.entries
                currentMode = modes[(currentMode.ordinal + 1) % modes.size]
                updateModeUi()
                preloadCurrentMode()
            }
        }

        btnMic?.setOnClickListener {
            if (isRecording.get()) {
                stopVoiceTyping()
            } else {
                startVoiceTyping()
            }
        }

        btnSwitchKb.setOnClickListener {
            stopVoiceTyping()
            val switched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToPreviousInputMethod()
            } else {
                false
            }
            if (!switched) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }

        btnSpace.setOnClickListener {
            currentInputConnection?.commitText(" ", 1)
        }

        btnEnter.setOnClickListener {
            val ic = currentInputConnection ?: return@setOnClickListener
            val info = currentInputEditorInfo
            val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
            val multiline = info != null &&
                (info.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
            if (!multiline && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                ic.performEditorAction(action)
            } else {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
        }

        btnBackspace.setOnClickListener {
            currentInputConnection?.deleteSurroundingText(1, 0)
        }
        btnBackspace.setOnLongClickListener {
            currentInputConnection?.deleteSurroundingText(20, 0)
            true
        }

        updateModeUi()
        preloadCurrentMode()
        return view
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopVoiceTyping()
        super.onFinishInputView(finishingInput)
    }

    override fun onDestroy() {
        isRecording.set(false)
        partialJob?.cancel()
        preloadJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun updateModeUi() {
        btnMode?.text = currentMode.buttonLabel
        if (!isRecording.get()) {
            btnMic?.text = currentMode.micPrompt
            btnMic?.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2563EB"))
            tvPreview?.text = currentMode.hintText
        }
    }

    private suspend fun ensureModeModelsReady(mode: ImeVoiceMode) {
        withContext(Dispatchers.IO) {
            if (!ModelCatalog.isInstalled(applicationContext, mode.modelFile) &&
                !ModelCatalog.isBundledFile(mode.modelFile)
            ) {
                ModelCatalog.downloadModel(applicationContext, mode.modelFile) { dl, total ->
                    scope.launch {
                        if (dl < 0) {
                            tvStatus?.text = "${mode.buttonLabel} 모델 압축 해제 중..."
                        } else if (total > 0) {
                            val pct = ((dl * 100) / total).toInt().coerceIn(0, 100)
                            tvStatus?.text = "${mode.buttonLabel} 음성 모델 다운로드 중 ($pct%)"
                        }
                    }
                }
            }
            AsrEngine.ensureInitialized(applicationContext, mode.modelFile) { msg ->
                scope.launch { tvStatus?.text = msg }
            }
            if (mode.translateTo != null) {
                scope.launch { tvStatus?.text = "오프라인 번역 모델 확인 중..." }
                TranslatorManager.ensureReady(mode.asrLang, mode.translateTo)
            }
        }
    }

    private fun preloadCurrentMode() {
        val mode = currentMode
        preloadJob?.cancel()
        preloadJob = scope.launch {
            try {
                tvStatus?.text = "모델 준비 중..."
                ensureModeModelsReady(mode)
                if (!isRecording.get() && currentMode == mode) {
                    tvStatus?.text = "준비 완료 · ${mode.buttonLabel}"
                }
            } catch (e: Exception) {
                if (currentMode == mode) {
                    tvStatus?.text = "준비 오류: ${e.message}"
                }
            }
        }
    }

    private fun startVoiceTyping() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            tvStatus?.text = "마이크 권한 필요 — 앱에서 허용해 주세요"
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        }

        val mode = currentMode
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            tvStatus?.text = "마이크 초기화 실패"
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
            tvStatus?.text = "마이크를 열 수 없습니다"
            return
        }

        isRecording.set(true)
        btnMic?.text = "■  말하기 중지"
        btnMic?.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#DC2626"))
        btnMode?.isEnabled = false
        tvStatus?.text = "${mode.buttonLabel} 듣는 중..."
        tvPreview?.text = "듣고 있습니다..."

        val queue = LinkedBlockingQueue<FloatArray>()

        Thread({
            val shortBuf = ShortArray(1600) // 100 ms
            try {
                audioRecord.startRecording()
                while (isRecording.get()) {
                    val n = audioRecord.read(shortBuf, 0, shortBuf.size)
                    if (n > 0) {
                        val floats = FloatArray(n)
                        for (i in 0 until n) floats[i] = shortBuf[i] / 32768f
                        queue.offer(floats)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { audioRecord.stop() } catch (_: Exception) {}
                audioRecord.release()
                queue.offer(FloatArray(0))
            }
        }, "tinyasr-ime-mic").start()

        scope.launch {
            try {
                ensureModeModelsReady(mode)

                withContext(AsrEngine.dispatcher) {
                    val mh = AsrEngine.ensureModelLoadedOnWorker(applicationContext, mode.modelFile)
                    val sessionHandle = TinyAsrNative.nativeSessionNew(mh, mode.asrLang, 4, false)
                    var committedWordCount = 0

                    suspend fun translateIfNeeded(raw: String): String {
                        val dst = mode.translateTo ?: return raw
                        if (raw.isBlank()) return ""
                        return try {
                            withContext(Dispatchers.IO) {
                                TranslatorManager.translate(raw, mode.asrLang, dst)
                            }
                        } catch (_: Exception) {
                            raw
                        }
                    }

                    suspend fun handleJson(json: String) {
                        val events = TinyAsrNative.parseSessionEvents(json)
                        for (ev in events) {
                            when (ev) {
                                is SessionEvent.Commit -> {
                                    committedWordCount += ev.words.size
                                    val src = TinyAsrNative.formatWords(ev.words, false).trim()
                                    if (src.isNotEmpty()) {
                                        val outText = translateIfNeeded(src)
                                        withContext(Dispatchers.Main.immediate) {
                                            partialJob?.cancel()
                                            tvPreview?.text = if (mode.translateTo != null) {
                                                "${mode.asrLang.uppercase()}: $src"
                                            } else src
                                            currentInputConnection?.commitText("$outText ", 1)
                                        }
                                    }
                                }
                                is SessionEvent.Replace -> {
                                    if (ev.words.size > committedWordCount) {
                                        val extra = ev.words.subList(committedWordCount, ev.words.size)
                                        committedWordCount = ev.words.size
                                        val src = TinyAsrNative.formatWords(extra, false).trim()
                                        if (src.isNotEmpty()) {
                                            val outText = translateIfNeeded(src)
                                            withContext(Dispatchers.Main.immediate) {
                                                currentInputConnection?.commitText("$outText ", 1)
                                            }
                                        }
                                    }
                                }
                                is SessionEvent.Partial -> {
                                    val partialSrc = TinyAsrNative.formatWords(ev.open + ev.tail, false).trim()
                                    withContext(Dispatchers.Main.immediate) {
                                        if (partialSrc.isEmpty()) {
                                            currentInputConnection?.setComposingText("", 1)
                                        } else {
                                            tvPreview?.text = if (mode.translateTo != null) {
                                                "${mode.asrLang.uppercase()}: $partialSrc"
                                            } else partialSrc

                                            if (mode.translateTo == null) {
                                                currentInputConnection?.setComposingText(partialSrc, 1)
                                            } else {
                                                val now = SystemClock.elapsedRealtime()
                                                if (now - lastPartialTranslateMs >= 300L) {
                                                    lastPartialTranslateMs = now
                                                    partialJob?.cancel()
                                                    partialJob = scope.launch {
                                                        val tr = translateIfNeeded(partialSrc)
                                                        if (isRecording.get() && tr.isNotBlank()) {
                                                            currentInputConnection?.setComposingText(tr, 1)
                                                        }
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

                    try {
                        while (true) {
                            val chunk = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                            if (chunk.isEmpty()) break
                            handleJson(TinyAsrNative.nativeSessionPush(sessionHandle, chunk, chunk.size))
                        }
                        withContext(Dispatchers.Main.immediate) {
                            tvStatus?.text = "최종 번역 입력 중..."
                        }
                        handleJson(TinyAsrNative.nativeSessionFinish(sessionHandle))
                    } finally {
                        TinyAsrNative.nativeSessionFree(sessionHandle)
                    }
                }
            } catch (e: Exception) {
                tvStatus?.text = "오류: ${e.message}"
            } finally {
                partialJob?.cancel()
                currentInputConnection?.finishComposingText()
                isRecording.set(false)
                btnMode?.isEnabled = true
                updateModeUi()
                tvStatus?.text = "완료 · ${mode.buttonLabel}"
            }
        }
    }

    private fun stopVoiceTyping() {
        if (isRecording.getAndSet(false)) {
            tvStatus?.text = "마무리 중..."
        }
    }
}

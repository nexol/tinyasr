package io.github.nexol.tinyasr

import android.content.Context
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Shared thread-safe holder for native tinyasr & tinylid models used by both
 * MainActivity and TinyAsrImeService, pinned to Android big cores.
 */
object AsrEngine {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tinyasr-worker").apply { priority = Thread.MAX_PRIORITY }
    }
    val dispatcher = executor.asCoroutineDispatcher()

    @Volatile var initialized: Boolean = false
        private set
    @Volatile var nativeThreads: Int = 2
        private set
    @Volatile var nativeVersion: Int = 0
        private set

    private var loadedModelFile: String? = null
    private var modelHandle: Long = 0L
    private var lidHandle: Long = 0L

    suspend fun ensureInitialized(
        context: Context,
        initialModelFile: String = "ko.tzf",
        onProgress: (String) -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        ModelCatalog.ensureBundledAssets(appCtx, onProgress)
        withContext(dispatcher) {
            if (!initialized) {
                val big = TinyAsrNative.nativePinBigCores()
                nativeThreads = if (big > 0) big.coerceIn(1, 4) else 2
                nativeVersion = TinyAsrNative.nativeVersion()
                val vadPath = ModelCatalog.modelFile(appCtx, ModelCatalog.VAD_FILE).absolutePath
                val lidPath = ModelCatalog.modelFile(appCtx, ModelCatalog.LID_FILE).absolutePath
                lidHandle = TinyAsrNative.nativeLidLoad(lidPath, vadPath, nativeThreads)
                initialized = true
            }
            ensureModelLoadedOnWorker(appCtx, initialModelFile)
        }
    }

    fun ensureModelLoadedOnWorker(context: Context, modelFile: String): Long {
        if (loadedModelFile == modelFile && modelHandle != 0L) return modelHandle
        if (modelHandle != 0L) {
            TinyAsrNative.nativeFreeModels(modelHandle)
            modelHandle = 0L
            loadedModelFile = null
        }
        val appCtx = context.applicationContext
        val asrPath = ModelCatalog.modelFile(appCtx, modelFile).absolutePath
        val vadPath = ModelCatalog.modelFile(appCtx, ModelCatalog.VAD_FILE).absolutePath
        val paraPath = ModelCatalog.modelFile(appCtx, ModelCatalog.PARA_FILE).absolutePath
        modelHandle = TinyAsrNative.nativeLoadModels(asrPath, vadPath, paraPath, nativeThreads)
        loadedModelFile = modelFile
        return modelHandle
    }

    fun unloadIfLoadedOnWorker(modelFile: String) {
        if (loadedModelFile == modelFile && modelHandle != 0L) {
            TinyAsrNative.nativeFreeModels(modelHandle)
            modelHandle = 0L
            loadedModelFile = null
        }
    }

    fun currentModelHandle(): Long = modelHandle
    fun currentLidHandle(): Long = lidHandle
}

package com.ai.assistance.operit.api.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.OperitPaths
import java.io.File
import com.ai.assistance.operit.util.AssetCopyUtils
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.log10

/**
 * 基于 sherpa-onnx 离线 Whisper 的本地语音识别实现 (vc61)
 *
 * 与流式 zipformer (SherpaOnnxSpeechProvider) 的关键差异：
 * - Whisper 是离线（非流式）引擎：录音期间仅累积 PCM 缓冲并回播音量电平，
 *   stopRecognition() 时把整段缓冲一次性送入引擎解码。无 endpoint 检测、无部分结果。
 * - 模型：sherpa-onnx-whisper-tiny（multilingual，int8 量化）
 *   tiny-encoder.int8.onnx ~12.9MB + tiny-decoder.int8.onnx ~89.9MB + tiny-tokens.txt
 *   模型经 app/build.gradle.kts 的 stt-model-assets manifest 在构建期自动下载校验，
 *   随 assets 打包，运行时经 AssetCopyUtils 惰性解压（同 zh-14M 流式模型机制）。
 * - 配置：language=zh、task=transcribe、tailPaddings=1000、numThreads=2、provider=cpu。
 *
 * SpeechService.recognize(FloatArray) 接口注释预留的 WhisperSpeechProvider 名称即本类。
 */
@SuppressLint("MissingPermission")
class WhisperSpeechProvider(private val context: Context) : SpeechService {
    companion object {
        private const val TAG = "WhisperSpeechProvider"
        // 模型资产路径（与 app/build.gradle.kts 的 stt-model-assets manifest targetPath 一致）
        private const val MODEL_ASSET_DIR = "models/sherpa-onnx/whisper-tiny"
        private const val MODEL_DIR_NAME = "whisper-tiny"
        // 模型文件名（manifest 中源文件即此名，未重命名）
        private const val ENCODER_FILE = "tiny-encoder.int8.onnx"
        private const val DECODER_FILE = "tiny-decoder.int8.onnx"
        private const val TOKENS_FILE = "tiny-tokens.txt"
        // 录音缓冲上限：60 秒 16kHz PCM16（约 1.92MB shorts），防止无限录音内存膨胀
        private const val MAX_BUFFERED_SAMPLES = 16000 * 60
    }
    private var recognizer: com.k2fsa.sherpa.onnx.OfflineRecognizer? = null
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default)

    // 離線緩衝：錄音期間僅累積 PCM 段，stop 時一次性 decode
    // 同步點約定：寫入只發生在錄音 job 內，stop 在 join 之後讀取
    @Volatile
    private var bufferedSegments: List<ShortArray> = emptyList()
    @Volatile
    private var bufferedSampleCount = 0

    private fun clearAndReleaseAudioRecord() {
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "Error stopping AudioRecord", e)
            }
            try {
                record.release()
            } catch (e: Exception) {
                AppLogger.w(TAG, "Error releasing AudioRecord", e)
            }
        }
    }

    private val _recognitionState = MutableStateFlow(SpeechService.RecognitionState.UNINITIALIZED)
    override val currentState: SpeechService.RecognitionState
        get() = _recognitionState.value
    override val recognitionStateFlow: StateFlow<SpeechService.RecognitionState> =
            _recognitionState.asStateFlow()

    private val _recognitionResult = MutableStateFlow(SpeechService.RecognitionResult(""))
    override val recognitionResultFlow: StateFlow<SpeechService.RecognitionResult> =
            _recognitionResult.asStateFlow()

    private val _recognitionError = MutableStateFlow(SpeechService.RecognitionError(0, ""))
    override val recognitionErrorFlow: StateFlow<SpeechService.RecognitionError> =
            _recognitionError.asStateFlow()

    private val _isInitialized = MutableStateFlow(false)
    override val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    // 音量級別Flow實現
    private val _volumeLevelFlow = MutableStateFlow(0f)
    override val volumeLevelFlow: StateFlow<Float> = _volumeLevelFlow.asStateFlow()

    override val isRecognizing: Boolean
        get() = currentState == SpeechService.RecognitionState.RECOGNIZING

    // 音量計算相關常量
    private val VOLUME_SMOOTHING_FACTOR = 0.1f
    private var currentVolume = 0f

    private val initializeMutex = Mutex()
    private val recognitionMutex = Mutex()

    override suspend fun initialize(): Boolean {
        if (isInitialized.value) return true
        return initializeMutex.withLock {
            if (isInitialized.value) return@withLock true
            AppLogger.d(TAG, "Initializing sherpa-onnx whisper...")
            try {
                // fix(vc59) 同款：模型複製(約100MB)與 ONNX 載入包進 NonCancellable——
                // 協程取消曾把初始化 攔腰截斷，被下方catch(Exception)吞成假失敗
                withContext(Dispatchers.IO + NonCancellable) {
                    createRecognizer()
                    if (recognizer != null) {
                        AppLogger.d(TAG, "whisper recognizer initialized successfully")
                        _isInitialized.value = true
                        _recognitionState.value = SpeechService.RecognitionState.IDLE
                        true
                    } else {
                        AppLogger.e(TAG, "Failed to create whisper recognizer")
                        _recognitionState.value = SpeechService.RecognitionState.ERROR
                        _recognitionError.value =
                            SpeechService.RecognitionError(-1, "Failed to initialize recognizer")
                        cleanupPartialModelDir()
                        false
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 取消不是失敗——原樣上拋，不標ERROR、不寫錯誤流，下次可乾淨重試
                AppLogger.w(TAG, "whisper init cancelled, will retry cleanly next time")
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to initialize whisper recognizer", e)
                _recognitionState.value = SpeechService.RecognitionState.ERROR
                _recognitionError.value =
                        SpeechService.RecognitionError(-1, e.message ?: "Unknown error")
                cleanupPartialModelDir()
                false
            }
        }
    }

    private fun createRecognizer() {
        val localModelDir: File
        try {
            val targetDir = File(OperitPaths.sherpaOnnxModelsDir(context), MODEL_DIR_NAME)
            localModelDir = AssetCopyUtils.copyAssetDirRecursive(
                context,
                MODEL_ASSET_DIR,
                targetDir
            )
        } catch (e: IOException) {
            AppLogger.e(TAG, "Failed to copy model assets.", e)
            _recognitionState.value = SpeechService.RecognitionState.ERROR
            _recognitionError.value =
                    SpeechService.RecognitionError(-1, "Failed to prepare model files.")
            return
        }

        // 離線 OfflineRecognizerConfig：featConfig(16000/80) + whisper 模型組
        val featConfig = com.k2fsa.sherpa.onnx.FeatureConfig(
            sampleRate = 16000,
            featureDim = 80
        )

        val modelConfig = com.k2fsa.sherpa.onnx.OfflineModelConfig(
            whisper = com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig(
                encoder = "$localModelDir/$ENCODER_FILE",
                decoder = "$localModelDir/$DECODER_FILE",
                language = "zh",
                task = "transcribe",
                tailPaddings = 1000
            ),
            numThreads = 2,
            debug = false,
            provider = "cpu",
            tokens = "$localModelDir/$TOKENS_FILE"
        )

        val recognizerConfig = com.k2fsa.sherpa.onnx.OfflineRecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            decodingMethod = "greedy_search"
        )
        // v1.10.11 API：建構即建立（assetManager 空走 newFromFile）
        recognizer = com.k2fsa.sherpa.onnx.OfflineRecognizer(config = recognizerConfig)
    }

    /** fix(vc59) 同款：清理可能殘缺的模型目錄（複製中斷/載入失敗後，保證下次全量重重製） */
    private fun cleanupPartialModelDir() {
        try {
            val dir = File(OperitPaths.sherpaOnnxModelsDir(context), MODEL_DIR_NAME)
            if (dir.exists()) {
                dir.deleteRecursively()
                AppLogger.w(TAG, "Cleaned partial model dir: ${dir.absolutePath}")
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to clean partial model dir", e)
        }
    }

    /**
     * 計算音訊緩衝區的音量級別
     */
    private fun calculateVolumeLevel(buffer: ShortArray, size: Int): Float {
        if (size <= 0) return 0f
        var sum = 0.0
        for (i in 0 until size) {
            sum += abs(buffer[i].toDouble())
        }
        val average = sum / size
        val maxAmplitude = 32768.0
        val db = if (average > 0) 20 * log10(average / maxAmplitude) else -160.0
        val normalizedDb = (db + 60.0) / 60.0
        val volume = normalizedDb.coerceIn(0.0, 1.0).toFloat()
        currentVolume = currentVolume * (1 - VOLUME_SMOOTHING_FACTOR) + volume * VOLUME_SMOOTHING_FACTOR
        return currentVolume
    }

    /**
     * 離線解碼：拼接緩衝段 → Float PCM → 單次 decode → 取回最終文本
     * 呼叫點：stop 的 join 之後（緩衝寫入已終結）、recognize(FloatArray)（單線程臨時用）
     */
    private fun decodeBufferedPcm(segments: List<ShortArray>, totalSamples: Int): String {
        if (totalSamples <= 0) return ""
        try {
            val merged = ShortArray(totalSamples)
            var offset = 0
            for (seg in segments) {
                val copyLen = minOf(seg.size, totalSamples - offset)
                if (copyLen <= 0) break
                System.arraycopy(seg, 0, merged, offset, copyLen)
                offset += copyLen
            }
            val recognizerInstance = recognizer ?: return ""
            val tempStream = recognizerInstance.createStream()
            try {
                val samples = FloatArray(merged.size) { i -> merged[i] / 32768.0f }
                tempStream.acceptWaveform(samples, 16000)
                recognizerInstance.decode(tempStream)
                val result = recognizerInstance.getResult(tempStream)
                return result.text
            } finally {
                tempStream.release()
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "decodeBufferedPcm failed", e)
            return ""
        }
    }

    override suspend fun startRecognition(
            languageCode: String,
            continuousMode: Boolean,
            partialResults: Boolean,
            audioSource: Int,
    ): Boolean {
        return recognitionMutex.withLock {
            if (!isInitialized.value) {
                if (!initialize()) return@withLock false
            }
            if (
                currentState == SpeechService.RecognitionState.PREPARING ||
                    currentState == SpeechService.RecognitionState.PROCESSING ||
                    currentState == SpeechService.RecognitionState.RECOGNIZING ||
                    recordingJob?.isActive == true
            ) {
                return@withLock false
            }
            // 防禦性清理
            clearAndReleaseAudioRecord()
            _recognitionState.value = SpeechService.RecognitionState.PREPARING
            // 清空上一輪結果
            _recognitionResult.value = SpeechService.RecognitionResult(text = "", isFinal = false, confidence = 0f)
            // 離線引擎：preroll 直接併入緩衝（上限封頂），與本次錄音最後一次性 decode
            val pendingPcm = SpeechPrerollStore.consumePending()
            if (pendingPcm != null && pendingPcm.isNotEmpty()) {
                val room = MAX_BUFFERED_SAMPLES - bufferedSampleCount
                if (room > 0) {
                    val capped = if (pendingPcm.size > room) pendingPcm.copyOf(room) else pendingPcm
                    bufferedSegments = bufferedSegments + listOf(capped)
                    bufferedSampleCount += capped.size
                    AppLogger.d(TAG, "Applied preroll into buffer: samples=${capped.size}")
                } else {
                    AppLogger.w(TAG, "Buffer full, preroll dropped")
                }
            }
            val sampleRateInHz = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufferSize = AudioRecord.getMinBufferSize(sampleRateInHz, channelConfig, audioFormat)

            if (minBufferSize <= 0) {
                AppLogger.e(TAG, "AudioRecord.getMinBufferSize returned invalid size: $minBufferSize")
                _recognitionState.value = SpeechService.RecognitionState.ERROR
                _recognitionError.value = SpeechService.RecognitionError(-2, "Invalid AudioRecord buffer size")
                return@withLock false
            }

            audioRecord =
                    AudioRecord(
                            audioSource,
                            sampleRateInHz,
                            channelConfig,
                            audioFormat,
                            minBufferSize * 2
                    )
            val recordInstance = audioRecord
            if (recordInstance == null || recordInstance.state != AudioRecord.STATE_INITIALIZED) {
                AppLogger.e(TAG, "AudioRecord is not initialized (state=${recordInstance?.state})")
                clearAndReleaseAudioRecord()
                _recognitionState.value = SpeechService.RecognitionState.ERROR
                _recognitionError.value = SpeechService.RecognitionError(-3, "AudioRecord not initialized")
                return@withLock false
            }
            try {
                recordInstance.startRecording()
            } catch (e: Exception) {
                AppLogger.e(TAG, "AudioRecord.startRecording failed", e)
                clearAndReleaseAudioRecord()
                _recognitionState.value = SpeechService.RecognitionState.ERROR
                _recognitionError.value = SpeechService.RecognitionError(-4, e.message ?: "AudioRecord start failed")
                return@withLock false
            }
            // 離線引擎：不建流，錄音僅累積緩衝；stop 時一次性 decode
            _recognitionState.value = SpeechService.RecognitionState.RECOGNIZING
            currentVolume = 0f
            _volumeLevelFlow.value = 0f
            AppLogger.d(TAG, "Started recording")
            recordingJob =
                    scope.launch {
                        var overflowed = false
                        try {
                            val audioBuffer = ShortArray(minBufferSize)
                            while (isActive &&
                                    _recognitionState.value == SpeechService.RecognitionState.RECOGNIZING
                            ) {
                                val ret = try {
                                    audioRecord?.read(audioBuffer, 0, audioBuffer.size) ?: 0
                                } catch (e: Exception) {
                                    AppLogger.w(TAG, "AudioRecord.read failed", e)
                                    break
                                }
                                if (ret <= 0) break
                                SpeechPrerollStore.appendPcm(audioBuffer, ret)
                                val volumeLevel = calculateVolumeLevel(audioBuffer, ret)
                                _volumeLevelFlow.value = volumeLevel
                                // 離線引擎：錄音僅累積 PCM 段，stop 時一次性 decode
                                if (bufferedSampleCount + ret <= MAX_BUFFERED_SAMPLES) {
                                    bufferedSegments = bufferedSegments + listOf(audioBuffer.copyOf(ret))
                                    bufferedSampleCount += ret
                                } else {
                                    overflowed = true
                                    AppLogger.w(
                                            TAG,
                                            "Buffer overflow: ${bufferedSampleCount + ret} > $MAX_BUFFERED_SAMPLES"
                                    )
                                    break
                                }
                            }
                        } catch (e: Exception) {
                            AppLogger.e(TAG, "Recording loop failed", e)
                        } finally {
                            if (overflowed) {
                                // 錄音緩衝溢出：錄音 job 自行完成收尾（一次性 decode）
                                _recognitionState.value = SpeechService.RecognitionState.PROCESSING
                                val text = decodeBufferedPcm(bufferedSegments, bufferedSampleCount)
                                _recognitionResult.value =
                                        SpeechService.RecognitionResult(text = text, isFinal = true, confidence = 1.0f)
                                bufferedSegments = emptyList()
                                bufferedSampleCount = 0
                                clearAndReleaseAudioRecord()
                                _recognitionState.value = SpeechService.RecognitionState.IDLE
                                _volumeLevelFlow.value = 0f
                            } else {
                                // 正常 stop 路徑：解碼由 stopRecognition 在 join 之後執行
                                withContext(Dispatchers.Main) {
                                    _recognitionState.value = SpeechService.RecognitionState.IDLE
                                    _volumeLevelFlow.value = 0f
                                }
                            }
                            AppLogger.d(TAG, "Stopped recording.")
                        }
                    }
            return@withLock true
        }
    }
    override suspend fun stopRecognition(): Boolean {
        return recognitionMutex.withLock {
            if (recordingJob?.isActive == true &&
                            _recognitionState.value == SpeechService.RecognitionState.RECOGNIZING
            ) {
                AppLogger.d(TAG, "Stopping recognition...")
                try {
                    audioRecord?.stop()
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Error stopping AudioRecord", e)
                }
                _recognitionState.value =
                        SpeechService.RecognitionState.PROCESSING
                recordingJob?.cancel()
                try {
                    recordingJob?.join()
                } catch (_: Exception) {
                }
                recordingJob = null
                // 離線引擎：緩衝寫入已終結，一次性 decode 取得最終文本
                // fix(vc64 ANR): stopRecognition may be invoked from the main dispatcher;
                // the offline decode of a long buffer takes tens of seconds and used to run
                // inline on that thread (ANR at stopRecognition). Move it to Dispatchers.IO
                // with NonCancellable so the final result survives scope cancellation,
                // mirroring the init pattern above.
                try {
                    val decodeStartMs = System.currentTimeMillis()
                    val text = withContext(Dispatchers.IO + NonCancellable) {
                        decodeBufferedPcm(bufferedSegments, bufferedSampleCount)
                    }
                    AppLogger.d(TAG, "stop decode done in ${System.currentTimeMillis() - decodeStartMs} ms, textLen=${text.length}")
                    _recognitionResult.value =
                            SpeechService.RecognitionResult(text = text, isFinal = true, confidence = 1.0f)
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Finalize recognition failed", e)
                }
                bufferedSegments = emptyList()
                bufferedSampleCount = 0
                clearAndReleaseAudioRecord()
                _recognitionState.value = SpeechService.RecognitionState.IDLE
                _volumeLevelFlow.value = 0f
                return@withLock true
            }
            return@withLock false
        }
    }
    override suspend fun cancelRecognition() {
        recognitionMutex.withLock {
            if (recordingJob?.isActive == true) {
                recordingJob?.cancel()
                try {
                    recordingJob?.join()
                } catch (_: Exception) {
                }
            }
            recordingJob = null
            bufferedSegments = emptyList()
            bufferedSampleCount = 0
            clearAndReleaseAudioRecord()
            _recognitionState.value = SpeechService.RecognitionState.IDLE
            _volumeLevelFlow.value = 0f
            // 同步清空識別文本
            _recognitionResult.value = SpeechService.RecognitionResult(text = "", isFinal = false, confidence = 0f)
        }
    }
    override fun shutdown() {
        runBlocking {
            try {
                cancelRecognition()
            } catch (_: Exception) {
                // 忽略取消時的異常，確保關閉流程繼續
            }
            withContext(Dispatchers.IO) {
                try {
                    recognizer?.release()
                } catch (_: Exception) {
                    AppLogger.e(TAG, "Release recognizer failed")
                }
                recognizer = null
            }
            _isInitialized.value = false
            _recognitionState.value = SpeechService.RecognitionState.UNINITIALIZED
            _volumeLevelFlow.value = 0f
            _recognitionResult.value = SpeechService.RecognitionResult(text = "", isFinal = false, confidence = 0f)
        }
    }

    override suspend fun getSupportedLanguages(): List<String> = withContext(Dispatchers.IO) {
        return@withContext listOf("zh", "en")
    }

    override suspend fun recognize(audioData: FloatArray) {
        withContext(Dispatchers.IO) {
            recognizer?.let { recognizerInstance ->
                try {
                    val tempStream = recognizerInstance.createStream()
                    tempStream.acceptWaveform(audioData, 16000)
                    recognizerInstance.decode(tempStream)
                    val text = recognizerInstance.getResult(tempStream).text
                    tempStream.release()
                    withContext(Dispatchers.Main) {
                        _recognitionResult.value = SpeechService.RecognitionResult(text = text, isFinal = true, confidence = 1.0f)
                        _recognitionState.value = SpeechService.RecognitionState.IDLE
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "recognize(FloatArray) failed", e)
                }
            } ?: run {
                AppLogger.e(TAG, "recognize called but recognizer is null")
            }
        }
    }
}

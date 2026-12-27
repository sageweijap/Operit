package com.ai.assistance.operit.api.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.OperitPaths
import com.ai.assistance.operit.api.speech.SpeechPrerollStore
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
import kotlin.math.max

/**
 * 基于 sherpa-onnx 的本地语音识别实现
 * sherpa-onnx 是 k2-fsa 维护的现代化语音识别库，支持流式识别、beam search、标点符号等
 * 替代旧的 sherpa-ncnn 实现，提供更好的识别质量和更小的模型体积
 * 
 * 模型：sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20 (M3, 全尺寸双语)
 * - encoder.int8.onnx, decoder.onnx (fp32), joiner.int8.onnx, tokens.txt
 * - 模型总计约 199MB，官方桌机 RTF 0.108；中英混合双语、流式
 * - 历史: vc64 曾用 small-bilingual-2023-02-16 (M2, 45MB)，品质不达标已退役
 */
@SuppressLint("MissingPermission")
class SherpaOnnxSpeechProvider(private val context: Context) : SpeechService {
    companion object {
        private const val TAG = "SherpaOnnxSpeechProvider"
        // 模型资产路径
        private const val MODEL_ASSET_DIR = "models/sherpa-onnx/m3-bilingual-int8"
        // 模型文件名
        private const val ENCODER_FILE = "encoder.int8.onnx"
        private const val DECODER_FILE = "decoder.onnx"
        private const val JOINER_FILE = "joiner.int8.onnx"
        private const val TOKENS_FILE = "tokens.txt"
    }

    // sherpa-onnx 核心组件
    private var recognizer: com.k2fsa.sherpa.onnx.OnlineRecognizer? = null
    private var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default)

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
    
    // 音量级别Flow实现
    private val _volumeLevelFlow = MutableStateFlow(0f)
    override val volumeLevelFlow: StateFlow<Float> = _volumeLevelFlow.asStateFlow()

    override val isRecognizing: Boolean
        get() = currentState == SpeechService.RecognitionState.RECOGNIZING

    // 音量计算相关常量
    private val VOLUME_SMOOTHING_FACTOR = 0.1f
    private var currentVolume = 0f

    private val initializeMutex = Mutex()
    private val recognitionMutex = Mutex()

    override suspend fun initialize(): Boolean {
        if (isInitialized.value) return true
        return initializeMutex.withLock {
            if (isInitialized.value) return@withLock true
            AppLogger.d(TAG, "Initializing sherpa-onnx...")
            try {
                // fix(vc59): 模型复制(约26MB)与ONNX加载包进NonCancellable——协程取消曾把初始化
                // 拦腰截断，被下方catch(Exception)吞成假失败（STTS首开报错、听写首次无输出的根因）
                withContext(Dispatchers.IO + NonCancellable) {
                    createRecognizer()
                    if (recognizer != null) {
                        AppLogger.d(TAG, "sherpa-onnx initialized successfully")
                        _isInitialized.value = true
                        _recognitionState.value = SpeechService.RecognitionState.IDLE
                        true
                    } else {
                        AppLogger.e(TAG, "Failed to create sherpa-onnx recognizer")
                        _recognitionState.value = SpeechService.RecognitionState.ERROR
                        _recognitionError.value =
                            SpeechService.RecognitionError(-1, "Failed to initialize recognizer")
                        cleanupPartialModelDir()
                        false
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // fix(vc59): 取消不是失败——原样上抛，不标ERROR、不写错误流，下次可干净重试
                AppLogger.w(TAG, "sherpa-onnx init cancelled, will retry cleanly next time")
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to initialize sherpa-onnx", e)
                _recognitionState.value = SpeechService.RecognitionState.ERROR
                _recognitionError.value =
                    SpeechService.RecognitionError(-1, e.message ?: "Unknown error")
                // fix(vc59): 失败时清掉可能残缺的模型目录——AssetCopyUtils目录非空即跳过，
                // 不清理会让残缺状态永久卡死重试
                cleanupPartialModelDir()
                false
            }
        }
    }

    private fun createRecognizer() {
        val localModelDir: File
        try {
            val targetDir = File(OperitPaths.sherpaOnnxModelsDir(context), "m3-bilingual-int8")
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

        // 构建 sherpa-onnx OnlineRecognizerConfig
        val featConfig = com.k2fsa.sherpa.onnx.FeatureConfig(
            sampleRate = 16000,
            featureDim = 80
        )

        val modelConfig = com.k2fsa.sherpa.onnx.OnlineModelConfig(
            transducer = com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig(
                encoder = File(localModelDir, ENCODER_FILE).absolutePath,
                decoder = File(localModelDir, DECODER_FILE).absolutePath,
                joiner = File(localModelDir, JOINER_FILE).absolutePath
            ),
            tokens = File(localModelDir, TOKENS_FILE).absolutePath,
            numThreads = 2, // N910U 双核心
            provider = "cpu",
            debug = false
        )

        val endpointConfig = com.k2fsa.sherpa.onnx.EndpointConfig(
            rule1 = com.k2fsa.sherpa.onnx.EndpointRule(false, 2.4f, 0.0f),
            rule2 = com.k2fsa.sherpa.onnx.EndpointRule(true, 1.2f, 0.0f),
            rule3 = com.k2fsa.sherpa.onnx.EndpointRule(false, 0.0f, 20.0f)
        )

        val recognizerConfig = com.k2fsa.sherpa.onnx.OnlineRecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            endpointConfig = endpointConfig,
            enableEndpoint = true,
            decodingMethod = "greedy_search",
            maxActivePaths = 4,
            hotwordsFile = "",
            hotwordsScore = 1.5f
        )
        // v1.10.11 API：通过构造函数创建（assetManager 为空时内部走 newFromFile）
        recognizer = com.k2fsa.sherpa.onnx.OnlineRecognizer(config = recognizerConfig)
    }

    /** fix(vc59): 清理可能残缺的模型目录（复制中断/加载失败后，保证下次全量重复制） */
    private fun cleanupPartialModelDir() {
        try {
            val dir = File(OperitPaths.sherpaOnnxModelsDir(context), "m3-bilingual-int8")
            if (dir.exists()) {
                dir.deleteRecursively()
                AppLogger.w(TAG, "Cleaned partial model dir: ${dir.absolutePath}")
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to clean partial model dir", e)
        }
    }
    /**
     * 计算音频缓冲区的音量级别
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

            // 防御性清理
            clearAndReleaseAudioRecord()

            _recognitionState.value = SpeechService.RecognitionState.PREPARING
            // 清空上一轮结果
            _recognitionResult.value = SpeechService.RecognitionResult(text = "", isFinal = false, confidence = 0f)
            // v1.10.11 API 的 reset 只接受 OnlineStream（reset(stream)），
            // 且旧流在上一轮 stopRecognition 已释放，此处新建流天然零状态，无需 reset。
            // 使用局部 val 承接 preroll 流，不写回字段，避免与后续主循环的 stream 赋值互相踩踏；
            // decode 后即可释放，不泄漏 native 资源。
            val pendingPcm = SpeechPrerollStore.consumePending()
            if (pendingPcm != null && pendingPcm.isNotEmpty()) {
                try {
                    recognizer?.let { recognizerInstance ->
                        val s = recognizerInstance.createStream()
                        try {
                            val samples = FloatArray(pendingPcm.size) { i -> pendingPcm[i] / 32768.0f }
                            s.acceptWaveform(samples, 16000)
                            while (recognizerInstance.isReady(s)) {
                                recognizerInstance.decode(s)
                            }
                        } finally {
                            s.release()
                        }
                    }
                    AppLogger.d(TAG, "Applied preroll: samples=${pendingPcm.size}")
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Failed to apply preroll", e)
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
            
            // 创建新的流用于实时识别
            stream = recognizer?.createStream()
            
            _recognitionState.value = SpeechService.RecognitionState.RECOGNIZING
            currentVolume = 0f
            _volumeLevelFlow.value = 0f
            AppLogger.d(TAG, "Started recording")

            recordingJob =
                    scope.launch {
                    try {
                        val bufferSize = minBufferSize
                        val audioBuffer = ShortArray(bufferSize)
                        var lastText = ""

                        while (isActive &&
                                _recognitionState.value == SpeechService.RecognitionState.RECOGNIZING) {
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

                            recognizer?.let { recognizerInstance ->
                                stream?.let { streamInstance ->
                                    val samples = FloatArray(ret) { i -> audioBuffer[i] / 32768.0f }
                                    streamInstance.acceptWaveform(samples, sampleRateInHz)
                                    
                                    while (recognizerInstance.isReady(streamInstance)) {
                                        recognizerInstance.decode(streamInstance)
                                    }

                                    val isEndpoint = recognizerInstance.isEndpoint(streamInstance)
                                    val result = recognizerInstance.getResult(streamInstance)
                                    val text = result.text

                                    if (text.isNotBlank()) {
                                        if (isEndpoint) {
                                            lastText = text
                                            _recognitionResult.value =
                                                SpeechService.RecognitionResult(text = text, isFinal = true, confidence = 1.0f)
                                        } else if (partialResults && lastText != text) {
                                            lastText = text
                                            _recognitionResult.value =
                                                SpeechService.RecognitionResult(text = text, isFinal = false, confidence = 0.8f)
                                        }
                                    }

                                    if (isEndpoint) {
                                        recognizerInstance.reset(streamInstance)
                                        if (!continuousMode) {
                                            _recognitionState.value = SpeechService.RecognitionState.IDLE
                                            return@launch
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Recording loop failed", e)
                    } finally {
                        withContext(Dispatchers.Main) {
                            _recognitionState.value = SpeechService.RecognitionState.IDLE
                            _volumeLevelFlow.value = 0f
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

                // Finalize recognition - 获取最终结果
                // fix(vc64): the finalize drain (inputFinished + decode loop + getResult)
                // is a blocking native call and used to run inline on the caller's
                // dispatcher (potentially Main, causing ANR while the mutex is held).
                // Move it to Dispatchers.IO with NonCancellable so the final result
                // survives scope cancellation, mirroring the Whisper provider stop path
                // and the init pattern above.
                try {
                    val drainStartMs = System.currentTimeMillis()
                    val text = withContext(Dispatchers.IO + NonCancellable) {
                        stream?.inputFinished()
                        var drainedText = ""
                        recognizer?.let { recognizerInstance ->
                            stream?.let { streamInstance ->
                                while (recognizerInstance.isReady(streamInstance)) {
                                    recognizerInstance.decode(streamInstance)
                                }
                                drainedText = recognizerInstance.getResult(streamInstance).text
                            }
                        }
                        drainedText
                    }
                    AppLogger.d(TAG, "finalize drain done in ${System.currentTimeMillis() - drainStartMs} ms, textLen=${text.length}")
                    _recognitionResult.value = SpeechService.RecognitionResult(text = text, isFinal = true, confidence = 1.0f)
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Finalize recognition failed", e)
                }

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
            clearAndReleaseAudioRecord()
            _recognitionState.value = SpeechService.RecognitionState.IDLE
            _volumeLevelFlow.value = 0f
            // 同步清空识别文本
            _recognitionResult.value = SpeechService.RecognitionResult(text = "", isFinal = false, confidence = 0f)
        }
    }

    override fun shutdown() {
        runBlocking {
            try {
                cancelRecognition()
            } catch (_: Exception) {
            }
            withContext(Dispatchers.IO) {
                try {
                    recognizer?.release()
                } catch (_: Exception) {
                }
                recognizer = null
                stream = null
            }
            _isInitialized.value = false
            _recognitionState.value = SpeechService.RecognitionState.UNINITIALIZED
            _volumeLevelFlow.value = 0f
            _recognitionResult.value = SpeechService.RecognitionResult(text = "", isFinal = false, confidence = 0f)
        }
    }

    override suspend fun getSupportedLanguages(): List<String> =
            withContext(Dispatchers.IO) {
                return@withContext listOf("zh", "en")
            }

    override suspend fun recognize(audioData: FloatArray) {
        // 非流式识别：创建临时流进行识别
        withContext(Dispatchers.IO) {
            recognizer?.let { recognizerInstance ->
                val tempStream = recognizerInstance.createStream()
                tempStream.acceptWaveform(audioData, 16000)
                tempStream.inputFinished()
                while (recognizerInstance.isReady(tempStream)) {
                    recognizerInstance.decode(tempStream)
                }
                val result = recognizerInstance.getResult(tempStream)
                val text = result.text
                tempStream.release()
                withContext(Dispatchers.Main) {
                    _recognitionResult.value = SpeechService.RecognitionResult(text = text, isFinal = true, confidence = 1.0f)
                    _recognitionState.value = SpeechService.RecognitionState.IDLE
                }
            }
        }
    }
}
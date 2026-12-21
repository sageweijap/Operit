package com.ai.assistance.operit.ui.features.chat.components.style.input.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ai.assistance.operit.ui.floating.voice.SpeechInteractionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 主屏聊天输入栏的语音听写控制器。
 *
 * 复用悬浮语音的 [SpeechInteractionManager]（Sherpa 本地引擎，引用计数共享），
 * 但行为改为"听写"：识别结果回填输入框而不是直接发送。
 *
 * 生命周期：随 Composable 创建，离开界面时由 UI 调 [detachBridge] 取消识别。
 */
class DictationController(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val viewProvider: () -> View?,
    private val onFinalText: (String) -> Unit,
) {
    /** 是否正在听写（录音中或等待最终结果） */
    var isActive by mutableStateOf(false)
        private set

    /** 实时预览文本（部分识别结果），仅供 UI 展示，不写入输入框 */
    var previewText by mutableStateOf("")
        private set

    /** 状态提示（正在聆听 / 识别中 / 启动失败原因） */
    var statusText by mutableStateOf("")
        private set

    /** 启动失败时置 true，用于 UI 提示 */
    var startFailed by mutableStateOf(false)
        private set

    private val manager =
            SpeechInteractionManager(
                    context = context,
                    coroutineScope = coroutineScope,
                    onSpeechResult = { text, isFinal ->
                        if (isFinal && isActive) {
                            onFinalText(text)
                            // fix: final 落定后复位听写状态，UI 图标回到 Mic
                            isActive = false
                            previewText = ""
                            statusText = ""
                        }
                    },
                    onStateChange = { msg -> statusText = msg },
                    // fix(stop): 空白 final 时 SIM 不回调 onSpeechResult，原实现 isActive
                    // 悬挂在 Stop 图标只能等 6 秒看门狗。此处即时复位；
                    // 不动 statusText，保留 SIM 的 didnt-hear-clearly 提示
                    onBlankFinal = {
                        if (isActive) {
                            isActive = false
                            previewText = ""
                        }
                    }
            )

    /** 引擎结果桥接 Job */
    private var bridgeJob: kotlinx.coroutines.Job? = null

    /** stop 后空白结果兜底看门狗 Job */
    private var blankResultWatchdog: kotlinx.coroutines.Job? = null

    /** RECORD_AUDIO 是否已授权 */
    fun hasMicPermission(): Boolean =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED

    /** 经由 UI 层的 launcher 请求麦克风权限（授权回调里再调 [start]）。 */
    fun launchPermission(launcher: ActivityResultLauncher<String>) {
        launcher.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** 启动听写。结果流桥接由 UI 层通过 [attachBridge] 建立。 */
    fun start() {
        if (isActive) return
        blankResultWatchdog?.cancel()
        startFailed = false
        previewText = ""
        statusText = ""
        val view = viewProvider()
        if (!manager.requestFocus(view)) {
            startFailed = true
            statusText = "无法获取焦点"
            return
        }
        isActive = true
        manager.startListening { failureMsg ->
            // 12 次重试仍失败（或异常）
            startFailed = true
            statusText = failureMsg
            isActive = false
        }
    }

    /** 停止收音并等待引擎 final 落定（→ onSpeechResult → onFinalText 回填）。 */
    fun stop() {
        if (!isActive) return
        manager.stopListening(isCancel = false)
        // fix: 空白结果兜底看门狗——SIM 3 秒 fallback 在无文本时不回调 onSpeechResult，
        // 若无此兜底 isActive 将永不复位，UI 卡死在不可再按的 Stop 图标
        blankResultWatchdog?.cancel()
        blankResultWatchdog = coroutineScope.launch {
            delay(6000)
            if (isActive) {
                isActive = false
                previewText = ""
                statusText = ""
            }
        }
    }

    /**
     * UI 层桥接入口：把引擎识别结果转交 SIM 处理。
     * SIM 内部完成增量拼接、final 落定、超时兜底。
     */
    fun handleEngineResult(text: String, isFinal: Boolean) {
        if (!isActive) return
        manager.handleRecognitionResult(text, isFinal, autoSendSilence = false)
        previewText = manager.userMessage
    }

    /** 取消听写，丢弃已识别内容。 */
    fun cancel() {
        if (!isActive) return
        blankResultWatchdog?.cancel()
        isActive = false
        previewText = ""
        statusText = ""
        manager.stopListening(isCancel = true)
    }

    /** 离开界面时清理（取消识别、断开桥接）。不调用 cleanup() 以免误停共享 TTS。 */
    fun detachBridge() {
        blankResultWatchdog?.cancel()
        bridgeJob?.cancel()
        bridgeJob = null
        if (isActive) {
            isActive = false
            previewText = ""
            statusText = ""
            manager.stopListening(isCancel = true)
        }
    }

    /** UI 层在进入界面时调用：建立引擎结果流 → [handleEngineResult] 桥接。 */
    fun attachBridge() {
        if (bridgeJob?.isActive == true) return
        bridgeJob =
                coroutineScope.launch {
                    manager.recognitionResultFlow.collect { result ->
                        handleEngineResult(result.text, result.isFinal)
                    }
                }
    }
}

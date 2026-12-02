package nav.blind.guide

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/** 系统语音识别。说话期间要停掉，避免把自己的播报又听进去。 */
class VoiceListener(
    private val context: Context,
    private val onText: (String) -> Unit,
    private val onFail: (String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var suppress = false

    fun available(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun listen() {
        main.post {
            if (!available()) {
                Log.w(TAG, "recognizer unavailable")
                onFail("识别服务不可用")
                return@post
            }
            val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also {
                it.setRecognitionListener(listener)
                recognizer = it
            }
            suppress = false
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 8_000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 6_000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 6_000L)
            }
            try {
                r.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "startListening failed", e)
                onFail("识别启动失败")
            }
        }
    }

    fun stop() {
        main.post {
            suppress = true
            try {
                recognizer?.cancel()
            } catch (e: Exception) {
                Log.w(TAG, "cancel failed", e)
            }
        }
    }

    fun destroy() {
        main.post {
            suppress = true
            try {
                recognizer?.destroy()
            } catch (e: Exception) {
                Log.w(TAG, "destroy failed", e)
            }
            recognizer = null
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            Log.i(TAG, "ready")
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onResults(results: Bundle?) {
            if (suppress) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            Log.i(TAG, "result ${text.take(40)}")
            if (text.isBlank()) onFail("识别结果是空的") else onText(text)
        }

        override fun onError(error: Int) {
            val name = errorName(error)
            Log.w(TAG, "error $error $name")
            if (suppress) {
                suppress = false
                return
            }
            onFail("识别失败：$name")
        }
    }

    companion object {
        private const val TAG = "VoiceListener"

        private fun errorName(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络超时"
            SpeechRecognizer.ERROR_NETWORK -> "网络错误"
            SpeechRecognizer.ERROR_AUDIO -> "录音失败"
            SpeechRecognizer.ERROR_SERVER -> "识别服务出错"
            SpeechRecognizer.ERROR_CLIENT -> "识别客户端出错"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听到声音"
            SpeechRecognizer.ERROR_NO_MATCH -> "没匹配到词"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别正忙"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "没有麦克风权限"
            else -> "错误$error"
        }
    }
}

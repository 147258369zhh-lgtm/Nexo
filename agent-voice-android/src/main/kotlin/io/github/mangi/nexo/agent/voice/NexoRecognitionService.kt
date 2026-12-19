package io.github.mangi.nexo.agent.voice

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Android 助理角色要求声明识别服务。Nexo 自身只使用在线语音识别；若系统调用该兼容入口，则委托给外部 ASR。
 */
open class NexoRecognitionService : RecognitionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var active: Session? = null
    private var destroyed = false

    override fun getMaxConcurrentSessionsCount(): Int = 1

    override fun onStartListening(recognizerIntent: Intent, callback: Callback) {
        mainHandler.post {
            if (destroyed) return@post
            active?.release()
            val delegate = try {
                SystemSpeechRecognizer.create(this)
            } catch (failure: RuntimeException) {
                logFailure("create", failure)
                null
            }
            if (delegate == null) {
                deliver { callback.error(SpeechRecognizer.ERROR_CLIENT) }
                return@post
            }
            val session = Session(callback, delegate)
            active = session
            try {
                delegate.setRecognitionListener(session)
                if (active === session) delegate.startListening(recognizerIntent)
            } catch (failure: RuntimeException) {
                logFailure("start", failure)
                session.onError(SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }

    override fun onStopListening(callback: Callback) {
        mainHandler.post {
            val session = active?.takeIf { it.callback === callback } ?: return@post
            try {
                session.delegate.stopListening()
            } catch (failure: RuntimeException) {
                logFailure("stop", failure)
                session.onError(SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }

    override fun onCancel(callback: Callback) {
        mainHandler.post {
            active?.takeIf { it.callback === callback }?.release(cancel = true)
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        active?.release()
        super.onDestroy()
    }

    private inline fun deliver(send: () -> Unit) {
        try {
            send()
        } catch (failure: RemoteException) {
            logFailure("callback", failure)
        } catch (failure: RuntimeException) {
            logFailure("callback", failure)
        }
    }

    private fun logFailure(operation: String, failure: Exception) {
        // 外部识别器异常的消息可能含有识别内容。
        Log.w("NexoRecognitionService", "$operation failed (${failure.javaClass.simpleName})")
    }

    // RecognitionListener 与服务生命周期都在主线程上运行。回调对象可能复用，以监听器实例区分会话。
    private inner class Session(
        val callback: Callback,
        val delegate: SpeechRecognizer,
    ) : RecognitionListener {
        fun release(cancel: Boolean = false) {
            if (active !== this) return
            active = null
            if (cancel) cleanup("cancel") { delegate.cancel() }
            cleanup("detach") { delegate.setRecognitionListener(null) }
            cleanup("destroy") { delegate.destroy() }
        }

        private inline fun cleanup(operation: String, action: () -> Unit) {
            try {
                action()
            } catch (failure: RuntimeException) {
                logFailure(operation, failure)
            }
        }

        private inline fun forward(terminal: Boolean = false, send: () -> Unit) {
            if (active !== this) return
            if (terminal) release()
            deliver(send)
        }

        override fun onReadyForSpeech(params: Bundle) = forward { callback.readyForSpeech(params) }

        override fun onBeginningOfSpeech() = forward { callback.beginningOfSpeech() }

        override fun onRmsChanged(rmsdB: Float) = forward { callback.rmsChanged(rmsdB) }

        override fun onBufferReceived(buffer: ByteArray) = forward { callback.bufferReceived(buffer) }

        override fun onEndOfSpeech() = forward { callback.endOfSpeech() }

        override fun onError(error: Int) = forward(terminal = true) { callback.error(error) }

        override fun onResults(results: Bundle) = forward(terminal = true) { callback.results(results) }

        override fun onPartialResults(partialResults: Bundle) = forward { callback.partialResults(partialResults) }

        override fun onEvent(eventType: Int, params: Bundle) = Unit

        override fun onSegmentResults(segmentResults: Bundle) = forward { callback.segmentResults(segmentResults) }

        override fun onEndOfSegmentedSession() = forward(terminal = true) { callback.endOfSegmentedSession() }

        override fun onLanguageDetection(results: Bundle) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                forward { callback.languageDetection(results) }
            }
        }
    }
}

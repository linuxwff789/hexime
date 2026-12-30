package com.hexime.ime.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** 系统语音识别（Google / 厂商 RecognitionService，需要联网与否取决于系统设置）。 */
class GoogleVoiceEngine(private val context: Context) : VoiceEngine {

    private var recognizer: SpeechRecognizer? = null
    private var listener: VoiceListener? = null
    private var destroyed = false
    private var finished = false

    override fun start(listener: VoiceListener) {
        this.listener = listener
        finished = false
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            listener.onError("系统没有可用的语音识别服务（Google 语音识别未安装？）")
            return
        }
        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (e: Exception) {
            listener.onError("无法创建系统语音识别：${e.message ?: e.javaClass.simpleName}")
            return
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = state("正在听…")
            override fun onBeginningOfSpeech() = state("正在听…")
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = state("识别中…")

            override fun onError(error: Int) {
                if (finished || destroyed) return
                finished = true
                this@GoogleVoiceEngine.listener?.onError(errorText(error))
                cleanupRecognizer()
            }

            override fun onResults(results: Bundle?) {
                if (finished || destroyed) return
                finished = true
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                val l = this@GoogleVoiceEngine.listener
                cleanupRecognizer()
                if (text.isEmpty()) l?.onError("没识别到内容") else l?.onResult(text)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (finished || destroyed) return
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (text.isNotEmpty()) this@GoogleVoiceEngine.listener?.onPartial(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            listener.onError("启动语音识别失败：${e.message ?: e.javaClass.simpleName}")
            cleanupRecognizer()
        }
    }

    override fun stop() {
        if (finished) return
        runCatching { recognizer?.stopListening() }
    }

    override fun cancel() {
        finished = true
        listener = null
        cleanupRecognizer()
    }

    override fun destroy() {
        destroyed = true
        cancel()
    }

    private fun state(s: String) {
        if (finished || destroyed) return
        listener?.onState(s)
    }

    private fun cleanupRecognizer() {
        val sr = recognizer ?: return
        recognizer = null
        runCatching { sr.setRecognitionListener(null) }
        runCatching { sr.cancel() }
        runCatching { sr.destroy() }
    }

    private fun errorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "录音出错"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "没有麦克风权限，请到设置页授予"
        SpeechRecognizer.ERROR_NETWORK -> "网络错误"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络超时"
        SpeechRecognizer.ERROR_NO_MATCH -> "没识别到内容"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别服务忙，请稍后再试"
        SpeechRecognizer.ERROR_SERVER -> "识别服务出错"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听到声音"
        SpeechRecognizer.ERROR_CLIENT -> "语音识别客户端错误"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "不支持中文识别"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "中文识别服务不可用"
        else -> "语音识别失败（错误码 $error）"
    }
}

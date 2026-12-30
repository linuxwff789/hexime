package com.hexime.ime.voice

/**
 * 语音识别引擎抽象：tinyasr（本地离线）/ Google（系统 SpeechRecognizer）等。
 * 回调都在主线程触发（实现方负责 post）。
 */
interface VoiceEngine {
    /** 开始收音；若模型未就绪/权限缺失，回调 onError。 */
    fun start(listener: VoiceListener)

    /** 结束收音并输出最终结果（回调 onResult）。 */
    fun stop()

    /** 立即取消，不输出结果。 */
    fun cancel()

    /** 释放长期占用的资源（模型/识别器）。 */
    fun destroy()
}

interface VoiceListener {
    /** 状态提示，如「加载模型…」「正在听…」「识别中…」。 */
    fun onState(text: String)

    /** 实时中间结果（可能多次调用，整段替换）。 */
    fun onPartial(text: String)

    /** 最终结果。 */
    fun onResult(text: String)

    /** 错误提示（已转成中文）。 */
    fun onError(message: String)
}

package com.hexime.ime.voice

/** tinyasr C API 的 JNI 绑定（cpp/jni/tinyasr_jni.cpp）。 */
object TinyAsrNative {
    init {
        System.loadLibrary("hexime_tinyasr")
    }

    external fun version(): Int

    /** 加载 .tzf + silero_vad.onnx，返回模型句柄（0 = 失败）。 */
    external fun loadModels(asrPath: String, vadPath: String, threads: Int): Long

    /** 模型支持的语言代码列表，如 ["zh"]。 */
    external fun modelLangs(handle: Long): Array<String>

    /** 新建流式会话，返回会话句柄（0 = 失败）。 */
    external fun sessionNew(handle: Long, lang: String, beam: Int, lowCpu: Boolean): Long

    /** 推入 16kHz 单声道 float PCM，返回事件 JSON 的 UTF-8 字节（可能为 null）。 */
    external fun sessionPush(session: Long, pcm: FloatArray): ByteArray?

    /** 结束会话，返回收尾事件 JSON 的 UTF-8 字节。 */
    external fun sessionFinish(session: Long): ByteArray?

    external fun sessionFree(session: Long)

    external fun modelsFree(handle: Long)
}

package com.hexime.ime.voice

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * tinyasr 中文模型（zh.tzf + silero_vad.onnx）的下载与安装。
 * 文件来自 HuggingFace 公开仓库 TelegramMessenger/TinyASR（Apache-2.0），
 * 存在 App 私有目录 files/tinyasr/ 下。
 */
object TinyAsrModel {
    private const val BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models"
    const val ASR_URL = "$BASE/zh.tzf.gz"
    const val VAD_URL = "$BASE/silero_vad.onnx.gz"

    fun dir(context: Context): File = File(context.filesDir, "tinyasr")

    fun asrFile(context: Context): File = File(dir(context), "zh.tzf")

    fun vadFile(context: Context): File = File(dir(context), "silero_vad.onnx")

    fun isReady(context: Context): Boolean {
        val asr = asrFile(context)
        val vad = vadFile(context)
        return asr.isFile && asr.length() > 10_000_000L &&
            vad.isFile && vad.length() > 100_000L
    }

    /** 当前模型占用字节数（没有则 0）。 */
    fun installedBytes(context: Context): Long =
        listOf(asrFile(context), vadFile(context)).sumOf { if (it.isFile) it.length() else 0L }

    /**
     * 顺序下载并解压两个模型文件（.gz → 原始文件）。
     * 阻塞调用，需在后台线程执行；进度文本通过 [onProgress] 回调。
     */
    fun download(context: Context, onProgress: (String) -> Unit) {
        val d = dir(context)
        if (!d.exists() && !d.mkdirs()) throw IOException("无法创建目录 ${d.absolutePath}")
        downloadGz(ASR_URL, asrFile(context), "中文模型", onProgress)
        downloadGz(VAD_URL, vadFile(context), "VAD 模型", onProgress)
        if (!isReady(context)) throw IOException("下载完成但文件校验失败")
    }

    private fun downloadGz(urlStr: String, dest: File, label: String, onProgress: (String) -> Unit) {
        var url = URL(urlStr)
        var lastErr = "未知错误"
        for (attempt in 0 until 5) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "hexime-ime")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    if (loc.isNullOrEmpty()) throw IOException("HTTP $code 无 Location")
                    url = URL(url, loc)
                    continue
                }
                if (code != 200) throw IOException("HTTP $code")
                val total = conn.contentLengthLong
                val tmp = File(dest.parentFile, dest.name + ".part")
                var done = 0L
                var lastReport = 0L
                var input: InputStream = conn.inputStream
                input = GZIPInputStream(input)
                try {
                    input.use { ins ->
                        FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (done - lastReport >= 512 * 1024) {
                                    lastReport = done
                                    val pct = if (total > 0) " ${done * 100 / total}%" else ""
                                    onProgress("正在下载$label… ${done / 1024 / 1024}MB$pct")
                                }
                            }
                            out.fd.sync()
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (!tmp.renameTo(dest)) {
                    // 某些文件系统 renameTo 不能覆盖，先删再移
                    if (dest.exists()) dest.delete()
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                }
                onProgress("$label 下载完成（${dest.length() / 1024 / 1024} MB）")
                return
            } catch (e: IOException) {
                lastErr = e.message ?: e.javaClass.simpleName
                // 网络错误重试一次；HTTP 错误也允许跟着重定向再试
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        throw IOException("下载失败：$lastErr")
    }
}

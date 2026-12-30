package com.hexime.ime.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.hexime.ime.data.HeximeSettings
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地离线语音识别引擎：tinyasr（Zipformer INT4，16 kHz 单声道 float PCM 流式输入）。
 * 模型常驻内存（约 120MB RAM），首次 start 时从 files/tinyasr/ 加载一次，之后复用。
 */
class TinyAsrEngine(private val context: Context) : VoiceEngine {

    private val main = Handler(Looper.getMainLooper())
    private val modelLock = Any()

    @Volatile
    private var models: Long = 0L

    @Volatile
    private var active = false
    @Volatile
    private var stopRequested = false
    @Volatile
    private var cancelRequested = false
    @Volatile
    private var releaseRequested = false

    private var worker: Thread? = null
    /** 空闲自动释放模型：待执行的定时任务（主线程访问）。 */
    private var idleTask: Runnable? = null
    @Volatile
    private var lastUsedAt = 0L

    init {
        current = this
    }

    override fun start(listener: VoiceListener) {
        synchronized(modelLock) {
            if (active) return
            active = true
        }
        cancelIdleRelease()
        stopRequested = false
        cancelRequested = false
        releaseRequested = false
        worker = Thread({ runRecognition(listener) }, "hexime-tinyasr").apply { start() }
    }

    override fun stop() {
        stopRequested = true
    }

    override fun cancel() {
        cancelRequested = true
        stopRequested = true
    }

    override fun destroy() {
        cancel()
        releaseRequested = true
        cancelIdleRelease()
        if (!active) freeModels()
        if (current === this) current = null
    }

    /** 立即释放模型内存（识别中则标记为结束后释放）；返回 true = 已释放/无模型。 */
    fun releaseModelIfIdle(): Boolean {
        synchronized(modelLock) {
            if (active) {
                releaseRequested = true
                return false
            }
            freeModelsLocked()
        }
        cancelIdleRelease()
        return true
    }

    private fun cancelIdleRelease() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            idleTask?.let { main.removeCallbacks(it) }
            idleTask = null
        } else {
            main.post {
                idleTask?.let { main.removeCallbacks(it) }
                idleTask = null
            }
        }
    }

    /** 一次识别结束/设置改时长后，按「空闲 N 秒」重排释放定时器。 */
    private fun scheduleIdleRelease() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scheduleIdleReleaseOnMain()
        } else {
            main.post { scheduleIdleReleaseOnMain() }
        }
    }

    private fun scheduleIdleReleaseOnMain() {
        idleTask?.let { main.removeCallbacks(it) }
        idleTask = null
        if (active || models == 0L) return
        val sec = HeximeSettings.voiceModelReleaseSeconds(context)
        if (sec <= 0) return
        val remain = lastUsedAt + sec * 1000L - System.currentTimeMillis()
        if (remain <= 0L) {
            synchronized(modelLock) { if (!active) freeModelsLocked() }
            return
        }
        val task = Runnable {
            idleTask = null
            if (!active) {
                synchronized(modelLock) { if (!active) freeModelsLocked() }
            }
        }
        idleTask = task
        main.postDelayed(task, remain)
    }

    private fun ensureModels(): Long {
        synchronized(modelLock) {
            if (models != 0L) return models
            if (!TinyAsrModel.isReady(context)) return 0L
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            val h = TinyAsrNative.loadModels(
                TinyAsrModel.asrFile(context).absolutePath,
                TinyAsrModel.vadFile(context).absolutePath,
                threads,
            )
            if (h != 0L) models = h
            return h
        }
    }

    private fun freeModelsLocked() {
        if (models != 0L) {
            runCatching { TinyAsrNative.modelsFree(models) }
            models = 0L
        }
    }

    private fun freeModels() {
        synchronized(modelLock) { freeModelsLocked() }
    }

    @SuppressLint("MissingPermission")
    private fun runRecognition(listener: VoiceListener) {
        var sess = 0L
        var rec: AudioRecord? = null
        try {
            if (!TinyAsrModel.isReady(context)) {
                postError(listener, "tinyasr 中文模型未下载，请到设置页下载")
                return
            }
            postState(listener, "加载 tinyasr 模型…")
            val m = ensureModels()
            if (m == 0L) {
                postError(listener, "加载 tinyasr 模型失败（文件损坏？）")
                return
            }
            val langs = TinyAsrNative.modelLangs(m).filter { it.isNotBlank() }
            val lang = langs.firstOrNull { it.equals("zh", ignoreCase = true) }
                ?: langs.firstOrNull { it.startsWith("zh-", ignoreCase = true) }
                ?: langs.firstOrNull()
                ?: "zh"
            sess = TinyAsrNative.sessionNew(m, lang, 4, false)
            if (sess == 0L) {
                postError(listener, "创建 tinyasr 会话失败（模型不支持 $lang）")
                return
            }
            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(6400)
            val ar = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
            rec = ar
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                postError(listener, "麦克风初始化失败")
                return
            }
            ar.startRecording()
            postState(listener, "正在听写…")

            val shortBuf = ShortArray(1600) // 100ms
            val floatBuf = FloatArray(1600)
            val committed = StringBuilder()
            while (!stopRequested) {
                val n = try {
                    ar.read(shortBuf, 0, shortBuf.size)
                } catch (e: Exception) {
                    -1
                }
                if (n < 0) {
                    if (!stopRequested) postError(listener, "读取麦克风失败")
                    return
                }
                if (n == 0) continue
                for (i in 0 until n) floatBuf[i] = shortBuf[i] / 32768f
                val chunk = if (n == floatBuf.size) floatBuf else floatBuf.copyOf(n)
                val json = TinyAsrNative.sessionPush(sess, chunk)?.toString(Charsets.UTF_8) ?: ""
                if (json.isNotEmpty()) {
                    val p = parseEvents(json, committed)
                    if (p.interim.isNotEmpty() && !cancelRequested) postPartial(listener, p.interim)
                    // 不因句末停顿自动收尾：长段听写由用户点「完成」结束（原来 p>0.8 一停顿就停，长句被截断）
                }
            }
            runCatching { ar.stop() }
            if (cancelRequested) return
            postState(listener, "识别中…")
            val finJson = TinyAsrNative.sessionFinish(sess)?.toString(Charsets.UTF_8) ?: ""
            val p = parseEvents(finJson, committed)
            val finalText = committed.toString().trim()
            val text = if (finalText.isNotEmpty()) finalText else p.interim.trim()
            if (text.isEmpty()) {
                postError(listener, "没识别到内容")
            } else {
                postResult(listener, text)
            }
        } catch (t: Throwable) {
            if (!cancelRequested) postError(listener, "语音识别失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            if (sess != 0L) runCatching { TinyAsrNative.sessionFree(sess) }
            active = false
            if (releaseRequested) {
                releaseRequested = false
                freeModels()
            } else {
                lastUsedAt = System.currentTimeMillis()
                scheduleIdleRelease()
            }
        }
    }

    // ---- tinyasr 事件解析 ----

    private class Parsed(val interim: String, val eouHigh: Boolean)

    private fun parseEvents(json: String, committed: StringBuilder): Parsed {
        var interim = committed.toString()
        var eouHigh = false
        if (json.isBlank()) return Parsed(interim, false)
        val arr = try {
            JSONArray(json)
        } catch (e: Exception) {
            return Parsed(interim, false)
        }
        for (i in 0 until arr.length()) {
            val ev = arr.optJSONObject(i) ?: continue
            when (ev.optString("type")) {
                "commit" -> appendWords(committed, ev.optJSONArray("words"))
                "replace" -> {
                    committed.setLength(0)
                    appendWords(committed, ev.optJSONArray("words"))
                }
                "partial" -> {
                    val sb = StringBuilder(committed)
                    appendWords(sb, ev.optJSONArray("open"))
                    appendWords(sb, ev.optJSONArray("tail"))
                    interim = sb.toString()
                }
                "eou" -> {
                    val at = ev.optDouble("at", -1.0)
                    val p = ev.optDouble("p", 0.0)
                    if (at > 0.4 && p > 0.8) eouHigh = true
                }
            }
        }
        return Parsed(interim, eouHigh)
    }

    private fun appendWords(sb: StringBuilder, words: JSONArray?) {
        if (words == null) return
        for (i in 0 until words.length()) {
            val w: JSONObject = words.optJSONObject(i) ?: continue
            val text = w.optString("text", "")
            if (text.isEmpty()) continue
            val join = w.optBoolean("join", false)
            if (sb.isNotEmpty() && !join) sb.append(' ')
            sb.append(text)
        }
    }

    // ---- 主线程回调 ----

    private fun postState(l: VoiceListener, s: String) {
        if (cancelRequested) return
        main.post { if (!cancelRequested) l.onState(s) }
    }

    private fun postPartial(l: VoiceListener, s: String) {
        if (cancelRequested) return
        main.post { if (!cancelRequested) l.onPartial(s) }
    }

    private fun postResult(l: VoiceListener, s: String) {
        if (cancelRequested) return
        main.post { if (!cancelRequested) l.onResult(s) }
    }

    private fun postError(l: VoiceListener, s: String) {
        if (cancelRequested) return
        main.post { if (!cancelRequested) l.onError(s) }
    }

    companion object {
        @Volatile
        private var current: TinyAsrEngine? = null

        /** 设置页「立即释放模型」：true = 已释放，false = 正在识别（结束后释放）。 */
        fun releaseModelsNow(): Boolean = current?.releaseModelIfIdle() ?: true

        /** 设置页改了空闲释放秒数后，按新时长重排定时器。 */
        fun rescheduleRelease() {
            val e = current ?: return
            e.main.post { e.scheduleIdleReleaseOnMain() }
        }
    }
}

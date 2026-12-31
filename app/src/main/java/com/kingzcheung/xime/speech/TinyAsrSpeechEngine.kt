package com.kingzcheung.xime.speech

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.json.JSONArray
import java.io.File

/**
 * TinyASR（Telegram，Apache-2.0，零依赖 Rust 库 + INT4 Zipformer）的听写引擎。
 *
 * 分段仍由现有 [SpeechSegmenter] + sherpa VAD 决定（照 [SherpaSpeechEngine.detector]），这里只负责「给一段音频出字」。
 *
 * **不变量（写错就是「构建绿但输出错」）**：[LocalSpeechSession] 的 `accept` / `finishStream` 交给
 * [SpeechTranscript.update]，它按段**整体替换**文本。所以 [segment] 的累计文字只允许在 [finishStream] / [reset] /
 * [close] 清空；换 native session（[rotateSession]）只换 session、不动累计，否则已显示的字会立刻回退。
 *
 * 原生层：上游 `panic = "abort"`，一次 Rust panic 会直接杀掉 :asr 进程，JNI 拦不住 —— 所以这个类只在 :asr 进程里用，
 * 输入校验在 app/src/main/jni/tinyasr_jni.cc。库缺失 / ABI 不匹配时 [TinyAsrNative] 抛 UnsatisfiedLinkError（LinkageError），
 * 由 AsrInferenceService 现有的 runtimeMissing 路径报告。
 */
internal class TinyAsrSpeechEngine(context: Context, val selection: AsrModelManager.Selection) : LocalSpeechEngine {
    private val appContext: Context = context.applicationContext ?: context
    private val filesDir: File = context.filesDir
    private val noSpinProvider: String = SherpaProvider.cpuNoSpin(appContext)
    /** 库要求 session 对象非线程安全：accept / finishStream 走 CyIME-Speech，但 finish / cancel 可能来自 binder 线程。 */
    private val lock = Any()
    private var vad: Vad? = null
    private var models = 0L
    private var session = 0L
    private var lid = 0L
    private var sessionLang = selection.recognitionLanguage
    private var tightSpacing = false
    private var sessionSamples = 0
    private var quietSamples = 0
    private var pendingSamples = 0
    private var closed = false
    private var nativeReady = false
    /** 自动语种：模型还没加载时先攒着的语音（判定后整段喂进新会话，一段都不丢）。 */
    private val pending = ArrayList<FloatArray>()
    private val segment = TinyAsrSegment { tightSpacing }

    override val hasRefinement get() = false
    override val isStreaming get() = true
    override val hasRollingPreview get() = false
    override val hasCaptionPreview get() = false
    override val lockedChinese get() = selection.recognitionLanguage == "zh"

    init {
        try {
            vad = Vad(context.assets, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(
                model = "speech/silero_vad.onnx", threshold = .6f, minSilenceDuration = .064f,
                minSpeechDuration = .15f, windowSize = 512, maxSpeechDuration = 30f), provider = noSpinProvider))
            // 碰一下 TinyAsrNative 触发 System.loadLibrary：库缺失 / ABI 不匹配时在这里抛 UnsatisfiedLinkError。
            TinyAsrNative.version()
            nativeReady = true
            // 自动语种（tinyAsrPackDir == null）先不加载：等前几秒语音用 tinylid 判出语言再加载，见 resolvePending。
            // 按目录反查语言：自动语种开着而只装了一个包时，tinyAsrPackDir 可能不是设置里那个语言的包。
            val packLang = selection.tinyAsrDirs.entries.firstOrNull { it.value == selection.tinyAsrPackDir }?.key
            if (packLang != null && !loadPack(packLang)) {
                throw IllegalStateException(SpeechStartProblems.loadFailed(TinyAsrNative.lastError()))
            }
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    /**
     * VAD 只给 VAD 用（安静语音的增益），识别器拿到的仍是原始 PCM；与 [SherpaSpeechEngine] 同一份配置，
     * 分段行为不变。[close] 里必须 [release] 掉它。
     */
    override fun detector(): SpeechDetector = object : SpeechDetector {
        private val level = SpeechDetectionLevel()
        override fun speech(frame: FloatArray): Boolean {
            val v = checkNotNull(vad)
            v.acceptWaveform(level.process(frame))
            val active = v.isSpeechDetected()
            while (!v.empty()) v.pop()
            return active
        }
        override fun reset() { vad?.reset(); level.reset() }
    }

    /** 返回这一段至今的**累计**文本（不是增量）：[SpeechTranscript.update] 按段整体替换。 */
    override fun accept(samples: FloatArray): String = synchronized(lock) {
        if (closed) return ""
        if (models == 0L) {
            // 自动语种：先攒够几秒语音再判（tinylid：live, call it once a few seconds were spoken）。
            pending.add(samples)
            pendingSamples += samples.size
            if (pendingSamples < LID_MIN_SAMPLES) return segment.text
            resolvePending()
        } else {
            pushInto(samples)
        }
        segment.text
    }

    /** 段结束：收尾当前 native session，返回整段累计文本后清空（下一段是新的 region id，清空不会抹掉上一段）。 */
    override fun finishStream(): String = synchronized(lock) {
        if (closed) return ""
        // 自动语种还没判完就结束了：现在判，攒下的语音照样出字。
        resolvePending()
        if (session != 0L) {
            segment.consume(TinyAsrNative.sessionFinish(session))
            TinyAsrNative.sessionFree(session)
            session = 0L
        }
        val text = segment.text
        segment.clear()
        sessionSamples = 0
        quietSamples = 0
        text
    }

    /** 防御性实现：[hasRefinement] 为 false 时正常路径不会调它；真调了也只是一次性会话，不动这一段的累计。 */
    override fun refine(samples: FloatArray): String = synchronized(lock) {
        if (closed || models == 0L) return ""
        val once = TinyAsrNative.sessionNew(models, sessionLang)
        if (once == 0L) return ""
        try {
            val local = TinyAsrSegment { tightSpacing }
            local.consume(TinyAsrNative.sessionPush(once, samples))
            local.consume(TinyAsrNative.sessionFinish(once))
            local.text
        } finally {
            TinyAsrNative.sessionFree(once)
        }
    }

    override fun reset() = synchronized(lock) {
        if (session != 0L) {
            TinyAsrNative.sessionFree(session)
            session = 0L
        }
        segment.clear()
        pending.clear()
        pendingSamples = 0
        sessionSamples = 0
        quietSamples = 0
    }

    override fun close() = synchronized(lock) {
        closed = true
        segment.clear()
        pending.clear()
        pendingSamples = 0
        release()
    }

    /** 放掉已经建起来的原生对象和 VAD；[close] 和构造失败都走这里（库没加载成功时不去碰原生）。 */
    private fun release() {
        if (nativeReady) {
            if (session != 0L) runCatching { TinyAsrNative.sessionFree(session) }
            if (lid != 0L) runCatching { TinyAsrNative.lidFree(lid) }
            if (models != 0L) runCatching { TinyAsrNative.freeModels(models) }
        }
        session = 0L
        lid = 0L
        models = 0L
        runCatching { vad?.release() }
        vad = null
    }

    /** 自动语种：拿攒下的语音判语言、加载对应的包、建会话，并把攒下的语音全喂进去。 */
    private fun resolvePending() {
        if (pendingSamples == 0) return
        if (models == 0L) detectAndLoad()
        if (models == 0L) { pending.clear(); pendingSamples = 0; return }
        for (chunk in pending) pushInto(chunk)
        pending.clear()
        pendingSamples = 0
    }

    /** 喂一段音频；session 用完（30 s / 15 s 无输出）就换一个新的，累计文字不动。 */
    private fun pushInto(samples: FloatArray) {
        if (session == 0L && !newSession()) return
        val before = segment.text
        segment.consume(TinyAsrNative.sessionPush(session, samples))
        sessionSamples += samples.size
        quietSamples = if (segment.text != before) 0 else quietSamples + samples.size
        if (sessionSamples >= MAX_SESSION_SAMPLES || quietSamples >= MAX_QUIET_SAMPLES) rotateSession()
    }

    /**
     * 上游 #127 / #72：VAD 判为语音但模型不出词时，open region 无上限增长（30 s→120 s 峰值内存 0.89→5.64 GB）。
     * 分段器约 14 s 就硬切一段，这里只是防御性兜底。
     *
     * **只换 native session**：先 [TinyAsrNative.sessionFinish] 把剩下的 open 词 freeze 成 commit 再释放，
     * 否则这段未定稿的词会丢；[segment] 一律不动，已显示的字不回退。
     */
    private fun rotateSession() {
        if (session == 0L) return
        segment.consume(TinyAsrNative.sessionFinish(session))
        TinyAsrNative.sessionFree(session)
        session = 0L
        sessionSamples = 0
        quietSamples = 0
    }

    private fun newSession(): Boolean {
        if (models == 0L) return false
        val created = TinyAsrNative.sessionNew(models, sessionLang)
        if (created == 0L) return false
        session = created
        sessionSamples = 0
        quietSamples = 0
        applyContext(created)
        return true
    }

    /** 用户词接到上下文偏置：手工 / 学到的词当标题（权重最高），细胞词库当说明；score <= 0 用库默认。 */
    private fun applyContext(target: Long) {
        val words = runCatching { VoiceWords.forFiles(filesDir) }.getOrDefault(emptyList())
        if (words.isEmpty()) return
        val user = words.filter { it.user }.joinToString("\n") { it.text }
        val cell = words.filterNot { it.user }.joinToString("\n") { it.text }
        TinyAsrNative.sessionSetContext(target, user.ifEmpty { null }, null, cell.ifEmpty { null }, 0f)
    }

    /** 加载语言包（[code] 是这一段要认的语言码；默认用包自己的语言）。换包时先放掉旧模型，免得两份一起占内存。 */
    private fun loadPack(lang: String, code: String = lang): Boolean {
        val dir = selection.tinyAsrDirs[lang] ?: return false
        val packId = SpeechModelCatalog.tinyAsrPackOf(lang) ?: return false
        val shared = selection.tinyAsrSharedDir ?: return false
        val model = File(dir, SpeechModelCatalog.tinyAsrFileOf(packId))
        val vadModel = File(shared, "silero_vad.onnx")
        if (!model.isFile || model.length() <= 0 || !vadModel.isFile || vadModel.length() <= 0) return false
        if (models != 0L) {
            TinyAsrNative.freeModels(models)
            models = 0L
        }
        val handle = TinyAsrNative.loadModels(model.absolutePath, vadModel.absolutePath)
        if (handle == 0L) return false
        models = handle
        sessionLang = code
        tightSpacing = code.substringBefore('-') in TIGHT_SPACING
        TinyAsrNative.setThreads(handle, Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
        return true
    }

    private fun ensureLid(): Long {
        if (lid != 0L) return lid
        val shared = selection.tinyAsrSharedDir ?: return 0L
        val model = File(shared, "tinylid.bin")
        if (!model.isFile || model.length() <= 0) return 0L
        val vadModel = File(shared, "silero_vad.onnx")
        lid = TinyAsrNative.lidLoad(model.absolutePath, if (vadModel.isFile && vadModel.length() > 0) vadModel.absolutePath else "")
        return lid
    }

    /** 自动语种：tinylid 在「已下载的包」里选一个语言码，再加载对应的包。判不出来就用设置里的语言（没有就用中文）。 */
    private fun detectAndLoad() {
        val packs = selection.tinyAsrDirs
        if (packs.isEmpty()) return
        var detected = ""
        val handle = ensureLid()
        if (handle != 0L) {
            val pcm = FloatArray(pendingSamples)
            var offset = 0
            for (chunk in pending) {
                chunk.copyInto(pcm, offset)
                offset += chunk.size
            }
            detected = TinyAsrNative.lidDetect(handle, pcm, packs.keys.sorted().joinToString(",") { tinyAsrCodesOf(it) })
        }
        val lang = tinyAsrPackLangOf(detected)?.takeIf { it in packs }
            ?: packs[selection.recognitionLanguage]?.let { selection.recognitionLanguage }
            ?: packs["zh"]?.let { "zh" }
            ?: packs.keys.firstOrNull()
            ?: return
        val code = detected.takeIf { tinyAsrPackLangOf(it) == lang } ?: lang
        if (!loadPack(lang, code)) {
            throw IllegalStateException(SpeechStartProblems.loadFailed(TinyAsrNative.lastError()))
        }
    }

    private companion object {
        /** 一个 native session 最多喂 30 s；连续 15 s 没有任何输出就换 session（上游 #127 / #72）。 */
        const val MAX_SESSION_SAMPLES = 30 * 16000
        const val MAX_QUIET_SAMPLES = 15 * 16000
        /** 自动语种：攒够 2.5 s 语音再判。 */
        const val LID_MIN_SAMPLES = 40_000
        /** 词间不加空格的文字（中文、日语）。 */
        val TIGHT_SPACING = setOf("zh", "ja")
    }
}

/** 各语言包的语言码（tinyasr_lang 实测；模型与库 pin 同一个提交，换模型时一起改）。 */
internal fun tinyAsrCodesOf(packLang: String): String = when (packLang) {
    "zh" -> "zh-Hans,zh-Hant"
    "en" -> "en,es,it,pt"
    "ja" -> "ja,ja-Hira,ja-Kana"
    "ko" -> "ko"
    else -> packLang
}

/** tinylid 认出的语言码 → 哪个包（es / it / pt 与英文在同一个包里）。 */
internal fun tinyAsrPackLangOf(code: String): String? = when (code.substringBefore('-')) {
    "zh" -> "zh"
    "en", "es", "it", "pt" -> "en"
    "ja" -> "ja"
    "ko" -> "ko"
    else -> null
}

/**
 * 一段话的累计文字：commit 追加、partial 整体替换（事件契约见 tinyasr/include/tinyasr.h）。
 *
 * [text] 是这一段至今的**全部**文字。[SpeechTranscript.update] 按段整体替换，所以只有 [clear] 能清空；
 * 引擎换 native session 时不动它，否则已显示的字会回退。
 */
internal class TinyAsrSegment(private val tight: () -> Boolean = { false }) {
    private val committed = StringBuilder()
    private var partial = ""

    val text: String get() = committed.toString() + partial
    val hasText: Boolean get() = committed.isNotEmpty() || partial.isNotEmpty()

    /** 消费一次 push / finish 返回的事件数组。JSON 坏了就当没有事件（不崩、也不清空已有文字）。 */
    fun consume(json: String) {
        if (json.isEmpty() || json == "[]") return
        val events = runCatching { JSONArray(json) }.getOrNull() ?: return
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: continue
            when (event.optString("type")) {
                // 最终词：追加。commit 之后 open / tail 里不再有这些词，跟着的 partial 会整体替换。
                "commit" -> {
                    appendWords(committed, event.optJSONArray("words"))
                    partial = ""
                }
                // 未定稿词：整体替换上一次 partial（open = 重解码出来的 open region，tail = 流式尾巴）。
                "partial" -> partial = partialText(event.optJSONArray("open"), event.optJSONArray("tail"))
                // "replace" 只在装了 tinypar 时出现（本项目不装 .tpar），"eou" 是诊断信息：都不出字。
                else -> Unit
            }
        }
    }

    fun clear() {
        committed.setLength(0)
        partial = ""
    }

    private fun appendWords(target: StringBuilder, words: JSONArray?) {
        for (i in 0 until (words?.length() ?: 0)) {
            val word = words?.optJSONObject(i) ?: continue
            val text = word.optString("text", "")
            if (text.isEmpty()) continue
            if (target.isNotEmpty() && tinyAsrNeedsSpace(target.last(), text[0], word.optBoolean("join", false), tight())) {
                target.append(' ')
            }
            target.append(text)
        }
    }

    private fun partialText(open: JSONArray?, tail: JSONArray?): String {
        val out = StringBuilder()
        var prev = committed.lastOrNull()
        var any = committed.isNotEmpty()
        for (words in listOf(open, tail)) {
            for (i in 0 until (words?.length() ?: 0)) {
                val word = words?.optJSONObject(i) ?: continue
                val text = word.optString("text", "")
                if (text.isEmpty()) continue
                if (any && tinyAsrNeedsSpace(prev, text[0], word.optBoolean("join", false), tight())) out.append(' ')
                out.append(text)
                any = true
                prev = text[text.length - 1]
            }
        }
        return out.toString()
    }
}

/**
 * 词与词之间要不要空格。上游的规则（web demo）：`join = true` 表示前面不加空格，否则非首词补一个空格。
 *
 * [tight]（中文、日语）时词间不加空格：上游按 join 规则会补，但这两门语言不用空格写；
 * 数字与东亚文字之间也不加（与 [cleanSenseVoiceText] 同一规则）。韩语、英文照旧留空格。
 */
internal fun tinyAsrNeedsSpace(prev: Char?, next: Char, join: Boolean, tight: Boolean): Boolean {
    if (join || prev == null || prev == ' ') return false
    if (!tight) return true
    return !((isEastAsian(prev) && (isEastAsian(next) || next.isDigit())) || (prev.isDigit() && isEastAsian(next)))
}

private fun isEastAsian(c: Char): Boolean = c.code in 0x2E80..0xFFEF

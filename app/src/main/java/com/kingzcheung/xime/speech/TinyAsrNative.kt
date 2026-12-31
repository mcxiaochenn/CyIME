package com.kingzcheung.xime.speech

/**
 * libtinyasr_jni.so 的薄封装（C++ 侧见 app/src/main/jni/tinyasr_jni.cc）。
 *
 * **只在 :asr 进程里碰这个类**（主进程不引用它）：上游 Rust 库是 panic = "abort"，一次 panic 会直接
 * SIGABRT 杀掉加载它的进程，JNI 拦不住；输入法主进程不能被它带走。库缺失 / ABI 不匹配时
 * [System.loadLibrary] 抛 UnsatisfiedLinkError（LinkageError），由 AsrInferenceService 现有的
 * runtimeMissing 路径报告，不崩。
 *
 * handle 用 [Long]（0 = 无）。库要求 session 对象非线程安全，调用方（[TinyAsrSpeechEngine]）自己持锁串行。
 */
internal object TinyAsrNative {
    init { System.loadLibrary("tinyasr_jni") }

    /** 库的 API 与模型文件版本（当前 10）。 */
    fun version(): Int = nativeVersion()

    /** 最近一次失败的原因（库给的 err 原文），成功时为空串。 */
    fun lastError(): String = nativeLastError()

    fun loadModels(asrPath: String, vadPath: String): Long = nativeLoadModels(asrPath, vadPath)
    fun freeModels(handle: Long) { if (handle != 0L) nativeFreeModels(handle) }
    fun setThreads(handle: Long, threads: Int) { if (handle != 0L) nativeSetThreads(handle, threads) }
    fun chunkMs(handle: Long): Int = nativeChunkMs(handle)
    fun langCount(handle: Long): Int = nativeLangCount(handle)
    fun lang(handle: Long, index: Int): String = nativeLang(handle, index)

    fun sessionNew(handle: Long, lang: String, beam: Int = 0, lowCpu: Boolean = false): Long =
        nativeSessionNew(handle, lang, beam, lowCpu)
    /** 喂一段 16 kHz mono float32 音频，返回本次产生的事件 JSON 数组（可能为空数组）。 */
    fun sessionPush(session: Long, pcm: FloatArray): String = nativeSessionPush(session, pcm)
    fun sessionFinish(session: Long): String = nativeSessionFinish(session)
    fun sessionLang(session: Long): String = nativeSessionLang(session)
    fun sessionSetContext(session: Long, title: String?, description: String?, caption: String?, score: Float) {
        if (session != 0L) nativeSessionSetContext(session, title, description, caption, score)
    }
    fun sessionFree(session: Long) { if (session != 0L) nativeSessionFree(session) }

    fun lidLoad(modelPath: String, vadPath: String): Long = nativeLidLoad(modelPath, vadPath)
    fun lidFree(handle: Long) { if (handle != 0L) nativeLidFree(handle) }
    /** 在 [candidates] 里选语种；没有语音或都不认识时返回空串。概率见 [lidLastProb]。 */
    fun lidDetect(handle: Long, pcm: FloatArray, candidates: String): String = nativeLidDetect(handle, pcm, candidates)
    fun lidLastProb(): Float = nativeLidLastProb()

    private external fun nativeVersion(): Int
    private external fun nativeLastError(): String
    private external fun nativeLoadModels(asrPath: String, vadPath: String): Long
    private external fun nativeFreeModels(handle: Long)
    private external fun nativeSetThreads(handle: Long, threads: Int)
    private external fun nativeChunkMs(handle: Long): Int
    private external fun nativeLangCount(handle: Long): Int
    private external fun nativeLang(handle: Long, index: Int): String
    private external fun nativeSessionNew(handle: Long, lang: String, beam: Int, lowCpu: Boolean): Long
    private external fun nativeSessionPush(session: Long, pcm: FloatArray): String
    private external fun nativeSessionFinish(session: Long): String
    private external fun nativeSessionLang(session: Long): String
    private external fun nativeSessionSetContext(session: Long, title: String?, description: String?, caption: String?, score: Float)
    private external fun nativeSessionFree(session: Long)
    private external fun nativeLidLoad(modelPath: String, vadPath: String): Long
    private external fun nativeLidFree(handle: Long)
    private external fun nativeLidDetect(handle: Long, pcm: FloatArray, candidates: String): String
    private external fun nativeLidLastProb(): Float
}

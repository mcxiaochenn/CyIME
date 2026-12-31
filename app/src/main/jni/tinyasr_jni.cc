// TinyASR JNI 薄封装（app/src/main/jni/tinyasr_jni.cc）。
//
// 上游 tinyasr 是 Rust 静态库（C API 见 tinyasr/include/tinyasr.h、tinylid.h），panic = "abort"：
// 一次 Rust panic 会直接 SIGABRT 杀掉进程，JNI 拦不住。所以这一层对每个入口都做输入校验，绝不把
// 空指针、空数组或含 NaN/Inf 的样本交给库；失败一律返回 0 / 空串并把原因放进 nativeLastError()。
//
// 库的约定：models 可以多会话共享，session 对象非线程安全；返回的 JSON 归对象所有、到下一次调用前有效，
// 所以这里立刻拷成 jstring。所有 native 调用都在一把全局锁里串行执行（引擎侧另有一把锁）。
#include <jni.h>

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "tinyasr.h"
#include "tinylid.h"

namespace {

std::mutex g_mutex;
std::string g_lastError;
float g_lastLidProb = 0.0f;

void setError(const char* text) { g_lastError = text == nullptr ? "" : text; }

// 标准 UTF-8 → UTF-16。不用 NewStringUTF：它要的是 modified UTF-8，四字节序列（表情、生僻字）会被读错。
jstring utf8ToJString(JNIEnv* env, const char* text) {
    if (text == nullptr) return env->NewStringUTF("");
    std::u16string out;
    const unsigned char* p = reinterpret_cast<const unsigned char*>(text);
    while (*p != 0) {
        uint32_t cp = 0;
        int extra = 0;
        const unsigned char c = *p;
        if (c < 0x80) { cp = c; extra = 0; }
        else if ((c & 0xE0) == 0xC0) { cp = c & 0x1Fu; extra = 1; }
        else if ((c & 0xF0) == 0xE0) { cp = c & 0x0Fu; extra = 2; }
        else if ((c & 0xF8) == 0xF0) { cp = c & 0x07u; extra = 3; }
        else { out.push_back(0xFFFD); ++p; continue; }
        if (extra > 0) {
            bool ok = true;
            for (int i = 1; i <= extra; i++) {
                const unsigned char cc = p[i];
                if ((cc & 0xC0) != 0x80) { ok = false; break; }
                cp = (cp << 6) | (cc & 0x3Fu);
            }
            if (!ok) { out.push_back(0xFFFD); ++p; continue; }
            p += extra;
        }
        ++p;
        if (cp < 0x10000) {
            out.push_back(static_cast<char16_t>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(reinterpret_cast<const jchar*>(out.data()), static_cast<jsize>(out.size()));
}

// jstring → std::string（GetStringUTFChars 给的是 modified UTF-8；BMP 内与标准 UTF-8 相同，够用于路径、语言码和热词）。
std::string toStdString(JNIEnv* env, jstring value) {
    if (value == nullptr) return std::string();
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return std::string();
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

const char* cstr(const std::string& value) { return value.c_str(); }

// 样本消毒：非有限值归零、超出 [-1, 1] 夹紧。库假定 mono float32、16 kHz、[-1, 1]。
bool sanitizeSamples(JNIEnv* env, jfloatArray pcm, std::vector<float>& out) {
    if (pcm == nullptr) return false;
    const jsize n = env->GetArrayLength(pcm);
    if (n <= 0) return false;
    out.resize(static_cast<size_t>(n));
    jfloat* raw = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(pcm, nullptr));
    if (raw == nullptr) { out.clear(); return false; }
    for (jsize i = 0; i < n; i++) {
        float v = raw[i];
        if (!std::isfinite(v)) v = 0.0f;
        else if (v > 1.0f) v = 1.0f;
        else if (v < -1.0f) v = -1.0f;
        out[static_cast<size_t>(i)] = v;
    }
    env->ReleasePrimitiveArrayCritical(pcm, raw, JNI_ABORT);
    return true;
}

bool readWholeFile(const std::string& path, std::vector<uint8_t>& out) {
    out.clear();
    if (path.empty()) return false;
    FILE* file = std::fopen(path.c_str(), "rb");
    if (file == nullptr) return false;
    uint8_t buffer[64 * 1024];
    size_t read = 0;
    while ((read = std::fread(buffer, 1, sizeof buffer, file)) > 0) out.insert(out.end(), buffer, buffer + read);
    const bool ok = std::ferror(file) == 0;
    std::fclose(file);
    return ok && !out.empty();
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeVersion(JNIEnv*, jobject) {
    return static_cast<jint>(tinyasr_version());
}

JNIEXPORT jstring JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLastError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> guard(g_mutex);
    return utf8ToJString(env, g_lastError.c_str());
}

JNIEXPORT jlong JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLoadModels(JNIEnv* env, jobject, jstring asrPath, jstring vadPath) {
    std::lock_guard<std::mutex> guard(g_mutex);
    const std::string asr = toStdString(env, asrPath);
    const std::string vad = toStdString(env, vadPath);
    if (asr.empty() || vad.empty()) {
        setError("no recognizer model");
        return 0;
    }
    char err[512];
    err[0] = 0;
    tinyasr_models* models = tinyasr_load_file(cstr(asr), cstr(vad), err, sizeof err);
    if (models == nullptr) {
        setError(err[0] != 0 ? err : "tinyasr_load_file failed");
        return 0;
    }
    setError("");
    return reinterpret_cast<jlong>(models);
}

JNIEXPORT void JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeFreeModels(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (handle != 0) tinyasr_free(reinterpret_cast<tinyasr_models*>(handle));
}

JNIEXPORT void JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeSetThreads(JNIEnv*, jobject, jlong handle, jint threads) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (handle == 0) return;
    const jint clamped = threads < 0 ? 0 : (threads > 16 ? 16 : threads);
    tinyasr_set_threads(reinterpret_cast<tinyasr_models*>(handle), static_cast<uint32_t>(clamped));
}

JNIEXPORT jint JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeChunkMs(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (handle == 0) return 0;
    return static_cast<jint>(tinyasr_chunk_ms(reinterpret_cast<const tinyasr_models*>(handle)));
}

JNIEXPORT jint JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLangCount(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (handle == 0) return 0;
    return static_cast<jint>(tinyasr_lang_count(reinterpret_cast<const tinyasr_models*>(handle)));
}

JNIEXPORT jstring JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLang(JNIEnv* env, jobject, jlong handle, jint index) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (handle == 0 || index < 0) return env->NewStringUTF("");
    const char* code = tinyasr_lang(reinterpret_cast<const tinyasr_models*>(handle), static_cast<uint32_t>(index));
    return utf8ToJString(env, code);
}

JNIEXPORT jlong JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeSessionNew(JNIEnv* env, jobject, jlong handle, jstring lang,
                                                               jint beam, jboolean lowCpu) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (handle == 0) { setError("no models"); return 0; }
    const std::string code = toStdString(env, lang);
    if (code.empty()) { setError("no language given"); return 0; }
    char err[512];
    err[0] = 0;
    tinyasr_session* session = tinyasr_session_new(
        reinterpret_cast<const tinyasr_models*>(handle), cstr(code), nullptr,
        beam < 0 ? 0u : static_cast<uint32_t>(beam), lowCpu ? 1 : 0, err, sizeof err);
    if (session == nullptr) {
        setError(err[0] != 0 ? err : "tinyasr_session_new failed");
        return 0;
    }
    setError("");
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jstring JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeSessionPush(JNIEnv* env, jobject, jlong session, jfloatArray pcm) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (session == 0) return env->NewStringUTF("[]");
    std::vector<float> samples;
    if (!sanitizeSamples(env, pcm, samples)) return env->NewStringUTF("[]");
    const char* json = tinyasr_session_push(reinterpret_cast<tinyasr_session*>(session), samples.data(), samples.size());
    return utf8ToJString(env, json == nullptr ? "[]" : json);
}

JNIEXPORT jstring JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeSessionFinish(JNIEnv* env, jobject, jlong session) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (session == 0) return env->NewStringUTF("[]");
    const char* json = tinyasr_session_finish(reinterpret_cast<tinyasr_session*>(session));
    return utf8ToJString(env, json == nullptr ? "[]" : json);
}

JNIEXPORT jstring JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeSessionLang(JNIEnv* env, jobject, jlong session) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (session == 0) return env->NewStringUTF("");
    return utf8ToJString(env, tinyasr_session_lang(reinterpret_cast<const tinyasr_session*>(session)));
}

JNIEXPORT void JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeSessionSetContext(JNIEnv* env, jobject, jlong session,
                                                                      jstring title, jstring description,
                                                                      jstring caption, jfloat score) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (session == 0) return;
    const std::string t = toStdString(env, title);
    const std::string d = toStdString(env, description);
    const std::string c = toStdString(env, caption);
    if (t.empty() && d.empty() && c.empty()) {
        tinyasr_session_set_context(reinterpret_cast<tinyasr_session*>(session), nullptr, nullptr, nullptr, score);
        return;
    }
    tinyasr_session_set_context(reinterpret_cast<tinyasr_session*>(session),
                                t.empty() ? nullptr : cstr(t), d.empty() ? nullptr : cstr(d),
                                c.empty() ? nullptr : cstr(c), score);
}

JNIEXPORT void JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeSessionFree(JNIEnv*, jobject, jlong session) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (session != 0) tinyasr_session_free(reinterpret_cast<tinyasr_session*>(session));
}

// ── tinylid（自动语种）──

JNIEXPORT jlong JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLidLoad(JNIEnv* env, jobject, jstring modelPath, jstring vadPath) {
    std::lock_guard<std::mutex> guard(g_mutex);
    std::vector<uint8_t> model;
    if (!readWholeFile(toStdString(env, modelPath), model)) { setError("tinylid model file: cannot read"); return 0; }
    TinylidModel* lid = tinylid_load(model.data(), model.size());
    if (lid == nullptr) { setError("tinylid model file is not a valid model"); return 0; }
    const std::string vad = toStdString(env, vadPath);
    if (!vad.empty()) {
        std::vector<uint8_t> vadBytes;
        if (readWholeFile(vad, vadBytes)) tinylid_set_vad(lid, vadBytes.data(), vadBytes.size());
    }
    setError("");
    return reinterpret_cast<jlong>(lid);
}

JNIEXPORT void JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLidFree(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (handle != 0) tinylid_free(reinterpret_cast<TinylidModel*>(handle));
}

JNIEXPORT jstring JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLidDetect(JNIEnv* env, jobject, jlong handle, jfloatArray pcm,
                                                              jstring candidates) {
    std::lock_guard<std::mutex> guard(g_mutex);
    g_lastLidProb = 0.0f;
    if (handle == 0) return env->NewStringUTF("");
    std::vector<float> samples;
    if (!sanitizeSamples(env, pcm, samples)) return env->NewStringUTF("");
    const std::string list = toStdString(env, candidates);
    char lang[32];
    lang[0] = 0;
    float p = 0.0f;
    const int32_t status = tinylid_detect(reinterpret_cast<const TinylidModel*>(handle), samples.data(), samples.size(),
                                          list.empty() ? nullptr : cstr(list), lang, sizeof lang, &p);
    if (status != 1) return env->NewStringUTF("");
    g_lastLidProb = p;
    return utf8ToJString(env, lang);
}

JNIEXPORT jfloat JNICALL
Java_com_kingzcheung_xime_speech_TinyAsrNative_nativeLidLastProb(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> guard(g_mutex);
    return g_lastLidProb;
}

}  // extern "C"

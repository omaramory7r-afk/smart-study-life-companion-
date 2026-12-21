// Lumen — جسر llama.cpp لـ JNI. الموديل بيشتغل على الجهاز من غير أي نت.
// بيستخدم الـ classic API في llama.h (موجود لحد v1.2.0 مع تحذير deprecation بس شغال).
#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <mutex>
#include <chrono>
#include "llama.h"

#define LOG_TAG "LumenLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static const llama_vocab *g_vocab = nullptr;
static std::mutex g_mu;
static volatile bool g_cancel = false;
static jobject g_bridge = nullptr;

static void clearModel() {
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    g_vocab = nullptr;
}

// الكولباك للجافا: (int id, String text, int tokens, double tps, String err)
static void emit(JNIEnv *env, const char *method, jint id, const std::string &text, jint tokens,
                 jdouble tps, const char *err) {
    if (!g_bridge) return;
    jclass cls = env->GetObjectClass(g_bridge);
    jmethodID mid = env->GetMethodID(cls, method, "(ILjava/lang/String;IDLjava/lang/String;)V");
    if (mid) {
        jstring jt = env->NewStringUTF(text.c_str());
        jstring je = err ? env->NewStringUTF(err) : nullptr;
        env->CallVoidMethod(g_bridge, mid, id, jt, tokens, tps, je);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(jt);
        if (je) env->DeleteLocalRef(je);
    }
    env->DeleteLocalRef(cls);
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) { return JNI_VERSION_1_6; }

extern "C" JNIEXPORT void JNICALL
Java_com_omaramory_rafiq_LlamaBridge_nativeBind(JNIEnv *env, jclass, jobject obj) {
    if (g_bridge) { env->DeleteGlobalRef(g_bridge); g_bridge = nullptr; }
    if (obj) g_bridge = env->NewGlobalRef(obj);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_omaramory_rafiq_LlamaBridge_nativeLoad(JNIEnv *env, jclass, jstring jpath, jint nThreads, jint nCtx) {
    std::lock_guard<std::mutex> lk(g_mu);
    clearModel();
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    LOGI("load %s threads=%d ctx=%d", path, (int) nThreads, (int) nCtx);
    llama_backend_init();
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.use_mmap = true;
    g_model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(jpath, path);
    if (!g_model) { LOGE("model load failed"); return JNI_FALSE; }
    g_vocab = llama_model_get_vocab(g_model);
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) (nCtx > 0 ? nCtx : 2048);
    cp.n_batch = 256;
    cp.n_ubatch = 256;
    cp.n_threads = nThreads > 0 ? nThreads : 4;
    cp.n_threads_batch = cp.n_threads;
    g_ctx = llama_init_from_model(g_model, cp);
    if (!g_ctx) { LOGE("context failed"); clearModel(); return JNI_FALSE; }
    LOGI("ready");
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_omaramory_rafiq_LlamaBridge_nativeUnload(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lk(g_mu);
    clearModel();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_omaramory_rafiq_LlamaBridge_nativeLoaded(JNIEnv *, jclass) {
    return (g_ctx && g_model) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_omaramory_rafiq_LlamaBridge_nativeCancel(JNIEnv *, jclass) { g_cancel = true; }

extern "C" JNIEXPORT void JNICALL
Java_com_omaramory_rafiq_LlamaBridge_nativeGenerate(JNIEnv *env, jclass, jstring jprompt, jint maxTokens, jint reqId) {
    if (!g_ctx || !g_model) { emit(env, "onDone", reqId, "", 0, 0.0, "model_not_loaded"); return; }
    g_cancel = false;
    const char *cp = env->GetStringUTFChars(jprompt, nullptr);
    std::string prompt(cp);
    env->ReleaseStringUTFChars(jprompt, cp);

    int cap = (int) prompt.size() + 16;
    std::vector<llama_token> toks(cap);
    int got = llama_tokenize(g_vocab, prompt.c_str(), (int32_t) prompt.size(), toks.data(), cap, true, true);
    if (got < 0) {
        toks.resize(-got);
        got = llama_tokenize(g_vocab, prompt.c_str(), (int32_t) prompt.size(), toks.data(), -got, true, true);
    }
    if (got <= 0) { emit(env, "onDone", reqId, "", 0, 0.0, "tokenize_failed"); return; }
    toks.resize(got);

    const int n_batch = 256;
    llama_batch batch = llama_batch_init(n_batch, 0, 1);
    int rc = 0;
    for (int i = 0; i < got && rc == 0; i += n_batch) {
        int m = got - i < n_batch ? got - i : n_batch;
        for (int j = 0; j < m; j++) {
            batch.token[j] = toks[i + j];
            batch.pos[j] = i + j;
            batch.n_seq_id[j] = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j] = (i + j == got - 1) ? 1 : 0;
        }
        batch.n_tokens = m;
        rc = llama_decode(g_ctx, batch);
    }

    llama_sampler_chain_params sp = llama_sampler_chain_default_params();
    struct llama_sampler *smpl = llama_sampler_chain_init(sp);
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    int pos = got, made = 0;
    auto t0 = std::chrono::steady_clock::now();
    while (rc == 0 && made < (int) maxTokens && !g_cancel) {
        llama_token cur = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(g_vocab, cur)) break;
        char buf[512];
        int len = llama_token_to_piece(g_vocab, cur, buf, sizeof(buf), 0, true);
        if (len > 0) {
            std::string piece(buf, len);
            emit(env, "onPiece", reqId, piece, 0, 0.0, nullptr);
        }
        batch.n_tokens = 1;
        batch.token[0] = cur;
        batch.pos[0] = pos;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = 1;
        rc = llama_decode(g_ctx, batch);
        pos++;
        made++;
    }
    double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    double tps = secs > 0.001 ? (double) made / secs : 0.0;
    llama_sampler_free(smpl);
    llama_batch_free(batch);
    const char *err = (rc != 0) ? "decode_failed" : (g_cancel ? "cancelled" : nullptr);
    emit(env, "onDone", reqId, "", (jint) made, (jdouble) tps, err);
    g_cancel = false;
}

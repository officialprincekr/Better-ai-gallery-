#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cstring>
#include <string>
#include <vector>
#include "llama.h"
#include "ggml.h"
#include "gguf.h"

#define LOG_TAG "gguflite"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct Session {
    llama_model   *model = nullptr;
    llama_context *ctx   = nullptr;
    llama_sampler *smpl  = nullptr;
    const llama_vocab *vocab = nullptr;
    llama_batch batch{};
    int n_ctx = 0;
    int n_cur = 0;
    std::atomic<bool> stop{false};
    std::string pending; // bytes of an incomplete UTF-8 sequence
};

// Number of bytes at the end of s that form a complete UTF-8 prefix.
static size_t utf8_complete_len(const std::string &s) {
    size_t n = s.size();
    if (n == 0) return 0;
    size_t i = n;
    int back = 0;
    while (i > 0 && back < 4) {
        unsigned char c = (unsigned char) s[i - 1];
        if ((c & 0xC0) != 0x80) {
            int need = 1;
            if ((c & 0xE0) == 0xC0) need = 2;
            else if ((c & 0xF0) == 0xE0) need = 3;
            else if ((c & 0xF8) == 0xF0) need = 4;
            return (n - (i - 1) >= (size_t) need) ? n : i - 1;
        }
        i--; back++;
    }
    return n;
}

// Build a Java String from raw UTF-8 bytes (safe for emoji / 4-byte chars).
static jstring utf8_to_jstring(JNIEnv *env, const std::string &s) {
    jbyteArray bytes = env->NewByteArray((jsize) s.size());
    env->SetByteArrayRegion(bytes, 0, (jsize) s.size(), (const jbyte *) s.data());
    jclass strCls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(strCls, "<init>", "([BLjava/lang/String;)V");
    jstring enc = env->NewStringUTF("UTF-8");
    auto out = (jstring) env->NewObject(strCls, ctor, bytes, enc);
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(enc);
    env->DeleteLocalRef(strCls);
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeInit(JNIEnv *, jobject) {
    llama_backend_init();
    llama_log_set([](ggml_log_level level, const char *text, void *) {
        if (level == GGML_LOG_LEVEL_ERROR) LOGe("%s", text); else LOGi("%s", text);
    }, nullptr);
}

// Reads <arch>.block_count from GGUF metadata without loading weights.
// Type-checked so an unusual GGUF can never trip a ggml assert (which would crash the app).
extern "C" JNIEXPORT jint JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeLayerCount(JNIEnv *env, jobject, jstring jpath) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    gguf_init_params p{};
    p.no_alloc = true;
    p.ctx = nullptr;
    gguf_context *gg = gguf_init_from_file(path, p);
    int n_layer = -1;
    if (gg) {
        auto ai = gguf_find_key(gg, "general.architecture");
        if (ai >= 0 && gguf_get_kv_type(gg, ai) == GGUF_TYPE_STRING) {
            std::string key = std::string(gguf_get_val_str(gg, ai)) + ".block_count";
            auto ki = gguf_find_key(gg, key.c_str());
            if (ki >= 0) {
                switch (gguf_get_kv_type(gg, ki)) {
                    case GGUF_TYPE_UINT32: n_layer = (int) gguf_get_val_u32(gg, ki); break;
                    case GGUF_TYPE_INT32:  n_layer = (int) gguf_get_val_i32(gg, ki); break;
                    case GGUF_TYPE_UINT64: n_layer = (int) gguf_get_val_u64(gg, ki); break;
                    case GGUF_TYPE_INT64:  n_layer = (int) gguf_get_val_i64(gg, ki); break;
                    case GGUF_TYPE_UINT16: n_layer = (int) gguf_get_val_u16(gg, ki); break;
                    default: break;
                }
            }
        }
        gguf_free(gg);
    }
    env->ReleaseStringUTFChars(jpath, path);
    return n_layer;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeLoadModel(
        JNIEnv *env, jobject, jstring jpath, jint n_gpu_layers, jint n_ctx, jint n_threads) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = n_gpu_layers;
    mp.use_mmap = true;
    llama_model *model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(jpath, path);
    if (!model) { LOGe("model load failed"); return 0; }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) n_ctx;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) { llama_model_free(model); LOGe("context init failed"); return 0; }

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(64, 1.1f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    auto *s = new Session();
    s->model = model;
    s->ctx = ctx;
    s->smpl = smpl;
    s->vocab = llama_model_get_vocab(model);
    s->n_ctx = (int) llama_n_ctx(ctx);
    s->batch = llama_batch_init(512, 0, 1);
    LOGi("loaded: n_ctx=%d gpu_layers=%d threads=%d", s->n_ctx, n_gpu_layers, n_threads);
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT void JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *s = reinterpret_cast<Session *>(handle);
    if (!s) return;
    llama_batch_free(s->batch);
    if (s->smpl) llama_sampler_free(s->smpl);
    if (s->ctx) llama_free(s->ctx);
    if (s->model) llama_model_free(s->model);
    delete s;
}

// Apply the model's own chat template (Gemma, Llama 3, Qwen, Phi...) from GGUF metadata.
// Returns "" if the model has no usable template (Kotlin then falls back to ChatML).
extern "C" JNIEXPORT jstring JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeApplyTemplate(
        JNIEnv *env, jobject, jlong handle, jobjectArray jroles, jobjectArray jcontents) {
    auto *s = reinterpret_cast<Session *>(handle);
    if (!s) return env->NewStringUTF("");
    const char *tmpl = llama_model_chat_template(s->model, nullptr);
    if (!tmpl) return env->NewStringUTF("");

    jsize n = env->GetArrayLength(jroles);
    std::vector<std::string> roles(n), contents(n);
    std::vector<llama_chat_message> msgs(n);
    size_t total = 0;
    for (jsize i = 0; i < n; i++) {
        auto jr = (jstring) env->GetObjectArrayElement(jroles, i);
        auto jc = (jstring) env->GetObjectArrayElement(jcontents, i);
        const char *r = env->GetStringUTFChars(jr, nullptr);
        const char *c = env->GetStringUTFChars(jc, nullptr);
        roles[i] = r; contents[i] = c;
        env->ReleaseStringUTFChars(jr, r);
        env->ReleaseStringUTFChars(jc, c);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
        total += contents[i].size();
    }
    for (jsize i = 0; i < n; i++) msgs[i] = { roles[i].c_str(), contents[i].c_str() };

    std::vector<char> buf(total * 2 + 1024);
    int32_t len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
    if (len < 0) return env->NewStringUTF("");
    if ((size_t) len > buf.size()) {
        buf.resize(len + 1);
        len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
        if (len < 0) return env->NewStringUTF("");
    }
    return utf8_to_jstring(env, std::string(buf.data(), len));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeStart(JNIEnv *env, jobject, jlong handle, jstring jprompt) {
    auto *s = reinterpret_cast<Session *>(handle);
    if (!s) return -1;
    s->stop = false;
    s->pending.clear();
    llama_memory_clear(llama_get_memory(s->ctx), true);
    llama_sampler_reset(s->smpl);

    const char *prompt = env->GetStringUTFChars(jprompt, nullptr);
    int text_len = (int) strlen(prompt);
    int n_tok = -llama_tokenize(s->vocab, prompt, text_len, nullptr, 0, true, true);
    std::vector<llama_token> toks(n_tok > 0 ? n_tok : 0);
    if (n_tok > 0) llama_tokenize(s->vocab, prompt, text_len, toks.data(), n_tok, true, true);
    env->ReleaseStringUTFChars(jprompt, prompt);
    if (n_tok <= 0) return -1;

    // Keep room for the reply: drop the oldest tokens if the prompt is too long.
    int max_prompt = s->n_ctx - 256;
    if (n_tok > max_prompt) {
        toks.erase(toks.begin(), toks.begin() + (n_tok - max_prompt));
        n_tok = max_prompt;
    }

    int pos = 0;
    while (pos < n_tok) {
        int cur = std::min(512, n_tok - pos);
        s->batch.n_tokens = cur;
        for (int i = 0; i < cur; i++) {
            s->batch.token[i] = toks[pos + i];
            s->batch.pos[i] = pos + i;
            s->batch.n_seq_id[i] = 1;
            s->batch.seq_id[i][0] = 0;
            s->batch.logits[i] = false;
        }
        if (pos + cur >= n_tok) s->batch.logits[cur - 1] = true;
        if (llama_decode(s->ctx, s->batch) != 0) { LOGe("prefill failed"); return -1; }
        pos += cur;
        if (s->stop) return -1;
    }
    s->n_cur = n_tok;
    return n_tok;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeNext(JNIEnv *env, jobject, jlong handle) {
    auto *s = reinterpret_cast<Session *>(handle);
    if (!s || s->stop || s->n_cur >= s->n_ctx) return nullptr;

    llama_token tok = llama_sampler_sample(s->smpl, s->ctx, -1);
    if (llama_vocab_is_eog(s->vocab, tok)) return nullptr;

    char buf[256];
    int n = llama_token_to_piece(s->vocab, tok, buf, sizeof(buf), 0, false);
    if (n > 0) s->pending.append(buf, n);

    s->batch.n_tokens = 1;
    s->batch.token[0] = tok;
    s->batch.pos[0] = s->n_cur;
    s->batch.n_seq_id[0] = 1;
    s->batch.seq_id[0][0] = 0;
    s->batch.logits[0] = true;
    s->n_cur++;
    if (llama_decode(s->ctx, s->batch) != 0) { LOGe("decode failed"); return nullptr; }

    size_t ok = utf8_complete_len(s->pending);
    std::string out = s->pending.substr(0, ok);
    s->pending.erase(0, ok);
    return utf8_to_jstring(env, out);
}

extern "C" JNIEXPORT void JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeStop(JNIEnv *, jobject, jlong handle) {
    auto *s = reinterpret_cast<Session *>(handle);
    if (s) s->stop = true;
}

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml.h"
#include "gguf.h"

#define TAG "gguflite"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGw(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ---------------------------------------------------------------- error state

static std::mutex  g_err_mu;
static std::string g_err;

static void set_err(const std::string &s) {
    { std::lock_guard<std::mutex> lk(g_err_mu); g_err = s; }
    LOGe("%s", s.c_str());
}

static std::string get_err() {
    std::lock_guard<std::mutex> lk(g_err_mu);
    return g_err;
}

// ---------------------------------------------------------------- session

struct Session {
    llama_model       *model = nullptr;
    llama_context     *ctx   = nullptr;
    llama_sampler     *smpl  = nullptr;
    const llama_vocab *vocab = nullptr;

    llama_batch batch{};
    int  n_batch   = 256;
    int  n_ctx     = 0;
    int  n_cur     = 0;
    int  n_gpu     = 0;
    int  n_predict = 1024;
    int  n_done    = 0;

    std::atomic<bool> stop{false};
    std::string cache;   // bytes of an incomplete UTF-8 sequence
};

static bool is_valid_utf8(const char *s) {
    if (!s) return true;
    const auto *b = (const unsigned char *) s;
    while (*b) {
        int n;
        if ((*b & 0x80) == 0x00) n = 1;
        else if ((*b & 0xE0) == 0xC0) n = 2;
        else if ((*b & 0xF0) == 0xE0) n = 3;
        else if ((*b & 0xF8) == 0xF0) n = 4;
        else return false;
        ++b;
        for (int i = 1; i < n; ++i) {
            if ((*b & 0xC0) != 0x80) return false;
            ++b;
        }
    }
    return true;
}

// ---------------------------------------------------------------- init

static void android_log_cb(ggml_log_level level, const char *text, void *) {
    if (!text) return;
    if (level == GGML_LOG_LEVEL_ERROR) LOGe("%s", text);
    else if (level == GGML_LOG_LEVEL_WARN) LOGw("%s", text);
    else LOGi("%s", text);
}

extern "C" JNIEXPORT void JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeInit(JNIEnv *, jobject) {
    llama_log_set(android_log_cb, nullptr);
    llama_backend_init();
    LOGi("backends registered: %zu", ggml_backend_reg_count());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeLastError(JNIEnv *env, jobject) {
    return env->NewStringUTF(get_err().c_str());
}

// Lists every backend ggml actually registered on this device.
extern "C" JNIEXPORT jstring JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeBackends(JNIEnv *env, jobject) {
    std::string out;
    for (size_t i = 0; i < ggml_backend_reg_count(); i++) {
        if (!out.empty()) out += ", ";
        out += ggml_backend_reg_name(ggml_backend_reg_get(i));
    }
    if (out.empty()) out = "none";
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeSupportsGpu(JNIEnv *, jobject) {
    return llama_supports_gpu_offload() ? JNI_TRUE : JNI_FALSE;
}

// ---------------------------------------------------------------- gguf probe

// Reads any integer-typed GGUF value without tripping a ggml assert.
static bool gguf_int_any(const gguf_context *g, int64_t id, int64_t &out) {
    switch (gguf_get_kv_type(g, id)) {
        case GGUF_TYPE_UINT8:   out = gguf_get_val_u8 (g, id); return true;
        case GGUF_TYPE_INT8:    out = gguf_get_val_i8 (g, id); return true;
        case GGUF_TYPE_UINT16:  out = gguf_get_val_u16(g, id); return true;
        case GGUF_TYPE_INT16:   out = gguf_get_val_i16(g, id); return true;
        case GGUF_TYPE_UINT32:  out = gguf_get_val_u32(g, id); return true;
        case GGUF_TYPE_INT32:   out = gguf_get_val_i32(g, id); return true;
        case GGUF_TYPE_UINT64:  out = (int64_t) gguf_get_val_u64(g, id); return true;
        case GGUF_TYPE_INT64:   out = gguf_get_val_i64(g, id); return true;
        default: return false;
    }
}

// Returns the transformer block count, or -1. Also validates the GGUF header,
// which catches truncated or non-GGUF files before we try to load them.
extern "C" JNIEXPORT jint JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeLayerCount(JNIEnv *env, jobject, jstring jpath) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    gguf_init_params p{};
    p.no_alloc = true;
    p.ctx      = nullptr;

    gguf_context *g = gguf_init_from_file(path, p);
    if (!g) {
        set_err("Not a readable GGUF file (header invalid or the copy is incomplete).");
        env->ReleaseStringUTFChars(jpath, path);
        return -1;
    }

    int64_t layers = -1;
    const int64_t arch_id = gguf_find_key(g, "general.architecture");
    if (arch_id >= 0 && gguf_get_kv_type(g, arch_id) == GGUF_TYPE_STRING) {
        std::string key = std::string(gguf_get_val_str(g, arch_id)) + ".block_count";
        const int64_t kid = gguf_find_key(g, key.c_str());
        if (kid >= 0) gguf_int_any(g, kid, layers);
    }
    gguf_free(g);
    env->ReleaseStringUTFChars(jpath, path);
    return (jint) layers;
}

// ---------------------------------------------------------------- load / free

extern "C" JNIEXPORT jlong JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeLoadModel(
        JNIEnv *env, jobject, jstring jpath,
        jint n_gpu_layers, jint n_ctx, jint n_threads, jint n_batch) {

    set_err("");
    const char *path = env->GetStringUTFChars(jpath, nullptr);

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = n_gpu_layers;
    mp.use_mmap     = true;
    mp.use_mlock    = false;

    LOGi("loading %s (gpu_layers=%d ctx=%d threads=%d batch=%d)",
         path, n_gpu_layers, n_ctx, n_threads, n_batch);

    llama_model *model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(jpath, path);

    if (!model) {
        if (n_gpu_layers > 0)
            set_err("The GPU backend could not load this model. Switch the dropdown to CPU.");
        else
            set_err("llama.cpp could not load the weights. The file may be corrupt, "
                    "or the phone ran out of memory.");
        return 0;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx           = (uint32_t) n_ctx;
    cp.n_batch         = (uint32_t) n_batch;
    cp.n_ubatch        = (uint32_t) n_batch;
    cp.n_threads       = n_threads;
    cp.n_threads_batch = n_threads;

    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        set_err("Not enough memory for a " + std::to_string(n_ctx) +
                "-token context. Try a smaller model.");
        return 0;
    }

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    auto *s = new Session();
    s->model   = model;
    s->ctx     = ctx;
    s->smpl    = smpl;
    s->vocab   = llama_model_get_vocab(model);
    s->n_ctx   = (int) llama_n_ctx(ctx);
    s->n_batch = n_batch;
    s->n_gpu   = n_gpu_layers;
    s->batch   = llama_batch_init(n_batch, 0, 1);

    char desc[256] = {0};
    llama_model_desc(model, desc, sizeof(desc));
    LOGi("loaded: %s | ctx=%d", desc, s->n_ctx);
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT void JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeFree(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return;
    llama_batch_free(s->batch);
    if (s->smpl)  llama_sampler_free(s->smpl);
    if (s->ctx)   llama_free(s->ctx);
    if (s->model) llama_model_free(s->model);
    delete s;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeModelInfo(JNIEnv *env, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return env->NewStringUTF("");
    char desc[256] = {0};
    llama_model_desc(s->model, desc, sizeof(desc));
    std::string out = std::string(desc) + " | ctx " + std::to_string(s->n_ctx);
    return env->NewStringUTF(out.c_str());
}

// ---------------------------------------------------------------- template

extern "C" JNIEXPORT jstring JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeApplyTemplate(
        JNIEnv *env, jobject, jlong h, jobjectArray jroles, jobjectArray jcontents) {

    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return env->NewStringUTF("");

    const jsize n = env->GetArrayLength(jroles);
    std::vector<std::string> roles(n), contents(n);
    std::vector<llama_chat_message> msgs(n);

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
        msgs[i].role    = roles[i].c_str();
        msgs[i].content = contents[i].c_str();
    }

    // The model's own template, or ChatML when the GGUF does not carry one.
    const char *tmpl = llama_model_chat_template(s->model, nullptr);
    const char *use  = tmpl ? tmpl : "chatml";

    std::vector<char> buf(8192);
    int32_t need = llama_chat_apply_template(use, msgs.data(), msgs.size(), true,
                                             buf.data(), (int32_t) buf.size());
    if (need > (int32_t) buf.size()) {
        buf.resize(need + 1);
        need = llama_chat_apply_template(use, msgs.data(), msgs.size(), true,
                                         buf.data(), (int32_t) buf.size());
    }
    if (need < 0) {
        // Last-resort plain format so the app still answers.
        std::string fb;
        for (jsize i = 0; i < n; i++) fb += roles[i] + ": " + contents[i] + "\n";
        fb += "assistant: ";
        return env->NewStringUTF(fb.c_str());
    }
    return env->NewStringUTF(std::string(buf.data(), need).c_str());
}

// ---------------------------------------------------------------- generation

static void batch_clear(llama_batch &b) { b.n_tokens = 0; }

static void batch_add(llama_batch &b, llama_token id, llama_pos pos, bool logits) {
    const int i = b.n_tokens;
    b.token[i]     = id;
    b.pos[i]       = pos;
    b.n_seq_id[i]  = 1;
    b.seq_id[i][0] = 0;
    b.logits[i]    = logits;
    b.n_tokens++;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeStart(
        JNIEnv *env, jobject, jlong h, jstring jprompt, jint n_predict) {

    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return -1;

    s->stop.store(false);
    s->cache.clear();
    s->n_done    = 0;
    s->n_predict = n_predict > 0 ? n_predict : 1024;

    const char *prompt = env->GetStringUTFChars(jprompt, nullptr);
    const int len = (int) strlen(prompt);

    int n_tok = -llama_tokenize(s->vocab, prompt, len, nullptr, 0, true, true);
    if (n_tok <= 0) {
        env->ReleaseStringUTFChars(jprompt, prompt);
        set_err("Could not tokenize the prompt.");
        return -1;
    }
    std::vector<llama_token> toks(n_tok);
    llama_tokenize(s->vocab, prompt, len, toks.data(), n_tok, true, true);
    env->ReleaseStringUTFChars(jprompt, prompt);

    // Keep room for the reply; drop the oldest tokens if the prompt is too long.
    const int room = s->n_ctx - 64;
    if (n_tok > room) {
        toks.erase(toks.begin(), toks.begin() + (n_tok - room));
        n_tok = room;
        LOGw("prompt truncated to %d tokens", n_tok);
    }

    llama_memory_clear(llama_get_memory(s->ctx), true);
    llama_sampler_reset(s->smpl);

    // Chunked prefill: a prompt longer than one batch no longer overflows it.
    for (int i = 0; i < n_tok; i += s->n_batch) {
        const int cur = std::min(s->n_batch, n_tok - i);
        batch_clear(s->batch);
        for (int j = 0; j < cur; j++)
            batch_add(s->batch, toks[i + j], i + j, (i + j) == n_tok - 1);
        if (llama_decode(s->ctx, s->batch) != 0) {
            set_err("The model failed while reading the prompt (out of memory?).");
            return -1;
        }
    }

    s->n_cur = n_tok;
    return n_tok;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeNext(JNIEnv *env, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s || s->stop.load()) return nullptr;

    if (s->n_done >= s->n_predict || s->n_cur >= s->n_ctx - 4) return nullptr;

    const llama_token tok = llama_sampler_sample(s->smpl, s->ctx, -1);
    if (llama_vocab_is_eog(s->vocab, tok)) return nullptr;

    char piece[512];
    const int n = llama_token_to_piece(s->vocab, tok, piece, sizeof(piece), 0, true);
    if (n > 0) s->cache.append(piece, n);

    batch_clear(s->batch);
    batch_add(s->batch, tok, s->n_cur, true);
    if (llama_decode(s->ctx, s->batch) != 0) {
        set_err("Generation stopped: the model ran out of memory.");
        return nullptr;
    }
    s->n_cur++;
    s->n_done++;

    // Hold back half-finished UTF-8 sequences so emoji never arrive broken.
    if (!s->cache.empty() && is_valid_utf8(s->cache.c_str())) {
        jstring out = env->NewStringUTF(s->cache.c_str());
        s->cache.clear();
        return out;
    }
    return env->NewStringUTF("");
}

extern "C" JNIEXPORT void JNICALL
Java_com_orimind_gguflite_LlamaBridge_nativeStop(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (s) s->stop.store(true);
}

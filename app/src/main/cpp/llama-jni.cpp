// JNI bridge between the Kotlin LlamaEngine and llama.cpp.
//
// Three deliberate choices make this robust:
//   1. Methods are registered with RegisterNatives in JNI_OnLoad, so linkage
//      never depends on mangled Java_<package>_<class> symbol names.
//   2. Text crosses the boundary as UTF-16. NewStringUTF expects *modified*
//      UTF-8 and corrupts 4-byte sequences such as emoji.
//   3. Failures report llama.cpp's own log text. A sentence invented here
//      cannot distinguish an unsupported architecture from an OOM.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml.h"
#include "ggml-backend.h"
#include "gguf.h"

#define TAG "localmind"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGw(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ------------------------------------------------------------- utf conversion

static std::string jstring_to_utf8(JNIEnv *env, jstring s) {
    if (!s) return {};
    const jsize len = env->GetStringLength(s);
    const jchar *u16 = env->GetStringChars(s, nullptr);
    std::string out;
    out.reserve(len);
    for (jsize i = 0; i < len; ++i) {
        unsigned int cp = u16[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len) {
            const unsigned int lo = u16[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                ++i;
            }
        }
        if (cp < 0x80) {
            out.push_back((char) cp);
        } else if (cp < 0x800) {
            out.push_back((char) (0xC0 | (cp >> 6)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back((char) (0xE0 | (cp >> 12)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else {
            out.push_back((char) (0xF0 | (cp >> 18)));
            out.push_back((char) (0x80 | ((cp >> 12) & 0x3F)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(s, u16);
    return out;
}

static jstring utf8_to_jstring(JNIEnv *env, const std::string &s) {
    static const jchar kEmpty[1] = {0};
    if (s.empty()) return env->NewString(kEmpty, 0);

    std::vector<jchar> u16;
    u16.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        const unsigned char c = (unsigned char) s[i];
        unsigned int cp;
        int n;
        if (c < 0x80)      { cp = c;        n = 1; }
        else if (c < 0xC0) { cp = 0xFFFD;   n = 1; }   // stray continuation byte
        else if (c < 0xE0) { cp = c & 0x1F; n = 2; }
        else if (c < 0xF0) { cp = c & 0x0F; n = 3; }
        else               { cp = c & 0x07; n = 4; }
        if (i + n > s.size()) break;
        for (int k = 1; k < n; ++k) cp = (cp << 6) | ((unsigned char) s[i + k] & 0x3F);
        i += n;
        if (cp < 0x10000) {
            u16.push_back((jchar) cp);
        } else {
            cp -= 0x10000;
            u16.push_back((jchar) (0xD800 + (cp >> 10)));
            u16.push_back((jchar) (0xDC00 + (cp & 0x3FF)));
        }
    }
    if (u16.empty()) return env->NewString(kEmpty, 0);
    return env->NewString(u16.data(), (jsize) u16.size());
}

static bool utf8_is_complete(const std::string &s) {
    size_t i = 0;
    while (i < s.size()) {
        const unsigned char c = (unsigned char) s[i];
        int n;
        if (c < 0x80) n = 1;
        else if (c < 0xC0) return false;
        else if (c < 0xE0) n = 2;
        else if (c < 0xF0) n = 3;
        else if (c < 0xF8) n = 4;
        else return false;
        if (i + n > s.size()) return false;
        i += n;
    }
    return true;
}

// ------------------------------------------------------------- state

static std::atomic<bool> g_backend_ready{false};
static std::string g_err;

// llama.cpp prints the real reason for a refused load ("unknown model
// architecture", "tensor ... has wrong shape", "failed to allocate"). Keeping
// the last few error lines turns a useless generic message into a diagnosis.
static std::mutex g_log_mutex;
static std::deque<std::string> g_log_tail;

static void log_push(const char *text) {
    if (!text) return;
    std::string line(text);
    while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) line.pop_back();
    if (line.empty()) return;
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_log_tail.push_back(line);
    while (g_log_tail.size() > 8) g_log_tail.pop_front();
}

static std::string log_tail_join() {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    std::string out;
    for (const auto &l : g_log_tail) {
        if (!out.empty()) out += "\n";
        out += l;
    }
    return out;
}

static void log_tail_clear() {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_log_tail.clear();
}

static void set_err(const std::string &s) {
    const std::string tail = log_tail_join();
    g_err = tail.empty() ? s : s + "\n\nEngine log:\n" + tail;
    LOGe("%s", g_err.c_str());
}

struct Session {
    llama_model       *model = nullptr;
    llama_context     *ctx   = nullptr;
    llama_sampler     *smpl  = nullptr;
    const llama_vocab *vocab = nullptr;
    llama_batch        batch{};
    int  n_batch   = 256;
    int  n_ctx     = 0;
    int  n_cur     = 0;
    int  n_predict = 1024;
    int  n_done    = 0;
    std::atomic<bool> stop{false};
    std::string pending;
};

static void log_cb(ggml_log_level level, const char *text, void *) {
    if (!text) return;
    if (level == GGML_LOG_LEVEL_ERROR) { LOGe("%s", text); log_push(text); }
    else if (level == GGML_LOG_LEVEL_WARN) { LOGw("%s", text); log_push(text); }
}

// ------------------------------------------------------------- methods

static void jni_init(JNIEnv *, jobject) {
    if (g_backend_ready.exchange(true)) return;
    llama_log_set(log_cb, nullptr);
    llama_backend_init();
    LOGi("backend ready, %zu backends registered", ggml_backend_reg_count());
}

static jstring jni_last_error(JNIEnv *env, jobject) { return utf8_to_jstring(env, g_err); }

static jstring jni_backends(JNIEnv *env, jobject) {
    std::string out;
    for (size_t i = 0; i < ggml_backend_reg_count(); ++i) {
        if (!out.empty()) out += ", ";
        out += ggml_backend_reg_name(ggml_backend_reg_get(i));
    }
    return utf8_to_jstring(env, out.empty() ? "none" : out);
}

static jboolean jni_supports_gpu(JNIEnv *, jobject) {
    return llama_supports_gpu_offload() ? JNI_TRUE : JNI_FALSE;
}

static bool gguf_int_any(const gguf_context *g, int64_t id, int64_t &out) {
    switch (gguf_get_kv_type(g, id)) {
        case GGUF_TYPE_UINT8:  out = gguf_get_val_u8 (g, id); return true;
        case GGUF_TYPE_INT8:   out = gguf_get_val_i8 (g, id); return true;
        case GGUF_TYPE_UINT16: out = gguf_get_val_u16(g, id); return true;
        case GGUF_TYPE_INT16:  out = gguf_get_val_i16(g, id); return true;
        case GGUF_TYPE_UINT32: out = gguf_get_val_u32(g, id); return true;
        case GGUF_TYPE_INT32:  out = gguf_get_val_i32(g, id); return true;
        case GGUF_TYPE_UINT64: out = (int64_t) gguf_get_val_u64(g, id); return true;
        case GGUF_TYPE_INT64:  out = gguf_get_val_i64(g, id); return true;
        default: return false;
    }
}

static std::string gguf_arch(const gguf_context *g) {
    const int64_t id = gguf_find_key(g, "general.architecture");
    if (id >= 0 && gguf_get_kv_type(g, id) == GGUF_TYPE_STRING) return gguf_get_val_str(g, id);
    return "";
}

static jint jni_layer_count(JNIEnv *env, jobject, jstring jpath) {
    const std::string path = jstring_to_utf8(env, jpath);
    gguf_init_params p{}; p.no_alloc = true; p.ctx = nullptr;
    gguf_context *g = gguf_init_from_file(path.c_str(), p);
    if (!g) {
        set_err("Not a readable GGUF file. The header is invalid or the copy is incomplete.");
        return -1;
    }
    int64_t layers = -1;
    const std::string arch = gguf_arch(g);
    if (!arch.empty()) {
        const int64_t kid = gguf_find_key(g, (arch + ".block_count").c_str());
        if (kid >= 0) gguf_int_any(g, kid, layers);
    }
    gguf_free(g);
    return (jint) layers;
}

// Metadata for the diagnostics sheet, read without allocating tensor memory.
static jstring jni_probe(JNIEnv *env, jobject, jstring jpath) {
    const std::string path = jstring_to_utf8(env, jpath);
    gguf_init_params p{}; p.no_alloc = true; p.ctx = nullptr;
    gguf_context *g = gguf_init_from_file(path.c_str(), p);
    if (!g) return utf8_to_jstring(env, "unreadable");

    std::string out = "arch=" + (gguf_arch(g).empty() ? std::string("unknown") : gguf_arch(g));
    const std::string arch = gguf_arch(g);
    int64_t v = 0;
    if (!arch.empty()) {
        const int64_t blocks = gguf_find_key(g, (arch + ".block_count").c_str());
        if (blocks >= 0 && gguf_int_any(g, blocks, v)) out += ", layers=" + std::to_string(v);
        const int64_t ctxk = gguf_find_key(g, (arch + ".context_length").c_str());
        if (ctxk >= 0 && gguf_int_any(g, ctxk, v)) out += ", trained_ctx=" + std::to_string(v);
    }
    const int64_t ftk = gguf_find_key(g, "general.file_type");
    if (ftk >= 0 && gguf_int_any(g, ftk, v)) out += ", file_type=" + std::to_string(v);
    out += ", tensors=" + std::to_string((long long) gguf_get_n_tensors(g));
    out += ", kv=" + std::to_string((long long) gguf_get_n_kv(g));
    gguf_free(g);
    return utf8_to_jstring(env, out);
}

struct ProgressState { int last_pct = -1; };

static bool load_progress(float progress, void *user_data) {
    auto *st = static_cast<ProgressState *>(user_data);
    const int pct = (int) (progress * 100.0f);
    if (st && pct >= st->last_pct + 10) { st->last_pct = pct; LOGi("load %d%%", pct); }
    return true;   // never abort from here; cancellation is handled in Kotlin
}

static jlong jni_load(JNIEnv *env, jobject, jstring jpath,
                      jint n_gpu_layers, jint n_ctx, jint n_threads, jint n_batch,
                      jboolean use_mmap) {
    g_err.clear();
    log_tail_clear();
    const std::string path = jstring_to_utf8(env, jpath);

    ProgressState prog;
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers       = n_gpu_layers;
    mp.use_mmap           = use_mmap == JNI_TRUE;
    mp.use_mlock          = false;
    mp.progress_callback  = load_progress;
    mp.progress_callback_user_data = &prog;

    LOGi("load %s gpu=%d ctx=%d threads=%d batch=%d mmap=%d",
         path.c_str(), n_gpu_layers, n_ctx, n_threads, n_batch, (int) (use_mmap == JNI_TRUE));

    llama_model *model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) {
        set_err(n_gpu_layers > 0
            ? "The GPU backend refused this model."
            : "llama.cpp refused the weights.");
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
        set_err("Not enough memory for a " + std::to_string(n_ctx) + "-token context.");
        return 0;
    }

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    auto *s = new Session();
    s->model = model; s->ctx = ctx; s->smpl = smpl;
    s->vocab = llama_model_get_vocab(model);
    s->n_ctx = (int) llama_n_ctx(ctx);
    s->n_batch = n_batch;
    s->batch = llama_batch_init(n_batch, 0, 1);
    return reinterpret_cast<jlong>(s);
}

static void jni_free(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return;
    llama_batch_free(s->batch);
    if (s->smpl)  llama_sampler_free(s->smpl);
    if (s->ctx)   llama_free(s->ctx);
    if (s->model) llama_model_free(s->model);
    delete s;
}

static jstring jni_model_info(JNIEnv *env, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return utf8_to_jstring(env, "");
    char desc[256] = {0};
    llama_model_desc(s->model, desc, sizeof(desc));
    return utf8_to_jstring(env, std::string(desc) + " | ctx " + std::to_string(s->n_ctx));
}

static jstring jni_apply_template(JNIEnv *env, jobject, jlong h,
                                  jobjectArray jroles, jobjectArray jcontents) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return utf8_to_jstring(env, "");

    const jsize n = env->GetArrayLength(jroles);
    std::vector<std::string> roles(n), contents(n);
    std::vector<llama_chat_message> msgs(n);
    for (jsize i = 0; i < n; ++i) {
        auto jr = (jstring) env->GetObjectArrayElement(jroles, i);
        auto jc = (jstring) env->GetObjectArrayElement(jcontents, i);
        roles[i]    = jstring_to_utf8(env, jr);
        contents[i] = jstring_to_utf8(env, jc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
    }
    for (jsize i = 0; i < n; ++i) {
        msgs[i].role = roles[i].c_str();
        msgs[i].content = contents[i].c_str();
    }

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
    if (need < 0 && tmpl) {
        // The GGUF ships a Jinja template llama.cpp's built-in matcher cannot
        // recognise. ChatML is understood by most instruct models.
        need = llama_chat_apply_template("chatml", msgs.data(), msgs.size(), true,
                                         buf.data(), (int32_t) buf.size());
        if (need > (int32_t) buf.size()) {
            buf.resize(need + 1);
            need = llama_chat_apply_template("chatml", msgs.data(), msgs.size(), true,
                                             buf.data(), (int32_t) buf.size());
        }
    }
    if (need < 0) {
        std::string fb;
        for (jsize i = 0; i < n; ++i) fb += roles[i] + ": " + contents[i] + "\n";
        fb += "assistant: ";
        return utf8_to_jstring(env, fb);
    }
    return utf8_to_jstring(env, std::string(buf.data(), need));
}

static void batch_add(llama_batch &b, llama_token id, llama_pos pos, bool logits) {
    const int i = b.n_tokens;
    b.token[i] = id; b.pos[i] = pos;
    b.n_seq_id[i] = 1; b.seq_id[i][0] = 0;
    b.logits[i] = logits; b.n_tokens++;
}

static jint jni_start(JNIEnv *env, jobject, jlong h, jstring jprompt, jint n_predict) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return -1;
    s->stop.store(false);
    s->pending.clear();
    s->n_done = 0;
    s->n_predict = n_predict > 0 ? n_predict : 1024;

    const std::string prompt = jstring_to_utf8(env, jprompt);
    int n_tok = -llama_tokenize(s->vocab, prompt.c_str(), (int) prompt.size(),
                                nullptr, 0, true, true);
    if (n_tok <= 0) { set_err("Could not tokenize the prompt."); return -1; }
    std::vector<llama_token> toks(n_tok);
    llama_tokenize(s->vocab, prompt.c_str(), (int) prompt.size(),
                   toks.data(), n_tok, true, true);

    const int room = s->n_ctx - 64;
    if (n_tok > room) {
        toks.erase(toks.begin(), toks.begin() + (n_tok - room));
        n_tok = room;
        LOGw("prompt truncated to %d tokens", n_tok);
    }

    llama_memory_clear(llama_get_memory(s->ctx), true);
    llama_sampler_reset(s->smpl);

    for (int i = 0; i < n_tok; i += s->n_batch) {
        const int cur = std::min(s->n_batch, n_tok - i);
        s->batch.n_tokens = 0;
        for (int j = 0; j < cur; ++j)
            batch_add(s->batch, toks[i + j], i + j, (i + j) == n_tok - 1);
        if (llama_decode(s->ctx, s->batch) != 0) {
            set_err("The model failed while reading the prompt (out of memory?).");
            return -1;
        }
    }
    s->n_cur = n_tok;
    return n_tok;
}

static jstring jni_next(JNIEnv *env, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s || s->stop.load()) return nullptr;
    if (s->n_done >= s->n_predict || s->n_cur >= s->n_ctx - 4) return nullptr;

    const llama_token tok = llama_sampler_sample(s->smpl, s->ctx, -1);
    if (llama_vocab_is_eog(s->vocab, tok)) return nullptr;

    char piece[512];
    const int np = llama_token_to_piece(s->vocab, tok, piece, sizeof(piece), 0, true);
    if (np > 0) s->pending.append(piece, np);

    s->batch.n_tokens = 0;
    batch_add(s->batch, tok, s->n_cur, true);
    if (llama_decode(s->ctx, s->batch) != 0) {
        set_err("Generation stopped: the model ran out of memory.");
        return nullptr;
    }
    s->n_cur++; s->n_done++;

    if (!s->pending.empty() && utf8_is_complete(s->pending)) {
        jstring out = utf8_to_jstring(env, s->pending);
        s->pending.clear();
        return out;
    }
    return utf8_to_jstring(env, "");
}

static void jni_stop(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (s) s->stop.store(true);
}

// ------------------------------------------------------------- registration

static const JNINativeMethod kMethods[] = {
    {"nativeInit",          "()V",                         (void *) jni_init},
    {"nativeLastError",     "()Ljava/lang/String;",        (void *) jni_last_error},
    {"nativeBackends",      "()Ljava/lang/String;",        (void *) jni_backends},
    {"nativeSupportsGpu",   "()Z",                         (void *) jni_supports_gpu},
    {"nativeLayerCount",    "(Ljava/lang/String;)I",       (void *) jni_layer_count},
    {"nativeProbe",         "(Ljava/lang/String;)Ljava/lang/String;", (void *) jni_probe},
    {"nativeLoad",          "(Ljava/lang/String;IIIIZ)J",  (void *) jni_load},
    {"nativeFree",          "(J)V",                        (void *) jni_free},
    {"nativeModelInfo",     "(J)Ljava/lang/String;",       (void *) jni_model_info},
    {"nativeApplyTemplate", "(J[Ljava/lang/String;[Ljava/lang/String;)Ljava/lang/String;", (void *) jni_apply_template},
    {"nativeStart",         "(JLjava/lang/String;I)I",     (void *) jni_start},
    {"nativeNext",          "(J)Ljava/lang/String;",       (void *) jni_next},
    {"nativeStop",          "(J)V",                        (void *) jni_stop},
};

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = env->FindClass("com/localmind/app/engine/LlamaEngine");
    if (!cls) { LOGe("LlamaEngine class not found"); return JNI_ERR; }
    if (env->RegisterNatives(cls, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) != JNI_OK) {
        LOGe("RegisterNatives failed");
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

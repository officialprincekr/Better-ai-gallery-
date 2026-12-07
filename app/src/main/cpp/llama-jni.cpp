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
#include <cstring>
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
        else if (c < 0xC0) { cp = 0xFFFD;   n = 1; }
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

static std::atomic<bool> g_backend_ready{false};
static std::string g_err;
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
    for (const auto &line : g_log_tail) {
        if (!out.empty()) out += "\n";
        out += line;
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

// --- Sampling defaults ----------------------------------------------------
// A chat assistant is judged on being right, not on being surprising. The
// engine's own example default of 0.7 is a creative setting: on a 2B-class
// model it is a direct cause of wrong arithmetic and invented facts, because
// the second or third most likely token is chosen often enough to derail a
// short factual answer. These values keep the distribution tight while leaving
// enough freedom that longer answers do not loop. Every one of them can be
// changed from the UI through nativeSetSampling.
static constexpr float kDefaultTemp          = 0.30f;
static constexpr int   kDefaultTopK          = 40;
static constexpr float kDefaultTopP          = 0.90f;
static constexpr float kDefaultMinP          = 0.05f;
static constexpr float kDefaultRepeatPenalty = 1.05f;
static constexpr int   kDefaultRepeatLastN   = 64;

struct Session {
    llama_model       *model = nullptr;
    llama_context     *ctx   = nullptr;
    llama_sampler     *smpl  = nullptr;
    const llama_vocab *vocab = nullptr;
    llama_batch_ext   *batch = nullptr;
    int n_batch = 256;
    int n_ctx = 0;
    int n_cur = 0;
    int n_predict = 1024;
    int n_done = 0;
    std::atomic<bool> stop{false};
    std::string pending;
    // Text that has been decoded from tokens but not yet released to Java,
    // because it might still be the start of a chat-template end-of-turn
    // marker (see find_stop_marker / partial_marker_suffix_len below).
    std::string hold;
    // True while the model is inside a reasoning span it does not intend the
    // user to read (Gemma 4's <|channel>thought ... <channel|>). Text
    // generated in this state is dropped instead of streamed to the UI.
    bool in_thought = false;
    // Short label describing which devices the engine was told to use for
    // this session (reported by jni_model_info for the diagnostics sheet).
    std::string device_label;
    bool offload_disabled = false;

    // Exact token sequence currently held in this context's memory, prompt and
    // generated reply alike. The next turn compares its own tokens against
    // this record and re-decodes only the part that differs, which is what
    // turns a growing chat from "re-read everything" into "read the new
    // question". Cleared whenever the record can no longer be trusted.
    std::vector<llama_token> cached;
    int reused = 0;

    // Live sampling parameters, so the UI can change them without a reload.
    float temp           = kDefaultTemp;
    int   top_k          = kDefaultTopK;
    float top_p          = kDefaultTopP;
    float min_p          = kDefaultMinP;
    float repeat_penalty = kDefaultRepeatPenalty;
    int   repeat_last_n  = kDefaultRepeatLastN;
};

// Builds the sampler chain in the order llama.cpp's own tools use: penalties
// first (they only make sense on the full distribution), then the truncation
// filters from coarse to fine, then temperature, then the choice itself.
// temp <= 0 means greedy, where no distribution step is wanted at all.
static llama_sampler *build_sampler(const Session *s) {
    llama_sampler *chain = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (s->repeat_penalty > 1.0f && s->repeat_last_n > 0) {
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
            llama_vocab_n_tokens(s->vocab), s->repeat_last_n, s->repeat_penalty, 0.0f, 0.0f));
    }
    if (s->temp <= 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
        return chain;
    }
    if (s->top_k > 0) {
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(s->top_k));
    }
    if (s->top_p > 0.0f && s->top_p < 1.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(s->top_p, 1));
    }
    if (s->min_p > 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_min_p(s->min_p, 1));
    }
    llama_sampler_chain_add(chain, llama_sampler_init_temp(s->temp));
    llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    return chain;
}

static void log_cb(ggml_log_level level, const char *text, void *) {
    if (!text) return;
    if (level == GGML_LOG_LEVEL_ERROR) { LOGe("%s", text); log_push(text); }
    else if (level == GGML_LOG_LEVEL_WARN) { LOGw("%s", text); log_push(text); }
}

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

static jstring jni_probe(JNIEnv *env, jobject, jstring jpath) {
    const std::string path = jstring_to_utf8(env, jpath);
    gguf_init_params p{}; p.no_alloc = true; p.ctx = nullptr;
    gguf_context *g = gguf_init_from_file(path.c_str(), p);
    if (!g) return utf8_to_jstring(env, "unreadable");
    const std::string arch = gguf_arch(g);
    std::string out = "arch=" + (arch.empty() ? std::string("unknown") : arch);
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
    return true;
}

static void batch_set_tokens(llama_batch_ext *batch, const llama_token *tokens,
                             int32_t n_tokens, llama_pos pos_0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n_tokens; ++i) {
        const int32_t index = llama_batch_ext_add_token(batch, 0, tokens[i]);
        const llama_pos pos = pos_0 + i;
        llama_batch_ext_set_pos(batch, index, &pos);
    }
    llama_batch_ext_set_output_logits(batch, n_tokens - 1, true);
}

static jlong jni_load(JNIEnv *env, jobject, jstring jpath,
                      jint n_gpu_layers, jint n_ctx, jint n_threads, jint n_batch,
                      jboolean use_mmap) {
    g_err.clear();
    log_tail_clear();
    const std::string path = jstring_to_utf8(env, jpath);
    ProgressState prog;
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = n_gpu_layers;
    // v1.1.1 replaced the use_mmap/use_mlock booleans with this enum.
    // MMAP is the fast path; NONE is the plain-read retry used by the
    // load fallback chain when mmap fails on a device.
    mp.load_mode = (use_mmap == JNI_TRUE) ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
    mp.progress_callback = load_progress;
    mp.progress_callback_user_data = &prog;

    // CPU mode must mean CPU only, even in a GPU-capable APK. Leaving
    // mp.devices at NULL lets llama.cpp register every available backend,
    // which on this build means Vulkan. The Vulkan backend then allocates
    // host-shared buffers from the same mobile RAM pool the mapped weights
    // page into, and the same model that fits in the CPU-only APK is killed
    // by Android's low-memory killer here. Pinning devices to {CPU, NULL}
    // keeps the Vulkan device out of the scheduler for this session.
    // The list is copied by llama.cpp internally, so a local array is enough.
    ggml_backend_dev_t cpu_devices[2] = { nullptr, nullptr };
    std::string device_label;
    if (n_gpu_layers == 0) {
        cpu_devices[0] = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
        if (cpu_devices[0]) {
            mp.devices = cpu_devices;
            device_label = "CPU only";
        } else {
            device_label = "all available (CPU device lookup failed)";
        }
    } else {
        device_label = (n_gpu_layers > 0 ? "all available (GPU preferred)" : "all available");
    }

    LOGi("load %s gpu=%d ctx=%d threads=%d batch=%d mmap=%d devices=%s",
         path.c_str(), n_gpu_layers, n_ctx, n_threads, n_batch,
         (int) (use_mmap == JNI_TRUE), device_label.c_str());
    llama_model *model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) {
        set_err(n_gpu_layers > 0 ? "The GPU backend refused this model." : "llama.cpp refused the weights.");
        return 0;
    }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) n_ctx;
    cp.n_batch = (uint32_t) n_batch;
    cp.n_ubatch = (uint32_t) n_batch;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    // Default offload_kqv / op_offload are true, which will push the KV cache
    // and intermediate tensor ops onto the first GPU device available. In CPU
    // mode this would re-introduce the Vulkan allocation the devices pin just
    // avoided. Keep them on CPU.
    const bool offload_disabled = (n_gpu_layers == 0);
    if (offload_disabled) {
        cp.offload_kqv = false;
        cp.op_offload = false;
    }
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        set_err("Not enough memory for a " + std::to_string(n_ctx) + "-token context.");
        return 0;
    }
    auto *s = new Session();
    s->model = model;
    s->ctx = ctx;
    s->vocab = llama_model_get_vocab(model);
    s->smpl = build_sampler(s);
    s->n_ctx = (int) llama_n_ctx(ctx);
    s->n_batch = n_batch;
    s->batch = llama_batch_ext_init(ctx);
    s->device_label = device_label;
    s->offload_disabled = offload_disabled;
    if (!s->batch) {
        llama_sampler_free(s->smpl);
        llama_free(ctx);
        llama_model_free(model);
        delete s;
        set_err("Could not allocate the inference batch.");
        return 0;
    }
    return reinterpret_cast<jlong>(s);
}

static void jni_free(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return;
    if (s->batch) llama_batch_ext_free(s->batch);
    if (s->smpl) llama_sampler_free(s->smpl);
    if (s->ctx) llama_free(s->ctx);
    if (s->model) llama_model_free(s->model);
    delete s;
}

// Replaces the sampler chain in place. Called after a load and whenever the
// user changes a value, so a preset switch never costs a model reload.
static void jni_set_sampling(JNIEnv *, jobject, jlong h,
                             jfloat temp, jint top_k, jfloat top_p, jfloat min_p,
                             jfloat repeat_penalty, jint repeat_last_n) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return;
    s->temp           = temp;
    s->top_k          = top_k;
    s->top_p          = top_p;
    s->min_p          = min_p;
    s->repeat_penalty = repeat_penalty;
    s->repeat_last_n  = repeat_last_n;
    llama_sampler *fresh = build_sampler(s);
    if (!fresh) return;
    llama_sampler *old = s->smpl;
    s->smpl = fresh;
    if (old) llama_sampler_free(old);
    LOGi("sampling temp=%.2f top_k=%d top_p=%.2f min_p=%.2f repeat=%.2f last_n=%d",
         (double) temp, (int) top_k, (double) top_p, (double) min_p,
         (double) repeat_penalty, (int) repeat_last_n);
}

/** Tokens of the last prompt that were already in memory and not re-read. */
static jint jni_reused_tokens(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    return s ? (jint) s->reused : 0;
}

static jstring jni_model_info(JNIEnv *env, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return utf8_to_jstring(env, "");
    char desc[256] = {0};
    llama_model_desc(s->model, desc, sizeof(desc));
    std::string out(desc);
    out += " | ctx " + std::to_string(s->n_ctx);
    out += " | devices: " + (s->device_label.empty() ? std::string("unknown") : s->device_label);
    out += " | offload_kqv=" + std::string(s->offload_disabled ? "off" : "on");
    // Which prompt format the engine will actually use. A model whose GGUF
    // carries no template is formatted with chatml, and a model trained on a
    // different format will answer poorly. This is the first line to read
    // when a newly imported GGUF behaves oddly.
    const char *tmpl = llama_model_chat_template(s->model, nullptr);
    out += " | template: " + std::string(tmpl ? "from model" : "none, using chatml");
    return utf8_to_jstring(env, out);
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
        roles[i] = jstring_to_utf8(env, jr);
        contents[i] = jstring_to_utf8(env, jc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
    }
    for (jsize i = 0; i < n; ++i) {
        msgs[i].role = roles[i].c_str();
        msgs[i].content = contents[i].c_str();
    }
    const char *tmpl = llama_model_chat_template(s->model, nullptr);
    const char *use = tmpl ? tmpl : "chatml";
    std::vector<char> buf(8192);
    int32_t need = llama_chat_apply_template(use, msgs.data(), msgs.size(), true,
                                             buf.data(), (int32_t) buf.size());
    if (need > (int32_t) buf.size()) {
        buf.resize(need + 1);
        need = llama_chat_apply_template(use, msgs.data(), msgs.size(), true,
                                         buf.data(), (int32_t) buf.size());
    }
    if (need < 0 && tmpl) {
        need = llama_chat_apply_template("chatml", msgs.data(), msgs.size(), true,
                                         buf.data(), (int32_t) buf.size());
        if (need > (int32_t) buf.size()) {
            buf.resize(need + 1);
            need = llama_chat_apply_template("chatml", msgs.data(), msgs.size(), true,
                                             buf.data(), (int32_t) buf.size());
        }
    }
    if (need < 0) {
        std::string fallback;
        for (jsize i = 0; i < n; ++i) fallback += roles[i] + ": " + contents[i] + "\n";
        fallback += "assistant: ";
        return utf8_to_jstring(env, fallback);
    }
    return utf8_to_jstring(env, std::string(buf.data(), need));
}

static jint jni_start(JNIEnv *env, jobject, jlong h, jstring jprompt, jint n_predict) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return -1;
    s->stop.store(false);
    s->pending.clear();
    s->hold.clear();
    s->in_thought = false;
    s->n_done = 0;
    s->reused = 0;
    s->n_predict = n_predict > 0 ? n_predict : 1024;
    const std::string prompt = jstring_to_utf8(env, jprompt);

    // The prompt arriving here has already been through the model's own chat
    // template, and most modern templates emit the model's BOS text as their
    // first characters. With parse_special=true that text becomes a real BOS
    // token, so asking the tokenizer for add_special=true as well produced a
    // prompt beginning with two BOS tokens. Models trained on exactly one
    // degrade sharply from the duplicate: truncated, empty or off-topic
    // answers. Tokenize the text as-is, then make sure the sequence carries
    // exactly one leading BOS if, and only if, this vocab asks for one.
    int n_tok = -llama_tokenize(s->vocab, prompt.c_str(), (int) prompt.size(),
                                nullptr, 0, false, true);
    if (n_tok <= 0) { set_err("Could not tokenize the prompt."); return -1; }
    std::vector<llama_token> toks(n_tok);
    if (llama_tokenize(s->vocab, prompt.c_str(), (int) prompt.size(),
                       toks.data(), n_tok, false, true) < 0) {
        set_err("Could not tokenize the prompt.");
        return -1;
    }
    const llama_token bos = llama_vocab_bos(s->vocab);
    if (bos != LLAMA_TOKEN_NULL) {
        if (llama_vocab_get_add_bos(s->vocab) && (toks.empty() || toks.front() != bos)) {
            toks.insert(toks.begin(), bos);
        }
        while (toks.size() > 1 && toks[0] == bos && toks[1] == bos) {
            toks.erase(toks.begin());
        }
    }
    n_tok = (int) toks.size();

    const int room = s->n_ctx - 64;
    bool truncated = false;
    if (n_tok > room) {
        toks.erase(toks.begin(), toks.begin() + (n_tok - room));
        n_tok = room;
        truncated = true;
        LOGw("prompt truncated to %d tokens", n_tok);
    }

    // Reuse whatever of this prompt is already decoded in the context.
    //
    // A chat prompt is the whole transcript re-templated, so turn N+1 begins
    // with almost exactly the tokens of turn N plus its answer. Clearing the
    // memory and decoding all of it again made the wait before the first token
    // grow with the conversation rather than with the new question. Keeping
    // the common prefix and removing only the divergent tail turns that into
    // reading just what the user typed.
    //
    // Truncation shifts every position, so the record no longer describes what
    // is in memory and is discarded. One token of the prefix is always
    // re-decoded, because the sampler needs logits for the final position.
    llama_memory_t mem = llama_get_memory(s->ctx);
    size_t common = 0;
    if (!truncated) {
        const size_t limit = std::min(s->cached.size(), (size_t) n_tok);
        while (common < limit && s->cached[common] == toks[common]) ++common;
    }
    if (common > 0 && common == (size_t) n_tok) --common;
    if (common > 0 && !llama_memory_seq_rm(mem, 0, (llama_pos) common, -1)) {
        LOGw("context cannot be partially reused; rebuilding");
        common = 0;
    }
    if (common == 0) {
        llama_memory_clear(mem, true);
    }
    s->reused = (int) common;
    LOGi("prompt %d tokens, %d reused from the previous turn", n_tok, s->reused);

    llama_sampler_reset(s->smpl);
    for (int i = (int) common; i < n_tok; i += s->n_batch) {
        const int cur = std::min(s->n_batch, n_tok - i);
        batch_set_tokens(s->batch, toks.data() + i, cur, i);
        if (llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch)) {
            set_err("The model failed while reading the prompt (out of memory?).");
            s->cached.clear();
            return -1;
        }
    }
    s->cached.assign(toks.begin(), toks.end());
    s->n_cur = n_tok;
    return n_tok;
}

// --- Chat-template end-of-turn markers ------------------------------------
// Several GGUFs use a template whose turn-end text is not registered as a
// true EOG token in the vocab (llama_vocab_is_eog never fires for it), so
// the model keeps "talking" and the raw marker gets printed to the user and
// then echoed back from conversation history on every later turn. Every
// production chat client works around this the same way: watch generated
// text itself for known markers and cut there, rather than trusting the
// tokenizer alone. This list covers ChatML, Gemma 1-3, Gemma 4, Llama 3,
// Phi and the generic sentence-end token used by many base models.
static const char *const kStopMarkers[] = {
    "<|im_end|>", "<|im_start|>", "<end_of_turn>", "<start_of_turn>", "<|eot_id|>",
    "<|endoftext|>", "<|end|>", "</s>",
    "<|user|>", "<|assistant|>", "<|system|>",
    // Gemma 4 replaced <start_of_turn>/<end_of_turn> with this pair, and ends
    // a turn before a tool result is injected by the host application.
    "<turn|>", "<|turn>", "<|tool_call>", "<tool_call|>",
    "<|tool_response>", "<tool_response|>",
};
static constexpr size_t kStopMarkerCount = sizeof(kStopMarkers) / sizeof(kStopMarkers[0]);

// A reasoning span the model does not intend the user to read. Gemma 4 opens
// one with <|channel>thought and closes it with <channel|>; its documentation
// warns that a model may emit one even when thinking is switched off. Showing
// it as the answer, or spending the whole token budget inside it, is exactly
// what makes a reply look empty or nonsensical.
static const char *const kThoughtOpen  = "<|channel>";
static const char *const kThoughtClose = "<channel|>";

// One more than the longest marker above ("<|tool_response>" = 16 chars).
static constexpr size_t kMaxMarkerLen = 17;

// Earliest position in `text` where a full marker starts, or npos if none.
static size_t find_stop_marker(const std::string &text) {
    size_t best = std::string::npos;
    for (size_t i = 0; i < kStopMarkerCount; ++i) {
        const size_t pos = text.find(kStopMarkers[i]);
        if (pos != std::string::npos && (best == std::string::npos || pos < best)) best = pos;
    }
    return best;
}

// Length of the longest suffix of `text` that is a prefix of `marker`.
static size_t partial_suffix_len(const std::string &text, const char *marker) {
    const size_t mlen = strlen(marker);
    if (mlen < 2 || text.empty()) return 0;
    const size_t max_check = std::min(text.size(), mlen - 1);
    for (size_t len = max_check; len >= 1; --len) {
        if (strncmp(marker, text.c_str() + (text.size() - len), len) == 0) return len;
    }
    return 0;
}

// Length of the longest suffix of `text` that could still grow into any
// marker. That suffix must be withheld from the UI one more token in case
// the marker completes.
static size_t partial_marker_suffix_len(const std::string &text) {
    size_t best = 0;
    for (size_t i = 0; i < kStopMarkerCount; ++i) {
        best = std::max(best, partial_suffix_len(text, kStopMarkers[i]));
    }
    best = std::max(best, partial_suffix_len(text, kThoughtOpen));
    return best;
}

static jstring jni_next(JNIEnv *env, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (!s) return nullptr;
    if (s->stop.load() || s->n_done >= s->n_predict || s->n_cur >= s->n_ctx - 4) {
        // Flush anything still withheld (e.g. hit the token limit mid-marker-check)
        // so nothing typed by the model is silently lost. Text held inside an
        // unterminated reasoning span is dropped: it was never meant to be read.
        if (!s->hold.empty() && !s->in_thought) {
            const std::string leftover = s->hold;
            s->hold.clear();
            return utf8_to_jstring(env, leftover);
        }
        s->hold.clear();
        return nullptr;
    }
    const llama_token tok = llama_sampler_sample(s->smpl, s->ctx, -1);
    if (llama_vocab_is_eog(s->vocab, tok)) return nullptr;
    char piece[512];
    const int np = llama_token_to_piece(s->vocab, tok, piece, sizeof(piece), 0, true);
    if (np > 0) s->pending.append(piece, np);
    batch_set_tokens(s->batch, &tok, 1, s->n_cur);
    if (llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch)) {
        set_err("Generation stopped: the model ran out of memory.");
        return nullptr;
    }
    s->n_cur++;
    s->n_done++;
    // The reply is part of the next turn's prompt, so recording it here is
    // what lets a follow-up question reuse the whole conversation.
    s->cached.push_back(tok);
    if (s->pending.empty() || !utf8_is_complete(s->pending)) {
        return utf8_to_jstring(env, "");
    }
    s->hold += s->pending;
    s->pending.clear();

    // Walk the held text, peeling off reasoning spans and stopping at the
    // first real end-of-turn marker. The loop matters because one token can
    // close a thought and open the answer in the same step.
    std::string release;
    bool ended = false;
    while (true) {
        if (s->in_thought) {
            const size_t close = s->hold.find(kThoughtClose);
            if (close == std::string::npos) {
                const size_t keep = partial_suffix_len(s->hold, kThoughtClose);
                s->hold = s->hold.substr(s->hold.size() - keep);
                break;
            }
            s->hold.erase(0, close + strlen(kThoughtClose));
            s->in_thought = false;
            continue;
        }
        const size_t stop_pos = find_stop_marker(s->hold);
        const size_t open_pos = s->hold.find(kThoughtOpen);
        if (stop_pos != std::string::npos &&
            (open_pos == std::string::npos || stop_pos < open_pos)) {
            release += s->hold.substr(0, stop_pos);
            s->hold.clear();
            ended = true;
            break;
        }
        if (open_pos != std::string::npos) {
            release += s->hold.substr(0, open_pos);
            s->hold.erase(0, open_pos + strlen(kThoughtOpen));
            s->in_thought = true;
            continue;
        }
        const size_t keep = partial_marker_suffix_len(s->hold);
        release += s->hold.substr(0, s->hold.size() - keep);
        s->hold = s->hold.substr(s->hold.size() - keep);
        break;
    }
    if (ended) s->stop.store(true); // end the turn here; next call returns nullptr
    return utf8_to_jstring(env, release); // may legitimately be ""
}

static void jni_stop(JNIEnv *, jobject, jlong h) {
    auto *s = reinterpret_cast<Session *>(h);
    if (s) s->stop.store(true);
}

static const JNINativeMethod kMethods[] = {
    {"nativeInit",          "()V",                         (void *) jni_init},
    {"nativeLastError",     "()Ljava/lang/String;",        (void *) jni_last_error},
    {"nativeBackends",      "()Ljava/lang/String;",        (void *) jni_backends},
    {"nativeSupportsGpu",   "()Z",                         (void *) jni_supports_gpu},
    {"nativeLayerCount",    "(Ljava/lang/String;)I",       (void *) jni_layer_count},
    {"nativeProbe",         "(Ljava/lang/String;)Ljava/lang/String;", (void *) jni_probe},
    {"nativeLoad",          "(Ljava/lang/String;IIIIZ)J",  (void *) jni_load},
    {"nativeFree",          "(J)V",                        (void *) jni_free},
    {"nativeSetSampling",   "(JFIFFFI)V",                  (void *) jni_set_sampling},
    {"nativeReusedTokens",  "(J)I",                        (void *) jni_reused_tokens},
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

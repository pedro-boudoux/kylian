#include <android/log.h>
#include <jni.h>

#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "parakeet.h"
#include "parakeet_loader.h"

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace {

constexpr const char * kLogTag = "KylianParakeet";

// The flag of the pass that this thread is running, if any.
thread_local std::atomic<bool> * t_abort_flag = nullptr;

// Only forward fatal errors to logcat so model internals or transcript text are never logged.
void quiet_log_callback(enum ggml_log_level level, const char * text, void * /* user_data */) {
    const bool cancelled = t_abort_flag != nullptr && t_abort_flag->load(std::memory_order_acquire);
    if (level == GGML_LOG_LEVEL_ERROR && text != nullptr && !cancelled) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s", text);
    }
}

void ensure_runtime_initialized() {
    static std::once_flag once;
    std::call_once(once, []() {
        ggml_log_set(quiet_log_callback, nullptr);
        parakeet_log_set(quiet_log_callback, nullptr);
        ggml_backend_load_all();
    });
}

struct EngineHandle {
    parakeet_context * ctx = nullptr;

    // Serializes parakeet_full() and parakeet_free() on this context.
    std::mutex decode_mutex;

    // Tiny lock for cancellation bookkeeping; never held while decoding.
    std::mutex state_mutex;
    bool closed = false;
    jlong active_call_id = 0;
    std::unordered_set<jlong> cancelled_calls;
    std::atomic<bool> abort_flag{false};
};

std::mutex g_registry_mutex;
std::unordered_map<jlong, std::shared_ptr<EngineHandle>> g_engines;
std::atomic<jlong> g_next_handle{1};

std::shared_ptr<EngineHandle> find_engine(jlong handle) {
    if (handle <= 0) {
        return nullptr;
    }
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    auto it = g_engines.find(handle);
    return it == g_engines.end() ? nullptr : it->second;
}

bool check_abort(void * user_data) {
    auto * flag = static_cast<std::atomic<bool> *>(user_data);
    return flag->load(std::memory_order_acquire);
}

void throw_runtime(JNIEnv * env, const char * message) {
    if (env->ExceptionCheck()) {
        return;
    }
    jclass cls = env->FindClass("java/lang/RuntimeException");
    if (cls != nullptr) {
        env->ThrowNew(cls, message);
        env->DeleteLocalRef(cls);
    }
}

} // namespace

extern "C" enum ggml_status __real_ggml_backend_sched_graph_compute(ggml_backend_sched_t sched, struct ggml_cgraph * graph);

// The encoder is one large graph. After it come small ones, several for every word.
constexpr int kSmallGraph = 200;

// parakeet_full() looks at its abort callback only between graphs, and the encoder is one graph that
// takes nearly all the time. Handing the callback to the CPU backend stops it within one operation.
// The small graphs run on this thread alone, because starting a second one takes longer than it helps.
extern "C" enum ggml_status __wrap_ggml_backend_sched_graph_compute(ggml_backend_sched_t sched, struct ggml_cgraph * graph) {
    for (int i = 0; i < ggml_backend_sched_get_n_backends(sched); ++i) {
        ggml_backend_t backend = ggml_backend_sched_get_backend(sched, i);
        if (ggml_backend_is_cpu(backend)) {
            ggml_backend_cpu_set_abort_callback(backend, t_abort_flag != nullptr ? check_abort : nullptr, t_abort_flag);
            if (ggml_graph_n_nodes(graph) < kSmallGraph) {
                ggml_backend_cpu_set_n_threads(backend, 1);
            }
        }
    }
    return __real_ggml_backend_sched_graph_compute(sched, graph);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_kylian_dictation_local_NativeParakeet_nativeInit(
    JNIEnv * env,
    jobject /* thiz */,
    jstring model_path
) {
    if (model_path == nullptr) {
        return 0;
    }
    ensure_runtime_initialized();

    const char * path_chars = env->GetStringUTFChars(model_path, nullptr);
    if (path_chars == nullptr) {
        return 0;
    }
    std::string path(path_chars);
    env->ReleaseStringUTFChars(model_path, path_chars);

    parakeet_context_params params = parakeet_context_default_params();
    params.use_gpu = false;
    parakeet_context * ctx = load_parakeet(path, params);
    if (ctx == nullptr) {
        return 0;
    }

    auto engine = std::make_shared<EngineHandle>();
    engine->ctx = ctx;

    const jlong handle = g_next_handle.fetch_add(1, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(g_registry_mutex);
        g_engines.emplace(handle, std::move(engine));
    }
    return handle;
}

extern "C" JNIEXPORT void JNICALL
Java_com_kylian_dictation_local_NativeParakeet_nativeAbort(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle,
    jlong call_id
) {
    auto engine = find_engine(handle);
    if (!engine) {
        return;
    }
    std::lock_guard<std::mutex> lock(engine->state_mutex);
    if (engine->active_call_id == call_id) {
        engine->abort_flag.store(true, std::memory_order_release);
    } else if (!engine->closed) {
        // Bound the set in case an unused call_id is ever aborted.
        if (engine->cancelled_calls.size() > 64) {
            engine->cancelled_calls.clear();
        }
        engine->cancelled_calls.insert(call_id);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_kylian_dictation_local_NativeParakeet_nativeFree(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    std::shared_ptr<EngineHandle> engine;
    {
        std::lock_guard<std::mutex> lock(g_registry_mutex);
        auto it = g_engines.find(handle);
        if (it == g_engines.end()) {
            return;
        }
        engine = std::move(it->second);
        g_engines.erase(it);
    }
    {
        std::lock_guard<std::mutex> lock(engine->state_mutex);
        engine->closed = true;
        engine->abort_flag.store(true, std::memory_order_release);
    }
    std::lock_guard<std::mutex> decode_lock(engine->decode_mutex);
    if (engine->ctx != nullptr) {
        parakeet_free(engine->ctx);
        engine->ctx = nullptr;
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_kylian_dictation_local_NativeParakeet_nativeDecode(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jlong call_id,
    jshortArray pcm_samples,
    jint length,
    jint threads
) {
    auto engine = find_engine(handle);
    if (!engine) {
        return nullptr;
    }
    if (pcm_samples == nullptr || length <= 0) {
        jclass token_cls = env->FindClass("com/kylian/dictation/local/NativeToken");
        if (token_cls == nullptr) {
            return nullptr;
        }
        jobjectArray empty = env->NewObjectArray(0, token_cls, nullptr);
        env->DeleteLocalRef(token_cls);
        return empty;
    }

    const jsize array_len = env->GetArrayLength(pcm_samples);
    const int n_samples = std::min<int>(length, array_len);
    std::vector<float> audio(static_cast<size_t>(n_samples));
    {
        std::vector<jshort> raw(static_cast<size_t>(n_samples));
        env->GetShortArrayRegion(pcm_samples, 0, n_samples, raw.data());
        if (env->ExceptionCheck()) {
            return nullptr;
        }
        for (int i = 0; i < n_samples; ++i) {
            audio[static_cast<size_t>(i)] = static_cast<float>(raw[static_cast<size_t>(i)]) / 32768.0f;
        }
    }

    std::lock_guard<std::mutex> decode_lock(engine->decode_mutex);
    {
        std::lock_guard<std::mutex> state_lock(engine->state_mutex);
        if (engine->closed || engine->ctx == nullptr) {
            return nullptr;
        }
        if (engine->cancelled_calls.erase(call_id) > 0) {
            return nullptr;
        }
        engine->active_call_id = call_id;
        engine->abort_flag.store(false, std::memory_order_release);
    }

    parakeet_full_params params = parakeet_full_default_params(PARAKEET_SAMPLING_GREEDY);
    params.n_threads = std::max(1, static_cast<int>(threads));
    params.no_context = true;
    params.abort_callback = check_abort;
    params.abort_callback_user_data = &engine->abort_flag;

    t_abort_flag = &engine->abort_flag;
    const int rc = parakeet_full(engine->ctx, params, audio.data(), n_samples);
    t_abort_flag = nullptr;

    bool aborted = false;
    {
        std::lock_guard<std::mutex> state_lock(engine->state_mutex);
        aborted = engine->abort_flag.load(std::memory_order_acquire) || engine->closed;
        engine->active_call_id = 0;
    }

    if (aborted) {
        return nullptr;
    }
    if (rc != 0) {
        std::string msg = "Parakeet decode failed (code " + std::to_string(rc) + ")";
        throw_runtime(env, msg.c_str());
        return nullptr;
    }

    struct RawToken {
        std::string text;
        int32_t start_cs;
        int32_t end_cs;
        float probability;
    };
    std::vector<RawToken> collected;
    const int n_segments = parakeet_full_n_segments(engine->ctx);
    for (int i = 0; i < n_segments; ++i) {
        const int n_tokens = parakeet_full_n_tokens(engine->ctx, i);
        collected.reserve(collected.size() + static_cast<size_t>(n_tokens));
        for (int j = 0; j < n_tokens; ++j) {
            const parakeet_token_data data = parakeet_full_get_token_data(engine->ctx, i, j);
            const char * piece = parakeet_token_to_str(engine->ctx, data.id);
            if (piece == nullptr) {
                continue;
            }
            const int64_t t0 = std::max<int64_t>(0, data.t0);
            const int64_t t1 = std::max<int64_t>(t0, data.t1);
            collected.push_back(RawToken{
                piece,
                static_cast<int32_t>(std::min<int64_t>(t0, INT32_MAX)),
                static_cast<int32_t>(std::min<int64_t>(t1, INT32_MAX)),
                data.p,
            });
        }
    }

    jclass token_cls = env->FindClass("com/kylian/dictation/local/NativeToken");
    if (token_cls == nullptr) {
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(token_cls, "<init>", "([BIIF)V");
    if (ctor == nullptr) {
        env->DeleteLocalRef(token_cls);
        return nullptr;
    }

    jobjectArray out = env->NewObjectArray(static_cast<jsize>(collected.size()), token_cls, nullptr);
    if (out == nullptr) {
        env->DeleteLocalRef(token_cls);
        return nullptr;
    }

    for (size_t i = 0; i < collected.size(); ++i) {
        const auto & tok = collected[i];
        const auto byte_len = static_cast<jsize>(tok.text.size());
        jbyteArray bytes = env->NewByteArray(byte_len);
        if (bytes == nullptr) {
            env->DeleteLocalRef(out);
            env->DeleteLocalRef(token_cls);
            return nullptr;
        }
        if (byte_len > 0) {
            env->SetByteArrayRegion(
                bytes,
                0,
                byte_len,
                reinterpret_cast<const jbyte *>(tok.text.data())
            );
        }
        jobject item = env->NewObject(token_cls, ctor, bytes, tok.start_cs, tok.end_cs, tok.probability);
        env->DeleteLocalRef(bytes);
        if (item == nullptr) {
            env->DeleteLocalRef(out);
            env->DeleteLocalRef(token_cls);
            return nullptr;
        }
        env->SetObjectArrayElement(out, static_cast<jsize>(i), item);
        env->DeleteLocalRef(item);
    }

    env->DeleteLocalRef(token_cls);
    return out;
}

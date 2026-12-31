#include <jni.h>

#include "engine.h"

#include <condition_variable>
#include <iterator>
#include <mutex>
#include <string>

// A thin layer over the C interface of LiteRT-LM. The library for Kotlin cannot rewind a session, and
// without that the model has to read its instructions again, for seconds, before every request.

namespace {

constexpr const char * kStart = "start";

// The model can also read 1024 tokens at once, but nothing here is that long, and loading it takes time.
constexpr const char * kParts[] = {"prefill_128", "decode", "verify"};

/** What the runtime has written, on its own thread, and the caller has not picked up yet. */
struct Stream {
    std::mutex mutex;
    std::condition_variable changed;
    std::string text;
    bool done = false;
    bool failed = false;
};

bool ok(LiteRtLmStatusCode status) {
    return status == kLiteRtLmStatusOk;
}

void on_chunk(void * data, const LiteRtLmStreamChunk * chunk) {
    auto * stream = static_cast<Stream *>(data);
    const char * text = nullptr;
    const char * error = nullptr;
    bool final = false;
    litert_lm_stream_chunk_get_text(chunk, &text);
    litert_lm_stream_chunk_get_error(chunk, &error);
    litert_lm_stream_chunk_is_final(chunk, &final);

    std::lock_guard<std::mutex> lock(stream->mutex);
    if (text != nullptr) {
        stream->text += text;
    }
    stream->failed = stream->failed || error != nullptr;
    stream->done = stream->done || final || error != nullptr;
    // Under the lock, because the stream is gone as soon as its owner knows that it is done.
    stream->changed.notify_all();
}

LiteRtLmEngine * create_engine(const char * model, const char * cache, int tokens, int threads) {
    LiteRtLmEngineSettings * settings = nullptr;
    LiteRtLmSpeculativeDecodingConfig * speculation = nullptr;
    LiteRtLmEngine * engine = nullptr;
    // On a Pixel 6 Pro, the graphics chip was no faster and took half a minute to set up.
    const bool ready = ok(litert_lm_engine_settings_create(model, "cpu", nullptr, nullptr, &settings)) &&
        ok(litert_lm_engine_settings_set_max_num_tokens(settings, tokens)) &&
        ok(litert_lm_engine_settings_set_num_threads(settings, threads)) &&
        ok(litert_lm_engine_settings_set_cache_dir(settings, cache)) &&
        ok(litert_lm_engine_settings_set_selected_signatures(settings, kParts, std::size(kParts))) &&
        ok(litert_lm_speculative_decoding_config_create(&speculation)) &&
        ok(litert_lm_speculative_decoding_config_set_mode(speculation, kLiteRtLmSpeculativeDecodingModeOn)) &&
        ok(litert_lm_engine_settings_set_speculative_decoding_config(settings, speculation));
    if (ready && !ok(litert_lm_engine_create(settings, &engine))) {
        engine = nullptr;
    }
    litert_lm_speculative_decoding_config_delete(speculation);
    litert_lm_engine_settings_delete(settings);
    return engine;
}

LiteRtLmSession * create_session(LiteRtLmEngine * engine) {
    LiteRtLmSessionConfig * config = nullptr;
    LiteRtLmSamplerParams * sampler = nullptr;
    LiteRtLmSession * session = nullptr;
    // Always the likeliest words, so the same request gives the same text.
    const bool ready = ok(litert_lm_session_config_create(&config)) &&
        ok(litert_lm_session_config_set_apply_prompt_template(config, false)) &&
        ok(litert_lm_sampler_params_create(kLiteRtLmSamplerTypeGreedy, &sampler)) &&
        ok(litert_lm_session_config_set_sampler_params(config, sampler));
    if (ready && !ok(litert_lm_engine_create_session(engine, config, &session))) {
        session = nullptr;
    }
    litert_lm_sampler_params_delete(sampler);
    litert_lm_session_config_delete(config);
    return session;
}

bool read(LiteRtLmSession * session, JNIEnv * env, jbyteArray utf8) {
    const jsize length = env->GetArrayLength(utf8);
    std::string text(static_cast<size_t>(length), '\0');
    env->GetByteArrayRegion(utf8, 0, length, reinterpret_cast<jbyte *>(text.data()));

    LiteRtLmInputData * input = nullptr;
    if (!ok(litert_lm_input_data_create(kLiteRtLmInputDataTypeText, text.data(), text.size(), &input))) {
        return false;
    }
    const LiteRtLmInputData * inputs[] = {input};
    const bool done = ok(litert_lm_session_run_prefill(session, inputs, 1));
    litert_lm_input_data_delete(input);
    return done;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_kylian_dictation_writer_NativeModel_nativeOpen(
    JNIEnv * env,
    jobject /* thiz */,
    jstring model_path,
    jstring cache_path,
    jint tokens,
    jint threads
) {
    litert_lm_set_min_log_level(kLiteRtLmLogSeverityError);
    const char * model = env->GetStringUTFChars(model_path, nullptr);
    const char * cache = env->GetStringUTFChars(cache_path, nullptr);
    LiteRtLmEngine * engine = nullptr;
    if (model != nullptr && cache != nullptr) {
        engine = create_engine(model, cache, tokens, threads);
    }
    if (model != nullptr) {
        env->ReleaseStringUTFChars(model_path, model);
    }
    if (cache != nullptr) {
        env->ReleaseStringUTFChars(cache_path, cache);
    }
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_kylian_dictation_writer_NativeModel_nativeOpenSession(JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    return reinterpret_cast<jlong>(create_session(reinterpret_cast<LiteRtLmEngine *>(handle)));
}

extern "C" JNIEXPORT void JNICALL
Java_com_kylian_dictation_writer_NativeModel_nativeClose(JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    litert_lm_engine_delete(reinterpret_cast<LiteRtLmEngine *>(handle));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_kylian_dictation_writer_NativeWriter_nativeRead(JNIEnv * env, jobject /* thiz */, jlong handle, jbyteArray text) {
    return read(reinterpret_cast<LiteRtLmSession *>(handle), env, text);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_kylian_dictation_writer_NativeWriter_nativeMarkStart(JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    return ok(litert_lm_session_save_checkpoint(reinterpret_cast<LiteRtLmSession *>(handle), kStart));
}

// engine.h says not to use a session again once it was cancelled, because everything after a cancelled
// step is cancelled too. Going back to a checkpoint from before that step undoes this: see
// SessionAdvanced::RewindToCheckpoint() in LiteRT-LM. Check it again before updating the library.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_kylian_dictation_writer_NativeWriter_nativeBackToStart(JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    return ok(litert_lm_session_rewind_to_checkpoint(reinterpret_cast<LiteRtLmSession *>(handle), kStart));
}

// Blocks until the text is finished, or until the listener returns false. The listener is called on this
// thread, with only the bytes that are new.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_kylian_dictation_writer_NativeWriter_nativeWrite(JNIEnv * env, jobject /* thiz */, jlong handle, jobject listener) {
    auto * session = reinterpret_cast<LiteRtLmSession *>(handle);
    jclass type = env->GetObjectClass(listener);
    const jmethodID on_bytes = env->GetMethodID(type, "onBytes", "([B)Z");
    if (on_bytes == nullptr) {
        return JNI_FALSE;
    }

    Stream stream;
    if (!ok(litert_lm_session_run_decode_async(session, on_chunk, &stream))) {
        return JNI_FALSE;
    }
    bool wanted = true;
    std::unique_lock<std::mutex> lock(stream.mutex);
    while (true) {
        stream.changed.wait(lock, [&] { return stream.done || (wanted && !stream.text.empty()); });
        std::string text;
        text.swap(stream.text);
        const bool done = stream.done;
        lock.unlock();

        if (wanted && !text.empty()) {
            const auto length = static_cast<jsize>(text.size());
            jbyteArray bytes = env->NewByteArray(length);
            if (bytes != nullptr) {
                env->SetByteArrayRegion(bytes, 0, length, reinterpret_cast<const jbyte *>(text.data()));
                wanted = env->CallBooleanMethod(listener, on_bytes, bytes) == JNI_TRUE;
                env->DeleteLocalRef(bytes);
            }
            // With an exception pending, no more Java can run. It is thrown once this function returns.
            wanted = wanted && !env->ExceptionCheck();
            if (!wanted && !done) {
                litert_lm_session_cancel_process(session);
            }
        }
        lock.lock();
        // Also after a cancel, because the runtime still uses the stream until then.
        if (done) {
            return wanted && !stream.failed;
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_kylian_dictation_writer_NativeWriter_nativeClose(JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    litert_lm_session_delete(reinterpret_cast<LiteRtLmSession *>(handle));
}

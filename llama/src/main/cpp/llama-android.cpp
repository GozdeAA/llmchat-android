#include <android/log.h>
#include <jni.h>
#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>
#include <unordered_map>
#include <vector>
#include <unistd.h>
#include "llama.h"
#include "common.h"

// JNI bridge for com.bbsh.llamachat.helpers.LlamaBridge.
// Written against the llama.cpp llama_batch_ext / llama_process API.

#define TAG "llama-android.cpp"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static std::string cached_token_chars;

static bool is_valid_utf8(const char * string) {
    if (!string) {
        return true;
    }

    const unsigned char * bytes = (const unsigned char *)string;
    int num;

    while (*bytes != 0x00) {
        if ((*bytes & 0x80) == 0x00) {
            // U+0000 to U+007F
            num = 1;
        } else if ((*bytes & 0xE0) == 0xC0) {
            // U+0080 to U+07FF
            num = 2;
        } else if ((*bytes & 0xF0) == 0xE0) {
            // U+0800 to U+FFFF
            num = 3;
        } else if ((*bytes & 0xF8) == 0xF0) {
            // U+10000 to U+10FFFF
            num = 4;
        } else {
            return false;
        }

        bytes += 1;
        for (int i = 1; i < num; ++i) {
            if ((*bytes & 0xC0) != 0x80) {
                return false;
            }
            bytes += 1;
        }
    }

    return true;
}

// `text` is already formatted; never pass it as a format string.
static void log_callback(ggml_log_level level, const char * text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR)     __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", text);
    else if (level == GGML_LOG_LEVEL_INFO) __android_log_print(ANDROID_LOG_INFO, TAG, "%s", text);
    else if (level == GGML_LOG_LEVEL_WARN) __android_log_print(ANDROID_LOG_WARN, TAG, "%s", text);
    else __android_log_print(ANDROID_LOG_DEFAULT, TAG, "%s", text);
}

// Adds one token for sequence 0 at position `pos`. Returns its batch index, or < 0 if the batch is full.
static int32_t batch_add(llama_batch_ext * batch, llama_token token, llama_pos pos, bool output) {
    const int32_t idx = llama_batch_ext_add_token(batch, 0, token);
    if (idx < 0) {
        return idx;
    }
    llama_batch_ext_set_pos(batch, idx, &pos);
    if (output) {
        llama_batch_ext_set_output_logits(batch, idx, true);
    }
    return idx;
}

// llama_model_load_from_file_ptr does not take ownership of the FILE*: keep it open
// for the model's lifetime and close it in free_model.
static std::unordered_map<llama_model *, FILE *> model_files;

// Loads a model from an open file descriptor (e.g. from ContentResolver.openFileDescriptor),
// so a picked document is used in place, without copying it. The fd is dup'ed: the caller
// may close its own descriptor once this returns. Weights are still mmap'ed from the fd.
extern "C"
JNIEXPORT jlong JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_load_1model_1fd(JNIEnv *env, jobject, jint fd) {
    const int own_fd = dup(fd);
    if (own_fd < 0) {
        LOGe("load_model_fd(): dup(%d) failed: %s", fd, strerror(errno));
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "dup() failed");
        return 0;
    }
    FILE * file = fdopen(own_fd, "rb");
    if (!file) {
        LOGe("load_model_fd(): fdopen failed: %s", strerror(errno));
        close(own_fd);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "fdopen() failed");
        return 0;
    }

    LOGi("Loading model from fd %d", fd);
    llama_model_params model_params = llama_model_default_params();
    auto model = llama_model_load_from_file_ptr(file, model_params);

    if (!model) {
        fclose(file);
        LOGe("load_model_fd() failed");
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "load_model() failed");
        return 0;
    }

    model_files[model] = file;
    return reinterpret_cast<jlong>(model);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_free_1model(JNIEnv *, jobject, jlong jmodel) {
    auto model = reinterpret_cast<llama_model *>(jmodel);
    llama_model_free(model);
    auto it = model_files.find(model);
    if (it != model_files.end()) {
        fclose(it->second);
        model_files.erase(it);
    }
}

extern "C"
JNIEXPORT jlong JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_new_1context(JNIEnv *env, jobject, jlong jmodel) {
    auto model = reinterpret_cast<llama_model *>(jmodel);

    if (!model) {
        LOGe("new_context(): model cannot be null");
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Model cannot be null");
        return 0;
    }

    int n_threads = std::max(1, std::min(8, (int) sysconf(_SC_NPROCESSORS_ONLN) - 2));
    LOGi("Using %d threads", n_threads);

    llama_context_params ctx_params = llama_context_default_params();

    ctx_params.n_ctx           = 2048;
    ctx_params.n_batch         = 512;
    ctx_params.n_threads       = n_threads;
    ctx_params.n_threads_batch = n_threads;

    llama_context * context = llama_init_from_model(model, ctx_params);

    if (!context) {
        LOGe("llama_init_from_model() returned null");
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),
                      "llama_init_from_model() returned null");
        return 0;
    }

    return reinterpret_cast<jlong>(context);
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_n_1ctx(JNIEnv *, jobject, jlong context) {
    return (jint) llama_n_ctx(reinterpret_cast<llama_context *>(context));
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_free_1context(JNIEnv *, jobject, jlong context) {
    llama_free(reinterpret_cast<llama_context *>(context));
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_backend_1free(JNIEnv *, jobject) {
    llama_backend_free();
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_log_1to_1android(JNIEnv *, jobject) {
    llama_log_set(log_callback, NULL);
}

// The batch capacity is the context's n_batch.
extern "C"
JNIEXPORT jlong JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_new_1batch(JNIEnv *env, jobject, jlong context_pointer) {
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    if (!context) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Context cannot be null");
        return 0;
    }
    return reinterpret_cast<jlong>(llama_batch_ext_init(context));
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_free_1batch(JNIEnv *, jobject, jlong batch_pointer) {
    llama_batch_ext_free(reinterpret_cast<llama_batch_ext *>(batch_pointer));
}

extern "C"
JNIEXPORT jlong JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_new_1sampler(JNIEnv *, jobject) {
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    return reinterpret_cast<jlong>(smpl);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_free_1sampler(JNIEnv *, jobject, jlong sampler_pointer) {
    llama_sampler_free(reinterpret_cast<llama_sampler *>(sampler_pointer));
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_backend_1init(JNIEnv *, jobject) {
    llama_backend_init();
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_system_1info(JNIEnv *env, jobject) {
    return env->NewStringUTF(llama_print_system_info());
}

// Formats a system + user message with the model's own chat template (from the GGUF),
// falling back to ChatML. Ends with the assistant turn prefix so the model answers next.
extern "C"
JNIEXPORT jstring JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_format_1chat(
        JNIEnv *env,
        jobject,
        jlong model_pointer,
        jstring jsystem,
        jstring juser
    ) {
    const auto model = reinterpret_cast<llama_model *>(model_pointer);

    const char * system_c = env->GetStringUTFChars(jsystem, 0);
    const char * user_c   = env->GetStringUTFChars(juser, 0);
    const std::string system_msg = system_c;
    const std::string user_msg   = user_c;
    env->ReleaseStringUTFChars(jsystem, system_c);
    env->ReleaseStringUTFChars(juser, user_c);

    std::vector<llama_chat_message> messages;
    if (!system_msg.empty()) {
        messages.push_back({ "system", system_msg.c_str() });
    }
    messages.push_back({ "user", user_msg.c_str() });

    const char * tmpl = llama_model_chat_template(model, nullptr);
    if (!tmpl) {
        LOGi("format_chat(): model has no chat template, using chatml");
        tmpl = "chatml";
    }

    std::vector<char> buf((system_msg.size() + user_msg.size()) * 2 + 256);
    int32_t n = llama_chat_apply_template(tmpl, messages.data(), messages.size(), true, buf.data(), (int32_t) buf.size());
    if (n > (int32_t) buf.size()) {
        buf.resize(n);
        n = llama_chat_apply_template(tmpl, messages.data(), messages.size(), true, buf.data(), (int32_t) buf.size());
    }
    if (n < 0) {
        // Template not supported by llama_chat_apply_template: retry with chatml.
        LOGe("format_chat(): unsupported chat template, using chatml");
        tmpl = "chatml";
        n = llama_chat_apply_template(tmpl, messages.data(), messages.size(), true, buf.data(), (int32_t) buf.size());
        if (n > (int32_t) buf.size()) {
            buf.resize(n);
            n = llama_chat_apply_template(tmpl, messages.data(), messages.size(), true, buf.data(), (int32_t) buf.size());
        }
        if (n < 0) {
            return nullptr;
        }
    }

    return env->NewStringUTF(std::string(buf.data(), n).c_str());
}

// Decodes the prompt (in chunks of n_batch) and returns its token count, or -1 on error.
extern "C"
JNIEXPORT jint JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_completion_1init(
        JNIEnv *env,
        jobject,
        jlong context_pointer,
        jlong batch_pointer,
        jstring jtext,
        jboolean format_chat,
        jint n_len
    ) {

    cached_token_chars.clear();

    const auto text = env->GetStringUTFChars(jtext, 0);
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    const auto batch = reinterpret_cast<llama_batch_ext *>(batch_pointer);

    bool parse_special = (format_chat == JNI_TRUE);
    const auto tokens_list = common_tokenize(context, text, true, parse_special);
    env->ReleaseStringUTFChars(jtext, text);

    const int n_tokens = (int) tokens_list.size();
    const int n_ctx    = (int) llama_n_ctx(context);
    const int n_batch  = (int) llama_n_batch(context);

    LOGi("n_len = %d, n_ctx = %d, n_prompt = %d", n_len, n_ctx, n_tokens);

    if (n_tokens == 0) {
        LOGe("completion_init(): empty prompt");
        return -1;
    }
    if (n_tokens + n_len > n_ctx) {
        LOGe("error: prompt + n_len (%d) > n_ctx (%d), the KV cache is not big enough", n_tokens + n_len, n_ctx);
        return -1;
    }

    for (int start = 0; start < n_tokens; start += n_batch) {
        const int end = std::min(start + n_batch, n_tokens);

        llama_batch_ext_clear(batch);
        for (int i = start; i < end; i++) {
            // logits only for the last token of the prompt
            if (batch_add(batch, tokens_list[i], i, i == n_tokens - 1) < 0) {
                LOGe("completion_init(): batch is full");
                return -1;
            }
        }

        if (llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGe("llama_process() failed for prompt tokens [%d, %d)", start, end);
            return -1;
        }
    }

    return n_tokens;
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_completion_1loop(
        JNIEnv * env,
        jobject,
        jlong context_pointer,
        jlong batch_pointer,
        jlong sampler_pointer,
        jint n_len,
        jobject intvar_ncur
) {
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    const auto batch   = reinterpret_cast<llama_batch_ext *>(batch_pointer);
    const auto sampler = reinterpret_cast<llama_sampler *>(sampler_pointer);
    const auto model = llama_get_model(context);
    const auto vocab = llama_model_get_vocab(model);

    // Look up per call: a cached jclass would be an invalid local ref on later calls.
    jclass int_var_class = env->GetObjectClass(intvar_ncur);
    jmethodID int_var_value = env->GetMethodID(int_var_class, "getValue", "()I");
    jmethodID int_var_inc   = env->GetMethodID(int_var_class, "inc", "()V");
    env->DeleteLocalRef(int_var_class);

    // sample the most likely token
    const auto new_token_id = llama_sampler_sample(sampler, context, -1);

    const auto n_cur = env->CallIntMethod(intvar_ncur, int_var_value);
    if (llama_vocab_is_eog(vocab, new_token_id) || n_cur == n_len) {
        return nullptr;
    }

    auto new_token_chars = common_token_to_piece(context, new_token_id);
    cached_token_chars += new_token_chars;

    jstring new_token = nullptr;
    if (is_valid_utf8(cached_token_chars.c_str())) {
        new_token = env->NewStringUTF(cached_token_chars.c_str());
        cached_token_chars.clear();
    } else {
        new_token = env->NewStringUTF("");
    }

    llama_batch_ext_clear(batch);
    batch_add(batch, new_token_id, n_cur, true);

    env->CallVoidMethod(intvar_ncur, int_var_inc);

    if (llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
        LOGe("llama_process() failed");
        return nullptr;
    }

    return new_token;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_kv_1cache_1clear(JNIEnv *, jobject, jlong context) {
    llama_memory_clear(llama_get_memory(reinterpret_cast<llama_context *>(context)), true);
}

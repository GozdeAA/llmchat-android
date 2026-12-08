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

// What each context's KV cache holds (sequence 0, positions 0..n-1). A new prompt that
// starts with the same tokens (the earlier turns of the chat) reuses them instead of
// decoding the whole conversation again.
struct context_state {
    std::vector<llama_token> tokens;
    // Prompt tokens the last completion_init took from the cache.
    int n_reused = 0;
};
static std::unordered_map<llama_context *, context_state> context_states;

// Forgets the cache contents, e.g. after a failed decode left them unknown.
static void reset_context_state(llama_context * context) {
    llama_memory_clear(llama_get_memory(context), true);
    context_states[context] = context_state{};
}

// Tokenizes a chat-formatted prompt: special tokens like <|eot_id|> are parsed, and BOS is
// added as the model asks. A template that writes BOS itself would then give two: keep one.
static std::vector<llama_token> tokenize_prompt(llama_context * context, const std::string & text) {
    auto tokens = common_tokenize(context, text, true, true);
    const llama_token bos = llama_vocab_bos(llama_model_get_vocab(llama_get_model(context)));
    if (tokens.size() >= 2 && tokens[0] == bos && tokens[1] == bos) {
        tokens.erase(tokens.begin());
    }
    return tokens;
}

// A run of cached tokens to move back over a removed gap: the prompt continues at
// prompt[from] with cache[from + offset ..], for `length` tokens. length 0: no match.
struct shifted_match {
    int offset = 0;
    int length = 0;
};

// Shorter runs could match by chance (e.g. a template header) and save little.
static constexpr int MIN_SHIFT_TOKENS = 16;

// Finds where the prompt, after its first `from` tokens (which equal the cache's), picks up
// again further on in the cache. Takes the longest such run.
static shifted_match find_shifted_match(
        const std::vector<llama_token> & cache, const std::vector<llama_token> & prompt, int from) {
    shifted_match best;
    if (from >= (int) prompt.size()) {
        return best;
    }
    for (int start = from + 1; start < (int) cache.size(); start++) {
        int len = 0;
        while (start + len < (int) cache.size() && from + len < (int) prompt.size()
               && cache[start + len] == prompt[from + len]) {
            len++;
        }
        if (len > best.length) {
            best.offset = start - from;
            best.length = len;
        }
    }
    if (best.length < MIN_SHIFT_TOKENS) {
        best = shifted_match{};
    }
    return best;
}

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
Java_com_bbsh_llamachat_helpers_LlamaBridge_new_1context(JNIEnv *env, jobject, jlong jmodel, jint n_ctx) {
    auto model = reinterpret_cast<llama_model *>(jmodel);

    if (!model) {
        LOGe("new_context(): model cannot be null");
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Model cannot be null");
        return 0;
    }

    int n_threads = std::max(1, std::min(8, (int) sysconf(_SC_NPROCESSORS_ONLN) - 2));
    LOGi("Using %d threads", n_threads);

    llama_context_params ctx_params = llama_context_default_params();

    // No point in a window larger than the model was trained for.
    const int n_ctx_train = llama_model_n_ctx_train(model);
    ctx_params.n_ctx           = n_ctx_train > 0 ? std::min((int) n_ctx, n_ctx_train) : n_ctx;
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
    const auto ctx = reinterpret_cast<llama_context *>(context);
    context_states.erase(ctx);
    llama_free(ctx);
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
Java_com_bbsh_llamachat_helpers_LlamaBridge_new_1sampler(
        JNIEnv *,
        jobject,
        jlong model_pointer,
        jfloat temperature,
        jint top_k,
        jfloat top_p,
        jfloat repeat_penalty,
        jint repeat_last_n
    ) {
    const auto model = reinterpret_cast<llama_model *>(model_pointer);
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * smpl = llama_sampler_chain_init(sparams);

    if (temperature <= 0.0f) {
        // Deterministic: always the most likely token.
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
        return reinterpret_cast<jlong>(smpl);
    }

    // Each step narrows or reshapes the candidates; dist then draws one at random.
    // top_k first: the penalty sampler is slow on the full vocabulary (128k for Llama 3).
    const int n_vocab = llama_vocab_n_tokens(llama_model_get_vocab(model));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(n_vocab, repeat_last_n, repeat_penalty, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    return reinterpret_cast<jlong>(smpl);
}

// Forgets the tokens the repetition penalty remembers; call before each reply.
extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_reset_1sampler(JNIEnv *, jobject, jlong sampler_pointer) {
    llama_sampler_reset(reinterpret_cast<llama_sampler *>(sampler_pointer));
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

static std::string to_std_string(JNIEnv * env, jstring jstr) {
    const char * chars = env->GetStringUTFChars(jstr, 0);
    std::string str = chars;
    env->ReleaseStringUTFChars(jstr, chars);
    return str;
}

// Formats a conversation with the model's own chat template (from the GGUF), falling back
// to ChatML: the system message, then roles[i]/contents[i] ("user" or "assistant") in order.
// Ends with the assistant turn prefix so the model answers next.
extern "C"
JNIEXPORT jstring JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_format_1chat(
        JNIEnv *env,
        jobject,
        jlong model_pointer,
        jstring jsystem,
        jobjectArray jroles,
        jobjectArray jcontents
    ) {
    const auto model = reinterpret_cast<llama_model *>(model_pointer);

    const std::string system_msg = to_std_string(env, jsystem);
    const jsize n_turns = env->GetArrayLength(jcontents);
    std::vector<std::string> roles, contents;
    size_t total_chars = system_msg.size();
    for (jsize i = 0; i < n_turns; i++) {
        auto jrole    = (jstring) env->GetObjectArrayElement(jroles, i);
        auto jcontent = (jstring) env->GetObjectArrayElement(jcontents, i);
        roles.push_back(to_std_string(env, jrole));
        contents.push_back(to_std_string(env, jcontent));
        env->DeleteLocalRef(jrole);
        env->DeleteLocalRef(jcontent);
        total_chars += contents.back().size();
    }

    // Points into roles/contents: they must outlive `messages`.
    std::vector<llama_chat_message> messages;
    if (!system_msg.empty()) {
        messages.push_back({ "system", system_msg.c_str() });
    }
    for (jsize i = 0; i < n_turns; i++) {
        messages.push_back({ roles[i].c_str(), contents[i].c_str() });
    }

    const char * tmpl = llama_model_chat_template(model, nullptr);
    if (!tmpl) {
        LOGi("format_chat(): model has no chat template, using chatml");
        tmpl = "chatml";
    }

    std::vector<char> buf(total_chars * 2 + 256 * (n_turns + 1));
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

// Token count of a chat-formatted prompt, as completion_init would see it.
extern "C"
JNIEXPORT jint JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_count_1tokens(JNIEnv *env, jobject, jlong context_pointer, jstring jtext) {
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    return (jint) tokenize_prompt(context, to_std_string(env, jtext)).size();
}

// Prompt tokens the last completion_init reused from the KV cache.
extern "C"
JNIEXPORT jint JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_n_1reused(JNIEnv *, jobject, jlong context_pointer) {
    return (jint) context_states[reinterpret_cast<llama_context *>(context_pointer)].n_reused;
}

// Puts a chat-formatted prompt in the KV cache and returns its token count, or -1 on error.
// The part that matches the cache (the chat so far) is kept; only the rest is decoded,
// in chunks of n_batch. n_len tokens must still fit after the prompt.
extern "C"
JNIEXPORT jint JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_completion_1init(
        JNIEnv *env,
        jobject,
        jlong context_pointer,
        jlong batch_pointer,
        jstring jtext,
        jint n_len
    ) {

    cached_token_chars.clear();

    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    const auto batch = reinterpret_cast<llama_batch_ext *>(batch_pointer);
    const auto tokens_list = tokenize_prompt(context, to_std_string(env, jtext));

    const int n_tokens = (int) tokens_list.size();
    const int n_ctx    = (int) llama_n_ctx(context);
    const int n_batch  = (int) llama_n_batch(context);

    if (n_tokens == 0) {
        LOGe("completion_init(): empty prompt");
        return -1;
    }
    if (n_tokens + n_len > n_ctx) {
        LOGe("error: prompt + n_len (%d) > n_ctx (%d), the KV cache is not big enough", n_tokens + n_len, n_ctx);
        return -1;
    }

    // Longest common prefix of the cache and the new prompt.
    auto & state = context_states[context];
    int n_common = 0;
    while (n_common < (int) state.tokens.size() && n_common < n_tokens
           && state.tokens[n_common] == tokens_list[n_common]) {
        n_common++;
    }
    const auto mem = llama_get_memory(context);

    // When old messages were trimmed, the prompt goes on with tokens that are still in the
    // cache, only further back: [common][dropped][kept...] in the cache versus [common][kept...]
    // in the prompt. Cut the dropped part out and shift the kept part back, instead of
    // decoding it again. (Its keys and values were computed while the dropped messages were
    // still there; llama.cpp's context shift accepts the same approximation.)
    const auto shift = find_shifted_match(state.tokens, tokens_list, n_common);
    int n_shifted = 0;
    if (shift.length > 0 && llama_memory_can_shift(mem)) {
        const int p_kept = n_common + shift.offset;   // where the kept part starts in the cache
        const int p_end  = p_kept + shift.length;
        if (llama_memory_seq_rm(mem, 0, p_end, -1) && llama_memory_seq_rm(mem, 0, n_common, p_kept)) {
            llama_memory_seq_add(mem, 0, p_kept, p_end, -shift.offset);
            state.tokens.erase(state.tokens.begin() + p_end, state.tokens.end());
            state.tokens.erase(state.tokens.begin() + n_common, state.tokens.begin() + p_kept);
            LOGi("completion_init(): dropped %d cached tokens, shifted %d back", shift.offset, shift.length);
            n_shifted = shift.length;
            n_common += shift.length;
        } else {
            LOGi("completion_init(): cache cannot be cut, decoding the whole prompt");
            reset_context_state(context);
            n_common = 0;
        }
    }

    // The last prompt token is always decoded again: its logits pick the first reply token.
    n_common = std::min(n_common, n_tokens - 1);

    // Drop whatever follows the common part (e.g. older turns that were trimmed away).
    if (!llama_memory_seq_rm(mem, 0, n_common, -1)) {
        LOGi("completion_init(): cache cannot be cut, decoding the whole prompt");
        reset_context_state(context);
        n_common = 0;
    }
    state.tokens.resize(n_common);
    state.n_reused = n_common;

    LOGi("n_len = %d, n_ctx = %d, n_prompt = %d, reused = %d (shifted %d)",
         n_len, n_ctx, n_tokens, n_common, n_shifted);

    for (int start = n_common; start < n_tokens; start += n_batch) {
        const int end = std::min(start + n_batch, n_tokens);

        llama_batch_ext_clear(batch);
        for (int i = start; i < end; i++) {
            // logits only for the last token of the prompt
            if (batch_add(batch, tokens_list[i], i, i == n_tokens - 1) < 0) {
                LOGe("completion_init(): batch is full");
                reset_context_state(context);
                return -1;
            }
        }

        if (llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGe("llama_process() failed for prompt tokens [%d, %d)", start, end);
            reset_context_state(context);
            return -1;
        }
        state.tokens.insert(state.tokens.end(), tokens_list.begin() + start, tokens_list.begin() + end);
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
        reset_context_state(context);
        return nullptr;
    }
    // Now in the cache: the next turn's prompt reuses the reply instead of decoding it again.
    context_states[context].tokens.push_back(new_token_id);

    return new_token;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_bbsh_llamachat_helpers_LlamaBridge_kv_1cache_1clear(JNIEnv *, jobject, jlong context) {
    reset_context_state(reinterpret_cast<llama_context *>(context));
}

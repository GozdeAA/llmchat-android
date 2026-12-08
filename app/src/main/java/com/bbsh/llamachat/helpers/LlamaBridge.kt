package com.bbsh.llamachat.helpers

object LlamaBridge {
    init {
        System.loadLibrary("llama-android")
    }

    external fun log_to_android()
    // CPU features llama.cpp was built with (NEON, DOTPROD, FP16_VA, ...).
    external fun system_info(): String
    // Model + Context
    external fun backend_init()
    // Loads from an open file descriptor (dup'ed natively; the caller may close its own).
    external fun load_model_fd(fd: Int): Long
    // nCtx is capped at the model's training context.
    external fun new_context(modelPtr: Long, nCtx: Int): Long
    // Context window size in tokens (prompt + generated must fit in it).
    external fun n_ctx(ctxPtr: Long): Int
    external fun free_model(modelPtr: Long)
    external fun free_context(ctxPtr: Long)
    external fun backend_free()

    // Chat Runtime
    // Batch capacity is the context's n_batch.
    external fun new_batch(ctxPtr: Long): Long
    external fun free_batch(batchPtr: Long)

    // temperature <= 0 means greedy (always the most likely token).
    external fun new_sampler(
        modelPtr: Long, temperature: Float, topK: Int, topP: Float, repeatPenalty: Float, repeatLastN: Int,
    ): Long
    // Call before each reply: the repetition penalty forgets the previous reply's tokens.
    external fun reset_sampler(samplerPtr: Long)
    external fun free_sampler(samplerPtr: Long)

    // Completion
    // Applies the model's chat template (ChatML fallback) to the system message and the
    // turns roles[i] ("user"/"assistant") + contents[i]; null if formatting failed.
    external fun format_chat(modelPtr: Long, system: String, roles: Array<String>, contents: Array<String>): String?
    // Token count of a formatted prompt, as completion_init sees it.
    external fun count_tokens(ctxPtr: Long, prompt: String): Int

    // Decodes the prompt into the KV cache, reusing the part already there (the chat so far).
    // Returns the prompt token count, or -1 on error.
    external fun completion_init(ctxPtr: Long, batchPtr: Long, prompt: String, maxTokens: Int): Int
    // Prompt tokens the last completion_init took from the KV cache instead of decoding them.
    external fun n_reused(ctxPtr: Long): Int
    external fun completion_loop(ctxPtr: Long, batchPtr: Long, samplerPtr: Long, maxTokens: Int, intVar: Any): String?

    external fun kv_cache_clear(ctxPtr: Long)

}

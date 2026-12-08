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
    external fun new_context(modelPtr: Long): Long
    // Context window size in tokens (prompt + generated must fit in it).
    external fun n_ctx(ctxPtr: Long): Int
    external fun free_model(modelPtr: Long)
    external fun free_context(ctxPtr: Long)
    external fun backend_free()

    // Chat Runtime
    // Batch capacity is the context's n_batch.
    external fun new_batch(ctxPtr: Long): Long
    external fun free_batch(batchPtr: Long)

    external fun new_sampler(): Long
    external fun free_sampler(samplerPtr: Long)

    // Completion
    // Applies the model's chat template (ChatML fallback); null if formatting failed.
    external fun format_chat(modelPtr: Long, system: String, user: String): String?

    // Returns the prompt token count, or -1 on error.
    external fun completion_init(ctxPtr: Long, batchPtr: Long, prompt: String, formatChat: Boolean, maxTokens: Int): Int
    external fun completion_loop(ctxPtr: Long, batchPtr: Long, samplerPtr: Long, maxTokens: Int, intVar: Any): String?

    external fun kv_cache_clear(ctxPtr: Long)

}

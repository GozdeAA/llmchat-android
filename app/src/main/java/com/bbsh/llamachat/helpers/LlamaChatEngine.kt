package com.bbsh.llamachat.helpers

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors

/** Token usage of the reply being generated (or the last one). */
data class GenerationStats(
    /** The whole conversation as given to the model: system prompt, earlier turns, new message. */
    val promptTokens: Int,
    /** Part of [promptTokens] already in the KV cache from earlier turns, so not decoded again. */
    val reusedTokens: Int,
    val generatedTokens: Int,
    val contextSize: Int,
    /** Generation speed so far; 0 until the first token. */
    val tokensPerSecond: Double,
) {
    /** Prompt tokens decoded for this reply. */
    val newPromptTokens: Int get() = promptTokens - reusedTokens

    /** Context in use: prompt plus the reply so far. */
    val totalTokens: Int get() = promptTokens + generatedTokens

    /** Tokens the model actually processed for this reply. */
    val processedTokens: Int get() = newPromptTokens + generatedTokens
}

data class Reply(
    val text: String,
    /** Stopped at [LlamaChatEngine.MAX_TOKENS] instead of ending by itself. */
    val truncated: Boolean,
    /** Oldest messages (user and assistant) forgotten so this turn fits the context. */
    val droppedMessages: Int,
)

/** The new message alone, with the system prompt, does not fit the context window. */
class PromptTooLongException(val tokens: Int, val limit: Int) :
    Exception("Message too long: $tokens tokens, limit $limit")

/**
 * All native calls run on one dedicated thread, in order. The llama context is not
 * thread-safe, and this also guarantees [close] frees native memory only after any
 * running load or generation has finished.
 *
 * The engine keeps the conversation: each reply sees the earlier turns. They stay in the
 * KV cache between turns, so only the new message is decoded. When the chat no longer
 * fits the context window, the oldest exchanges are dropped.
 */
class LlamaChatEngine {

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "llama-engine") }
    private val dispatcher = executor.asCoroutineDispatcher()

    // Set from the main thread by close(); checked between tokens.
    @Volatile private var closed = false

    private var backendInitialized = false
    private var modelPtr: Long = 0
    private var ctxPtr: Long = 0
    private var batchPtr: Long = 0
    private var samplerPtr: Long = 0
    private var contextSize = 0
    private var intCounter = object {
        var i = 0
        fun getValue(): Int = i
        fun inc() { i++ }
    }

    private enum class Role(val template: String) { USER("user"), ASSISTANT("assistant") }
    private data class Turn(val role: Role, val text: String)

    // Engine thread only. Alternates user/assistant; ends with a user turn while replying.
    private val history = mutableListOf<Turn>()

    /**
     * Loads a model from an open file descriptor, replacing (and freeing) any previously
     * loaded one. Native code keeps its own duplicate of [fd]; the caller may close it after.
     */
    suspend fun init(fd: Int) = withContext(dispatcher) {
        if (!backendInitialized) {
            LlamaBridge.log_to_android()   // route llama.cpp logs to Logcat
            LlamaBridge.backend_init()
            backendInitialized = true
            Log.i(TAG, "System info: ${LlamaBridge.system_info()}")
        }
        releaseNative()

        val t0 = SystemClock.elapsedRealtime()
        modelPtr = LlamaBridge.load_model_fd(fd)
        val t1 = SystemClock.elapsedRealtime()
        ctxPtr = LlamaBridge.new_context(modelPtr, CONTEXT_SIZE)
        contextSize = LlamaBridge.n_ctx(ctxPtr)
        batchPtr = LlamaBridge.new_batch(ctxPtr)
        samplerPtr = LlamaBridge.new_sampler(
            modelPtr, TEMPERATURE, TOP_K, TOP_P, REPEAT_PENALTY, REPEAT_LAST_N,
        )
        val t2 = SystemClock.elapsedRealtime()
        Log.i(TAG, "Model loaded in ${t1 - t0} ms, context ($contextSize tokens) created in ${t2 - t1} ms")
    }

    /** Forgets the conversation; the model stays loaded. */
    suspend fun clearConversation() = withContext(dispatcher) {
        history.clear()
        if (ctxPtr != 0L) LlamaBridge.kv_cache_clear(ctxPtr)
    }

    /**
     * Sends [message] as the next user turn and returns the model's reply.
     *
     * [onProgress] runs on the engine thread: once the prompt is decoded, then after every
     * generated token. Keep it cheap; it delays the next token.
     *
     * @throws PromptTooLongException if [message] alone does not fit; the conversation is unchanged.
     */
    suspend fun sendMessage(
        message: String,
        onProgress: (GenerationStats) -> Unit = {},
    ): Reply = withContext(dispatcher) {
        history += Turn(Role.USER, message)
        try {
            generateReply(onProgress).also { history += Turn(Role.ASSISTANT, it.text) }
        } catch (e: Throwable) {
            // Keep the history alternating; the next message starts from the last reply.
            history.removeAt(history.lastIndex)
            throw e
        }
    }

    // Engine thread only.
    private fun generateReply(onProgress: (GenerationStats) -> Unit): Reply {
        val fitted = fitToContext()
        if (fitted.dropped > 0) {
            history.subList(0, fitted.dropped).clear()
            Log.i(TAG, "Dropped ${fitted.dropped} old messages to fit the context")
        }

        LlamaBridge.reset_sampler(samplerPtr)
        val tStart = SystemClock.elapsedRealtime()
        val promptTokens = LlamaBridge.completion_init(ctxPtr, batchPtr, fitted.prompt, MAX_TOKENS)
        check(promptTokens >= 0) { "Could not process the prompt" }
        val reusedTokens = LlamaBridge.n_reused(ctxPtr)
        val tPrompt = SystemClock.elapsedRealtime()
        intCounter.i = promptTokens
        // completion_loop stops when n_cur reaches this absolute position.
        val endPos = promptTokens + MAX_TOKENS

        fun generated() = intCounter.i - promptTokens
        fun reportProgress() {
            // Counted by position, so tokens held back as partial UTF-8 are included.
            val ms = SystemClock.elapsedRealtime() - tPrompt
            val speed = if (ms > 0) generated() * 1000.0 / ms else 0.0
            onProgress(GenerationStats(promptTokens, reusedTokens, generated(), contextSize, speed))
        }
        reportProgress()

        val sb = StringBuilder()
        var tFirstToken = 0L
        for (i in 0 until MAX_TOKENS) {
            if (closed) break
            val token = LlamaBridge.completion_loop(ctxPtr, batchPtr, samplerPtr, endPos, intCounter)
                ?: break
            if (tFirstToken == 0L) tFirstToken = SystemClock.elapsedRealtime()
            sb.append(token)
            reportProgress()
        }
        val tEnd = SystemClock.elapsedRealtime()

        logStats(promptTokens, reusedTokens, tStart, tPrompt, tFirstToken, tEnd, generated())
        return Reply(sb.toString().trim(), truncated = generated() >= MAX_TOKENS, droppedMessages = fitted.dropped)
    }

    private class FittedPrompt(val prompt: String, val dropped: Int)

    /**
     * Formats [history] so that it and a reply of [MAX_TOKENS] fit the context window,
     * leaving out the oldest exchanges if needed. Does not change [history].
     */
    private fun fitToContext(): FittedPrompt {
        val budget = contextSize - MAX_TOKENS
        var prompt = format(history)
        var tokens = LlamaBridge.count_tokens(ctxPtr, prompt)
        if (tokens <= budget) return FittedPrompt(prompt, 0)

        // The kept messages are still in the KV cache: native code shifts them back over the
        // dropped ones instead of decoding them again. Aim for a quarter of the budget free,
        // so the next turns fit without dropping again every time.
        val target = budget * 3 / 4
        // The smallest drop that fits the budget: the fallback when reaching the target
        // would mean dropping every earlier exchange. A follow-up question usually refers to
        // the last reply, so keeping it matters more than the free room.
        var smallestFit: FittedPrompt? = null
        var dropped = 0
        while (history.size - dropped > 1) {
            dropped += 2   // a user message and its reply
            prompt = format(history.subList(dropped, history.size))
            tokens = LlamaBridge.count_tokens(ctxPtr, prompt)
            if (tokens <= budget && smallestFit == null) smallestFit = FittedPrompt(prompt, dropped)
            if (tokens <= target) {
                val keepsAnExchange = history.size - dropped > 1
                return if (keepsAnExchange) FittedPrompt(prompt, dropped) else smallestFit ?: FittedPrompt(prompt, dropped)
            }
        }
        return smallestFit ?: throw PromptTooLongException(tokens, budget)
    }

    private fun format(turns: List<Turn>): String =
        LlamaBridge.format_chat(
            modelPtr,
            SYSTEM_PROMPT,
            Array(turns.size) { turns[it].role.template },
            Array(turns.size) { turns[it].text },
        ) ?: throw IllegalStateException("Chat template failed")

    private fun logStats(
        promptTokens: Int, reusedTokens: Int, tStart: Long, tPrompt: Long, tFirstToken: Long, tEnd: Long, genTokens: Int,
    ) {
        val promptMs = tPrompt - tStart
        val genMs = tEnd - tPrompt
        val decoded = promptTokens - reusedTokens
        Log.i(
            TAG,
            "Prompt: $promptTokens tok ($reusedTokens from cache), $decoded decoded in $promptMs ms " +
                "(${rate(decoded, promptMs)} tok/s) | " +
                "Generation: $genTokens tok in $genMs ms (${rate(genTokens, genMs)} tok/s) | " +
                "First token after ${if (tFirstToken > 0) tFirstToken - tStart else -1} ms | " +
                "Total ${tEnd - tStart} ms"
        )
    }

    private fun rate(tokens: Int, ms: Long): String =
        if (ms <= 0) "-" else String.format(Locale.US, "%.1f", tokens * 1000.0 / ms)

    /**
     * Safe to call from the main thread: returns immediately. A running generation stops
     * at the next token, then native memory is freed on the engine thread.
     */
    fun close() {
        if (closed) return
        closed = true
        executor.execute {
            releaseNative()
            if (backendInitialized) LlamaBridge.backend_free()
        }
        executor.shutdown()
    }

    // Engine thread only.
    private fun releaseNative() {
        if (samplerPtr != 0L) LlamaBridge.free_sampler(samplerPtr)
        if (batchPtr != 0L) LlamaBridge.free_batch(batchPtr)
        if (ctxPtr != 0L) LlamaBridge.free_context(ctxPtr)
        if (modelPtr != 0L) LlamaBridge.free_model(modelPtr)
        samplerPtr = 0; batchPtr = 0; ctxPtr = 0; modelPtr = 0
        contextSize = 0
        history.clear()
    }

    companion object {
        private const val TAG = "LlamaChatEngine"

        // Context window in tokens: the conversation plus the reply must fit in it. The KV
        // cache grows with it (Llama 3.2 1B: 32 KiB per token, so 128 MiB for 4096).
        const val CONTEXT_SIZE = 4096

        // Max tokens generated per reply; this much room is always kept free in the context.
        const val MAX_TOKENS = 1024

        // Sampling; see docs/llm-basics.md. Llama 3.2's own defaults: temperature 0.6, top-p 0.9.
        const val TEMPERATURE = 0.6f
        const val TOP_K = 40
        const val TOP_P = 0.9f
        const val REPEAT_PENALTY = 1.1f
        const val REPEAT_LAST_N = 64

        const val SYSTEM_PROMPT = "You are a helpful assistant."
    }
}

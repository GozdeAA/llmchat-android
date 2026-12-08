# How a local LLM chat works: tokens, context, KV cache and sampling

This guide explains the ideas behind this app for someone meeting them for the first time.
Every concept is tied to what the app actually does, and the numbers come from a real run
of **Llama 3.2 1B Instruct (Q8_0)** on an Android phone.

Where a setting lives in the code, the guide names it. Most of them are constants in
`LlamaChatEngine.kt` (`companion object`).

---

## 1. Tokens: what the model reads and writes

A language model does not read letters or words. It reads **tokens**: small pieces of
text from a fixed vocabulary. Llama 3 has a vocabulary of 128,256 tokens. A common English
word is usually one token. A rare word, a Turkish suffix, or a piece of code is often split
into several.

```
"You are a helpful assistant."  →  [You] [ are] [ a] [ helpful] [ assistant] [.]   (6 tokens)
```

Everything is counted in tokens: how much the model can "see" at once, how fast it runs
(tokens per second), and how long a reply may be. A rough rule for English: 1 token ≈ ¾ of
a word.

Some tokens are **special**. They are not text but markers, such as `<|begin_of_text|>`
(start of input, called BOS) or `<|eot_id|>` (end of a turn). The model learned during
training what these markers mean.

## 2. The model writes one token at a time

At its core, a model does one thing: given a sequence of tokens, it gives a score to every
token in the vocabulary for "what comes next". These raw scores are called **logits**.

To write a reply, the app repeats a loop:

1. Give the model the text so far.
2. Get the logits for the next token.
3. **Pick** one token from them (this is *sampling*, see section 7).
4. Add that token to the text and go back to step 1.

The loop stops when the model picks an "end of turn" token (it decided it is done), or
when the reply reaches a length limit (section 8).

## 3. How a chat becomes one prompt: the chat template

The model has no idea of "messages". It only sees one long sequence of tokens. A **chat
template** turns a conversation into that sequence, using the special tokens the model was
trained with. For Llama 3 the conversation

- system: *You are a helpful assistant.*
- user: *Hi*

becomes:

```
<|begin_of_text|><|start_header_id|>system<|end_header_id|>

You are a helpful assistant.<|eot_id|><|start_header_id|>user<|end_header_id|>

Hi<|eot_id|><|start_header_id|>assistant<|end_header_id|>

```

The text ends with the assistant header, so the most natural continuation is the
assistant's answer. Each model family has its own template. The app reads it from the model
file (GGUF) and falls back to the common ChatML format if it cannot
(`format_chat` in `llama-android.cpp`).

The template costs tokens. With this app's system prompt, about **21 tokens** of every
prompt are headers, markers and the system message. Your message comes on top of that.

## 4. The context window

The **context window** (`n_ctx`) is the most tokens the model can work with at once:
the whole conversation *plus* the reply being written. Anything outside it does not exist
for the model.

- The app asks for **4,096 tokens** (`CONTEXT_SIZE`).
- Llama 3.2 was trained for up to 131,072 tokens, so it could go much higher. The cost is
  memory (section 5), and a longer conversation also makes each new token a little slower.
- The app never asks for more than the model was trained for.

Because the reply needs room too, the app always keeps **1,024 tokens** free for it
(`MAX_TOKENS`). So the conversation itself may use at most 4,096 − 1,024 = **3,072 tokens**.

### The model has no memory of its own

A model does not remember anything between calls. "Memory" in a chat app means one thing:
**the app sends the earlier messages again** as part of the prompt. Early versions of this
app sent only your newest message, so the model could not see what was said before. Now
the full conversation goes in every time.

## 5. The KV cache

### What it is

To compute the next token, the model looks back at every token before it. For each token
and each layer, it computes two vectors: a **key** and a **value** (the "K" and "V"). These
depend only on that token and the tokens before it, so they never change once computed.

The **KV cache** stores them. When the model writes token number 301, it reuses the stored
keys and values of tokens 1–300 instead of recomputing them. Without the cache, every new
token would mean reprocessing the whole text from the start.

### Why it costs memory

The cache is a block of memory reserved for the whole context window. For Llama 3.2 1B:

```
2 (K and V) × 16 layers × 8 KV heads × 64 values per head × 2 bytes (f16)
  = 32 KiB per token

  2,048 tokens →  64 MiB   (the old setting)
  4,096 tokens → 128 MiB   (now)
  8,192 tokens → 256 MiB
```

Bigger models need far more per token. An 8B model needs about 128 KiB per token, so the
same 4,096 tokens would take 512 MiB. That is why the context size is not simply set to
the maximum.

### How this app reuses it between turns

Sending the whole conversation every turn sounds expensive, but most of it was already
processed in the previous turn and is still in the cache. The app keeps a list of the
tokens in the cache (`context_states` in `llama-android.cpp`). For each new prompt it:

1. Finds the **longest common prefix**: how many tokens at the start of the new prompt are
   exactly the tokens already in the cache.
2. Keeps those, removes everything after them from the cache (`llama_memory_seq_rm`).
3. Processes only the rest: in practice, your new message plus a few template tokens.

The reply tokens are added to the cache as they are generated, so the next turn reuses them
too. In the stats panel, **CACHED** shows how many tokens were reused, and **REPLY … in**
shows how many were actually processed.

## 6. When the conversation outgrows the context

Sooner or later the conversation does not fit in 3,072 tokens anymore. The app then
**forgets the oldest exchanges** (a user message together with its reply). The system
prompt always stays. You see a note in the chat when this happens.

### Shifting instead of re-processing

Dropping old messages changes the prompt right after the system prompt, so the simple
"longest common prefix" from section 5 stops there. Everything after it would have to be
processed again, which takes several seconds on a phone.

The kept messages are still in the cache, though, just further back:

```
cache:   [system prompt][dropped messages][kept messages]
prompt:  [system prompt][kept messages][new message]
```

So the app cuts the dropped part out of the cache (`llama_memory_seq_rm`). Then it moves
the kept part back to its new positions (`llama_memory_seq_add`). This is called a
**context shift**. Only the new message has to be processed, as in any other turn.

How the shift works: a token's position is built into its key with *RoPE* (rotary position
embedding), a rotation whose angle depends on the position. Moving a token to a new
position only means rotating its key by the difference. llama.cpp does that for the whole
cache in one quick pass, without running the model.

**The catch:** the kept tokens' keys and values were computed while the dropped messages
were still there, so they carry a faint trace of them. In practice the effect is small,
and llama.cpp's own context shift accepts the same approximation. Some model types cannot
shift at all (`llama_memory_can_shift` returns false). For those, the app falls back to
processing the kept messages again.

The search for the kept part is in `find_shifted_match` (`llama-android.cpp`). It only
counts a match of at least 16 tokens, so that a short piece that happens to repeat, such
as a template header, is not mistaken for it.

### How much is dropped

Once the conversation passes its budget, the app drops the oldest exchanges until the
conversation uses at most **three quarters of the budget** (about 2,300 tokens). The free
quarter means the next few turns fit without another drop (`fitToContext` in
`LlamaChatEngine.kt`).

There is one exception. Sometimes reaching three quarters would mean dropping *every*
earlier exchange, for example after one very long reply. If the last exchange still fits
the budget, the app keeps it and drops only what it must. A follow-up question like
"shorten that" refers to the last reply, so keeping it matters more than the free room.

If your new message alone (plus the system prompt) is longer than 3,072 tokens, it cannot
be sent at all. The app shows an error instead of sending it.

## 7. Picking the next token: sampling

After each step the model returns 128,256 logits, one per token. The **sampler** turns
them into one chosen token. The app runs a chain of steps (`new_sampler` in
`llama-android.cpp`):

```
logits → top-k → repetition penalty → top-p → temperature → random pick
```

Each step is explained below with an example. Say the text so far is *"The cat sat on
the"* and the model's top guesses are:

| token | probability |
|---|---|
| mat | 40% |
| floor | 25% |
| sofa | 15% |
| roof | 10% |
| … 128,000 others | 10% together |

### Greedy

The simplest sampler: **always pick the most likely token** (*mat*). The app used to work
this way.

- Good: predictable. The same question always gives the same answer.
- Bad: the text tends to be flat. Small models in particular fall into **loops**: once a
  sentence repeats, repeating it again becomes the most likely continuation, and greedy
  will always follow it. The reply then runs until the length limit.

### Temperature (`TEMPERATURE = 0.6`)

Instead of always taking the top token, pick at random, weighted by probability. The
temperature reshapes the probabilities first:

- **Below 1** (e.g. 0.6): likely tokens get even more likely. The text is focused but still varied.
- **1**: the model's own probabilities.
- **Above 1**: unlikely tokens get more chances. The text is more creative but drifts and
  makes more mistakes.
- **0**: the same as greedy. In this app, a temperature of 0 or less switches to greedy.

Meta's recommended setting for Llama 3.2 is 0.6.

### Top-k (`TOP_K = 40`)

Keep only the **k most likely tokens** and discard the rest before picking. With k = 40,
the 128,000 tokens with tiny probabilities can never be chosen. This prevents the rare
completely random word, and it makes the next steps faster.

### Top-p, also called nucleus sampling (`TOP_P = 0.9`)

Keep the smallest set of top tokens whose probabilities **add up to p**. In the example
with p = 0.9: mat (40%) + floor (25%) + sofa (15%) + roof (10%) = 90%. Only these four
stay.

Top-p adapts to the situation, where top-k cannot:

- When the model is sure (one token at 95%), only that token is left.
- When many continuations are reasonable, many stay.

### Repetition penalty (`REPEAT_PENALTY = 1.1`, `REPEAT_LAST_N = 64`)

This step makes tokens that appeared **in the last 64 generated tokens** less likely: their
scores are lowered by a factor of 1.1. It works against the loops described under *Greedy*.

- **1.0** turns it off.
- **1.1** is mild and safe.
- **Above about 1.3**, the model starts avoiding words it legitimately needs, such as "the",
  names or code keywords, and the text gets strange.

The app resets this memory at the start of each reply, so your own words are not penalized.

### The random pick (`dist`)

Finally, one token is drawn at random from what is left, weighted by the adjusted
probabilities. The random seed changes every time, so asking the same question twice can
give different answers. That is expected.

### Which settings to try

| Goal | Change |
|---|---|
| Same answer every time (testing, debugging) | `TEMPERATURE = 0f` (greedy) |
| More focused, factual | `TEMPERATURE = 0.3f`, `TOP_P = 0.8f` |
| More creative | `TEMPERATURE = 0.9f`, `TOP_P = 0.95f` |
| The model repeats itself | `REPEAT_PENALTY = 1.15f` |

## 8. The reply limit and cut-off replies

`MAX_TOKENS = 1024` is the longest reply the app lets the model write. When a reply reaches
it before the model ends it, the reply is **cut off** mid-sentence, and the app marks it
with *"Cut off at the reply limit"*. With 2,048 context tokens the limit used to be 512,
which is why long answers were cut off in older versions.

Raising `MAX_TOKENS` allows longer replies, but that room is reserved in the context at all
times, which leaves less room for the conversation history.

## 9. Two speeds: reading and writing

A turn has two phases with very different speeds:

| Phase | What happens | Speed in the test run |
|---|---|---|
| **Prompt processing** (prefill) | All new prompt tokens are processed together, in batches of up to 512 | ~55 tokens/s, faster for long prompts |
| **Generation** (decode) | One token per step, each step waits for the previous one | ~20 tokens/s |

Prefill is fast because the work is done in parallel. Generation is slow because it is
strictly one token after another. The first message after loading a model is slower (16
tokens/s in the test run) because the phone is still pulling the model into memory.

The KV cache reuse from section 5 shortens prefill: only the new message is processed, so
the reply starts almost right away even when the conversation is long.

## 10. Where the memory goes

From the llama.cpp log of the test run:

| Part | Size | What it is |
|---|---|---|
| Model weights | 1,252 MiB | The model itself. **Q8_0** is the *quantization*: each weight is stored in about 8.5 bits instead of 16, which halves the size with almost no quality loss. |
| Compute buffer | 273 MiB | Scratch space for the calculations of one batch. It is large partly because of the 128k-token vocabulary. |
| KV cache | 64 MiB at 2,048 tokens, now 128 MiB | Section 5. |

The app opens the model file in place without copying it. llama.cpp still rearranges the
Q8_0 weights in RAM for faster math on ARM processors (the `CPU_REPACK` line in the log).
So the weights take up their full size in RAM even though nothing is copied on disk.

## 11. Reading the stats panel

| Label | Meaning |
|---|---|
| **SPEED** | Generation speed of the current or last reply (section 9) |
| **REPLY / LAST REPLY** | *in*: prompt tokens actually processed for this reply. *out*: tokens generated. |
| **CACHED** | Prompt tokens reused from the KV cache instead of being processed again (section 5) |
| **SESSION** | All tokens processed (in + out) since the model was loaded |
| **RAM** | Memory used by the app, and memory still free on the device (section 10) |
| **CONTEXT** | How full the context window is: conversation plus reply. It turns orange at 80% and red at 95%. Once the conversation passes its budget, old messages are dropped (section 6). |

## 12. Settings at a glance

| Setting | Where | Value | Effect |
|---|---|---|---|
| `CONTEXT_SIZE` | `LlamaChatEngine.kt` | 4096 | Context window in tokens; costs KV-cache memory |
| `MAX_TOKENS` | `LlamaChatEngine.kt` | 1024 | Longest reply; always reserved in the context |
| `TEMPERATURE` | `LlamaChatEngine.kt` | 0.6 | Randomness; 0 = greedy |
| `TOP_K` | `LlamaChatEngine.kt` | 40 | Only the k most likely tokens can be picked |
| `TOP_P` | `LlamaChatEngine.kt` | 0.9 | Only the top tokens adding up to this probability |
| `REPEAT_PENALTY` | `LlamaChatEngine.kt` | 1.1 | Discourages repeating recent tokens; 1.0 = off |
| `REPEAT_LAST_N` | `LlamaChatEngine.kt` | 64 | How many recent tokens the penalty looks at |
| `SYSTEM_PROMPT` | `LlamaChatEngine.kt` | "You are a helpful assistant." | Instructions sent at the start of every prompt |
| `n_batch` | `llama-android.cpp` | 512 | Tokens processed together during prefill |

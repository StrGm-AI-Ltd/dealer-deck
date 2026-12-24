---
title: A model stopped mapping its file on a board and ran out of memory
date: 2026-12-24
tags: [worker, llama-cpp, memory]
pr: StrGm-AI-Ltd/dealer-deck#542
---
**Symptoms:** during #171's check on the boards (2026-12-19), a split of Qwen4-35B-A3B was killed while it loaded, with
exit code 137. The main part's own memory had reached 9.5 GB. With `-lm mmap` in the model's `main-args`, the same
split loaded in 82 s (#462).

**Root cause:** four facts, from llama.cpp's source at `15dd330`.
1. The default load mode, `auto`, stops mapping the model when any device lacks mmap support (`src/llama-model.cpp`,
   lines 1851–1871). Vulkan reports none for an integrated GPU (`ggml-vulkan.cpp:17573`), and the boards' GPU is one
   (`uma: 1` in its log). A split's RPC helper isn't the cause: it reports mmap support (`ggml-rpc.cpp:2880`).
2. Without a map, llama.cpp reads each tensor that stays on the CPU into the server's own memory
   (`src/llama-model-loader.cpp`, `load_all_data`). It keeps the input layer on the CPU (`src/llama-model.cpp:1943`),
   and Qwen4's n-gram hash embeddings are part of that layer (`src/models/qwen4exp.cpp`).
3. On a BC-250, the setting in CMOS reserves only 0.25 GiB for the GPU. The GPU borrows the rest of the memory through
   GTT, the same memory that the server's own copy takes.
4. The older build on the boards, `00ef136`, behaves the same way: it has `--load-mode` and the same `auto`. Its 27B
   split loaded because that model keeps little on the CPU. That last point is an inference, not measured.

llama.cpp skips the map on integrated GPUs on purpose (#26081): the model then sits in memory twice while it loads. On
a board, that second copy is page cache, which Linux can drop. Qwen3.6-35B-A3B loaded in 115 s with the map, against
73 s without it, and memory available stayed higher with the map (3.27 GiB, against 2.75 GiB).

**Fix:** the worker passes `--load-mode mmap` to every main instance, unless the model's `main-args` set a load mode
(`LlamaCppCommands`, D428). The owner confirmed every main instance after the load times above.

**Prevention:** `LlamaCppCommandsTest` checks that every main command maps its file, and that an operator's own load
mode wins, however it's spelt. What a new llama.cpp build can still change is lazy reading, which the worker leaves at
`auto`: before commit `58e38bd` (#31957), a forced map turned it off. The worker's README names that commit as the
oldest for a model with large tensors on the CPU.

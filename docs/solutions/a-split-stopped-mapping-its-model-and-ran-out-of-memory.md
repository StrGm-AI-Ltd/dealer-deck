---
title: A split stopped mapping its model file and ran out of memory
date: 2026-12-24
tags: [worker, llama-cpp, memory]
pr: StrGm-AI-Ltd/dealer-deck#542
---
**Symptoms:** during #171's check on the boards (2026-12-19), a split of Qwen4-35B-A3B was killed while it loaded, with
exit code 137. The main part's own memory had reached 9.5 GB. With `-lm mmap` in the model's `main-args`, the same
split loaded in 82 s (#462).

**Root cause:** four facts, from llama.cpp's source at `15dd330`.
1. The default load mode, `auto`, stops mapping the whole model when any device lacks mmap support
   (`src/llama-model.cpp`, lines 1851–1871). A split's helper is an RPC device, which lacks it.
2. Without a map, llama.cpp reads each tensor that stays on the CPU into the server's own memory
   (`src/llama-model-loader.cpp`, `load_all_data`). It keeps the input layer on the CPU (`src/llama-model.cpp:1943`),
   and Qwen4's n-gram hash embeddings are part of that layer (`src/models/qwen4exp.cpp`).
3. On a BC-250, the setting in CMOS reserves only 0.25 GiB for the GPU. The GPU borrows the rest of the memory through
   GTT, the same memory that the server's own copy takes.
4. The older build on the boards, `00ef136`, had no load mode and mapped the file, so its splits loaded.

**Fix:** the worker passes `--load-mode mmap` to every main instance, unless the model's `main-args` set a load mode
(`LlamaCppCommands`, D428). An integrated GPU can also lack mmap support, so one-board instances get the option too.

**Prevention:** `LlamaCppCommandsTest` checks that every main command maps its file, and that an operator's own load
mode wins. A new llama.cpp build can change its defaults again. So after each upgrade, check llama-server's line
"loading model tensors … (load_mode = …)" on a board.

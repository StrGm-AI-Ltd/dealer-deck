---
title: An empty inference key file leaves llama-server open
date: 2026-12-23
tags: [worker, security, llama-cpp]
pr: StrGm-AI-Ltd/dealer-deck#532
---
**Symptoms:** none seen on the boards. #526's security review found that the worker never read the inference key file
that it hands to llama-server (#528).

**Root cause:** three facts.
1. The worker starts each main instance with `--api-key-file <worker.inference-key-file>`, and never reads the file
   itself.
2. llama-server splits the file at `\n` only, and keeps the lines that aren't empty and don't start with `#`
   (llama.cpp's `common/arg.cpp`, lines 3699-3702 at b580dc1).
3. With no key, llama-server checks none: "If API key is not set, skip validation" (`tools/server/server-http.cpp`,
   lines 348-351 at b580dc1).

So an empty file, or one of comments only, made the board's model answer anyone who reached it. The worker's own key
file was checked (`WorkerKeyFilter`), and DECK refuses an empty inference key on its side. Neither protects llama-server
on the board. This is #413's problem again: a server that falls back to no key.

**Fix:** the file holds the key alone, on one line, with no comment, carriage return or spaces around it. Then the key
that llama-server keeps is exactly the key that DECK sends from its copy. `LlamaCppKeyFile`, beside llama.cpp's other
rules, checks the file when the worker starts, and again before each main start, since a key rotation can empty it
while the worker runs. The launcher also removes `LLAMA_API_KEY` from llama-server's environment, which would give it a
second key.

**Prevention:** `LlamaCppKeyFileTest` covers the key alone, an empty or blank file, a comment alone, a key behind a lone
carriage return, a key with anything else in the file, and a missing or binary file. `LlamaCppLauncherTest` shows the
worker refusing to start, and a main start failing once the file is emptied. For any server that hands a key to another
program, check the key where it's handed over, not only where it's used.

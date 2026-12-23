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

**Fix:** `LlamaCppKeyFile`, beside llama.cpp's other rules, reads the file when the worker starts, as llama-server
would: split at `\n` only. The worker doesn't start unless the file has a line that isn't blank and doesn't start with
`#`. The launcher also removes `LLAMA_API_KEY` from llama-server's environment, which would give it a second key.

**Prevention:** `LlamaCppKeyFileTest` covers an empty file, blank lines, comments only, a key hidden behind a lone
carriage return, a key among comments, and a missing or binary file. `LlamaCppLauncherTest` shows the worker refusing
to start. For any server that hands a key to another program, check the key where it's handed over, not only where
it's used.

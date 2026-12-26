---
title: Relay tests passed only if the reader beat the 100 ms keep-alive
date: 2026-12-26
tags: [dealer, chat-relay, tests, timing, flaky]
pr: StrGm-AI-Ltd/dealer-deck#557
---
**Symptoms:** no failure on CI yet. #554's engineer reviewer started the relay's reader thread 150 ms late, as a probe,
and 13 of `ChatRelayTest`'s 20 tests failed.

**Root cause:** each step on its own was reasonable:
1. The tests' relays write a keep-alive after 100 ms of silence, so the keep-alive tests run quickly.
2. The reader thread delivers DECK's first event. A busy machine can start it late; CI has shown stalls over 4 s
   (#538).
3. If the reader is more than 100 ms late, the relay writes a keep-alive first.
4. Twelve tests asserted the whole stream, or a throw before anything is written, so a keep-alive broke them. In the
   thirteenth, the keep-alive was the behaviour under test, but the test also needed the reader to reach a step
   before that keep-alive.

**Fix:** the twelve tests use `NO_KEEP_ALIVE`, an interval of one hour that no test reaches. The thirteenth keeps its
keep-alive, and its departed client fails a write only once the reader is placing the request again. All 20 tests pass
with the reader 1 s late.

**Prevention:** the code conventions' §15.16 already asks that every timer other than the one under test outlast the
scenario. To check a test class for this, delay the background thread at its start (a `Thread.sleep` kept out of the
commit) and run the class. Any test that fails depends on a race.

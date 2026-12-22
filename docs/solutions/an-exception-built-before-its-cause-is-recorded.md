---
title: A read reported the idle timeout before the watchdog recorded why its close failed
date: 2026-12-20
tags: [types, streams, concurrency, flaky, pit]
pr: StrGm-AI-Ltd/dealer-deck#472
---
**Symptoms:** `IdleTimeoutInputStreamTest.aFailureToCloseTheStreamIsReportedWithTheTimeout` failed in PIT's coverage run
on #466 ("1 tests did not pass without mutation"). But on the same code, it passed in the build job and in #470's PIT
run (#471).

**Root cause:** two threads use the stream when it goes silent.
1. The watchdog sets `timedOut`, and closes the stream underneath.
2. The close wakes the read that's blocked on the stream, before the close throws.
3. The read builds its `IdleTimeoutException` at once, from a `closeFailure` that's still null.
4. Only then does the close throw, and the watchdog records `closeFailure`.

The test passed only because the watchdog usually wins. Most likely, PIT's instrumentation slowed both threads enough
for the watchdog to lose; that's not verified.

**Effect in production:** none today, as far as the code shows. The JDK HTTP client's body stream wakes the read only in
its close's `finally` block, after the last step that could fail (JDK 26 `ResponseSubscribers.java:551-570`). But the
test's stream, which fails after it wakes the read, is still a legitimate `InputStream`. And the class promises to
report the close's failure for any stream.

**Fix (#472):**
- Once its close has returned, the watchdog completes a `CompletableFuture`. If the close throws an `IOException`, the
  watchdog completes the future exceptionally, with that exception.
- A read that reports the timeout waits for the future: at most the idle timeout or 5 s, whichever is shorter.
- If the close hasn't ended by then, the exception says that the close was still running.
- With 5 s, DECK's report comes long before DEALER's idle timeout, which is a minute after DECK's (D406).

**Prevention:**
- If one thread's action wakes another thread, everything that the woken thread reads must be written before the
  wake-up. Otherwise the woken thread must wait for the writer to finish. Such actions include closing a stream,
  completing a future and signalling a condition.
- In review, ask two questions about each field that a woken thread reads. Who writes it? Is it written before or after
  the action that wakes the thread?
- To prove such a race, make the window wider in the test double, and show that the test fails every time. Here a pause
  between waking the read and throwing makes the window wider. Keep the pause in the test, so that the fix stays proven.

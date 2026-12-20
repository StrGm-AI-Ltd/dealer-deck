---
title: A read reported the idle timeout before the watchdog recorded why its close failed
date: 2026-12-20
tags: [types, streams, concurrency, flaky, pit]
pr: StrGm-AI-Ltd/dealer-deck#472
---
**Symptoms:** `IdleTimeoutInputStreamTest.aFailureToCloseTheStreamIsReportedWithTheTimeout` failed in PIT's coverage run
on #466 ("1 tests did not pass without mutation"), while it passed in the build job and in #470's PIT run on the same
code (#471).

**Root cause:** two threads touch the stream when it goes silent. The watchdog sets `timedOut`, closes the stream
underneath, and records `closeFailure` only once that close has thrown. But the close wakes the read blocked on the
stream before it throws, and the read builds its `IdleTimeoutException` at once, from a `closeFailure` that's still
null. The test passed only because the watchdog usually wins. Most likely (not verified) PIT's instrumentation slowed
both threads enough for it to lose.

**Effect in production:** none today, as far as the code shows. The JDK HTTP client's body stream wakes the read only in
its close's `finally`, after the last step that could fail (JDK 26 `ResponseSubscribers.java:551-570`). The test's
stream, which fails after waking the read, is still a legitimate `InputStream`, and the class promises to report the
close's failure for any stream.

**Fix:** the watchdog completes a `CompletableFuture` once its close has returned, or exceptionally with its failure.
A read that reports the timeout waits for it, at most the idle timeout or 5 s, whichever is shorter. A close that hasn't
ended by then is noted on the exception instead, and 5 s keeps DECK's report well inside the minute between its idle
timeout and DEALER's (D406) (#472).

**Prevention:**
- When one thread's action wakes another (closing a stream, completing a future, signalling a condition), everything the
  woken thread reads must be written before the wake-up, or the woken thread must wait for the writer to finish.
- In review, ask of each field a woken thread reads: who writes it, and before or after the action that wakes it?
- To prove such a race, widen the window in the test double (here a pause between waking the read and throwing) and
  show the test failing every time; keep the pause in the test, so the fix stays proven.

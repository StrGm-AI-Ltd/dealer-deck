---
title: A cut-off test that left no margin for a late timer
date: 2026-12-24
tags: [openai-client, tests, timing, pitest]
pr: StrGm-AI-Ltd/dealer-deck#538
---
**Symptoms:** `OpenAiChatClientTest.aChatThatRunsPastItsCapIsCutOff` failed in PIT's coverage run on CI. It failed in 2
of the 12 PIT jobs that #538's review read, after 5,268 ms and 6,742 ms. It passed locally, in the build job, and in the
other PIT jobs, in 3 to 6 seconds. PIT reported only "1 tests did not pass without mutation", without the failure's
message (#535).

**Root cause:** three facts, then one inference.
1. The test's answer came in five pieces over 5 seconds, and the chat's cap was 2.5 seconds.
2. Spring Web's read timeout enforces the cap: `completeOnTimeout(...).thenRun(...)` in
   `JdkClientHttpRequest$TimeoutHandler`. The cancel runs on the JDK's single `CompletableFuture` delay thread.
3. A probe held that thread for 3.5 seconds from t = 2 s, so the cap ran late. With the old timings, the test then
   failed after 5.0 seconds with "Expecting code to raise a throwable": the answer ended before the cap cut it off.

The inference: on a busy runner, the cap's timer ran late in the same way. PIT hides the message, so CI's failure isn't
proven to be this one. But another cause, headers that came after the cap, would have failed at the cap's time with
`OpenAiUnreachableException`, not after 5 to 7 seconds.

**Fix:** the answer runs for 40 seconds, a piece a second, and the cap is 4 seconds. The idle timeout is longer than the
whole answer, so only the cap can end it. With the same late timer, the new timings pass after 5.5
seconds, and a working cap ends the test in about 4 seconds.

**Prevention:** a test whose timer must end something gives that thing no end within the timer's reach. The answer
runs far longer than any delay seen on CI, and no other timer can end it first. To prove such a fix, hold the timer's
thread in a probe, and watch the old timings fail and the new ones pass.

WireMock's chunked dribble sleeps before its first piece too, so an answer's headers come one gap after the request.
Lengthening the gap moves the whole answer towards a cap that counts from the request. #540 hit this: its first
widened gaps left a 10-second cap only 3 seconds behind the idle timeout. So a cap that must not end a test is longer
than the whole answer.

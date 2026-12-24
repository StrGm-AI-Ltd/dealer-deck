---
title: A cut-off test that left no margin for a late timer
date: 2026-12-24
tags: [openai-client, tests, timing, pitest]
pr: StrGm-AI-Ltd/dealer-deck#538
---
**Symptoms:** `OpenAiChatClientTest.aChatThatRunsPastItsCapIsCutOff` failed in PIT's coverage run on CI, twice in a
row on #534, and passed locally and in the build job. It took 5.3 seconds there. PIT reported only "1 tests did not
pass without mutation", without the failure's message (#535).

**Root cause:** my inference, from the timing, not from the failure's message:
1. The test's answer came in five pieces over 5 seconds, and the chat's cap was 2.5 seconds.
2. A timer enforces the cap: Spring's read timeout, which is a deadline on the whole response.
3. On a busy runner, the timer ran late, so the answer ended before the cap cut it off.
4. The stream then ended normally, and the test failed with "Expecting code to raise a throwable".

With the cap removed, the test fails that way locally, after the whole answer. The failure showed up only when PIT
reran `openai-client`'s tests: CI keeps PIT's history, and a change to `types` makes PIT run them again.

**Fix:** the answer runs for 40 seconds, a piece a second, and the cap is 4 seconds. A late cut-off still lands inside
the answer, and a working cap still ends the test in about 4 seconds.

**Prevention:** a test that waits for a timer gives the timer a margin far larger than its own duration, since a busy
machine can run it late. To find such a test, look for a deadline close to the test's own timings.

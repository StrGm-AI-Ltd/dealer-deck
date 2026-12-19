---
title: A test's setup waited for profiles that outlive an unreachable refresh
date: 2026-12-19
tags: [dealer, tests, flaky, wiremock]
pr: StrGm-AI-Ltd/dealer-deck#453
---
**Symptoms:** `DealerIntegrationTest.theStateIsForTheMetricsKeyAndTheClients` failed now and then in CI: DEALER's state
reported the stand-in DECK server unreachable (#455). It passed alone and on reruns.

**Root cause:** DEALER refreshes its DECK servers on a timer, and a failed refresh marks a server unreachable but keeps the
profiles it last offered. WireMock clears its stubs between tests, so a refresh landing in that gap failed. The next
test's setup waited until `/v1/models` listed the profile, which the kept profiles satisfied at once, while DEALER still
saw the server unreachable; the test then asserted reachable before the next refresh.

**Fix:** the setup also waits until DEALER's state reports the server reachable, which only a refresh since the stubs can
make true (#453).

**Prevention:** a test's setup waits for the very condition its tests rely on, not for one that usually comes with it.
Before trusting a readiness signal, ask what keeps it true when the thing it stands for has failed (here, kept profiles).
To prove a fix, force the gap (a successful refresh, then `DECK.resetAll()` and a refresh) and show the signal holding
while the real condition doesn't.

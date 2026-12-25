---
title: A split whose helper was turned down stopped parts that DECK never started
date: 2026-12-25
tags: [deck-local, lifecycle, splits, model-instances]
pr: StrGm-AI-Ltd/dealer-deck#544
---
**Symptoms:** found by the review panel on #544. A split's helper was turned down with `link_down` (or refused with a
`400`), before DECK had asked any other board for anything. DECK still recorded the split as STOPPING. It also asked the
MAIN part's board to stop a part that it had never asked that board to start. A board that didn't answer the stop then
kept its memory counted, so the lease's next split could fail. That last step was inferred from the code, as the test
for missing files shows it.

**Root cause:** `recordFailedStart` treated only a one-part instance as one where nothing ran, and `stopParts` stopped
every part but the refused one. That procedure was written for a refused MAIN part, which starts last, so every helper
had run by then. #544 sent a refused HELPER down the same path without checking each step against the new case (the code
conventions' §15.32). The older path for a helper refused with a `400` had the same flaw (#546).

**Fix:** `partsThatMayRun` works out the parts that DECK asked to start before the failure. A split's helpers start in
order, and its MAIN part last. So DECK asked every helper up to the failed part, and the MAIN part only if it failed.
The refused part's worker launched nothing, so it drops out too. With no part left, the record goes from STARTING to
STOPPED, and no board is asked to stop anything.

**Prevention:** a test of a failed start asserts every state that the record passes through, and every stop request (the
code conventions' §15.16). `RecordedStateChanges` and `FakeWorkerPrograms.stopRequestWorkers` in `LocalServerTest` do
that, and they would have caught it. When a procedure gets a new caller, check each of its steps against the new
caller's facts (§15.32).

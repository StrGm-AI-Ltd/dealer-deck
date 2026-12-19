---
title: A lease failed because reconciliation recorded its instance running first
date: 2026-12-19
tags: [deck-local, concurrency, reconciliation]
pr: StrGm-AI-Ltd/dealer-deck#448
---
**Symptoms:** after DECK restarts while a board is loading a model, a lease that waits for that model fails, with
"Instance … didn't start: its record isn't STARTING any more" in the log, and the loaded model is stopped. It needs a
request within seconds of reconciliation finding the model running, so it's rare (#443).

**Root cause:** two writers record the same change. Reconciliation and a lease's wait both record STARTING → RUNNING.
Reconciliation writes the database first, and refreshes DECK's in-memory view only after it has asked every worker. A
lease granted in between sees STARTING in memory and waits. The wait's update changes only a STARTING record, so it
matched nothing, and `ModelInstanceLifecycle.markRunning` took that as a failure.

**Fix:** `markRunning` reads the record again when its update matches nothing, and accepts a record RUNNING at the
address the worker reports: the instance and its lease are marked running and ready. Any other record still fails the
start (#448).

**Prevention:** where two writers can record the same transition, a conditional write that matches nothing reads the
record again before failing, and an identical result counts as success. Narrowing the window between the two writers
doesn't remove the race. The test that catches it holds one writer right after its write, through a repository hook,
and runs the other then (`LocalServerTest`'s `HeldAfterRunning`). No mechanical check can find this; in review, ask of
every conditional write: who else writes this state, and what happens if they write first?

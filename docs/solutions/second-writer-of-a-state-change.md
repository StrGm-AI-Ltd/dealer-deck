---
title: A lease failed because reconciliation recorded its instance running first
date: 2026-12-19
tags: [deck-local, concurrency, reconciliation]
pr: StrGm-AI-Ltd/dealer-deck#448
---
**Symptoms:** suppose DECK restarts while a board is loading a model. Then a lease that waits for that model can fail,
with "Instance … didn't start: its record isn't STARTING any more" in the log, and DECK stops the loaded model. The
failure needs a request within seconds after reconciliation finds the model running, so it's rare (#443).

**Root cause:** two writers record the same change. Reconciliation and a lease's wait both record STARTING → RUNNING.
1. Reconciliation writes the database first.
2. Reconciliation refreshes DECK's in-memory view only after it has asked every worker.
3. A lease granted between those two steps sees STARTING in memory, and waits.
4. The wait's update changes only a STARTING record, so it matches nothing.
5. Before #448, `ModelInstanceLifecycle.markRunning` took that as a failure.

**Fix (#448):** if its update matches nothing, `markRunning` reads the record again. If the record is RUNNING at the
address that the worker reports, `markRunning` accepts it. The instance is then marked running, and its lease is marked
ready. Any other record still fails the start.

**Prevention:**
- If two writers can record the same transition, a conditional write that matches nothing reads the record again
  before it fails. An identical result counts as success.
- Narrowing the window between the two writers doesn't remove the race.
- The test that catches the race holds one writer right after its write, through a repository hook. The test runs the
  other writer at that moment (`LocalServerTest`'s `HeldAfterRunning`).
- No mechanical check can find such a race. In review, ask two questions about every conditional write. Who else
  writes this state? What happens if they write first?

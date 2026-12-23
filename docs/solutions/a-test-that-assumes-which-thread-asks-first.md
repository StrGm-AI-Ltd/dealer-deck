---
title: A test assumed the first lease's start would take its board's turn first
date: 2026-12-20
tags: [deck-local, tests, flaky, concurrency]
pr: StrGm-AI-Ltd/dealer-deck#483
---
**Symptoms:** `LocalServerTest.aLeaseThatEndsBeforeItsBoardsTurnStartsNothing` failed occasionally in CI. The first
lease wasn't ready within 10 seconds (#481). The test passed alone and on reruns.
`aSecondStartInItsTurnCountsAllOfTheFirstInstance` had failed the same way on 2026-12-17 (#439).

**Root cause:** each lease's start runs on a virtual thread of its own. A worker's turn goes to the start that asks
first, because a fair semaphore orders the starts by arrival. Both tests acquired two leases one after the other, and
assumed that the first lease's start would ask first. Sometimes the second start's thread ran first. It then took the
turn and started its instance, and the first lease found too little memory on a board with room for one instance.

**Fix:**
- #439's test now asserts what holds whichever start wins.
- #481's test needs the first start to win. The test shows what happens to a start that takes the worker's turn
  after the first start. So the test waits until the first start holds the turn, and only then acquires the second
  lease. The sign is `FakeWorkerPrograms.heldStatusReads`: a start reads its worker only in its turn, and the test holds
  the replies.

**Prevention:**
- Two calls one after the other on the test's thread don't decide the order of the threads that they start.
- So a test either asserts what holds in every order, or waits for a sign. The sign shows that one thread is where it
  needs to be, and only then does the test start the next thread.
- The sign must come only from that thread. So check what else in the test could give it. Here,
  reconciliation and a finished start read free memory too, but neither runs while the test waits.
- A random delay now varies the order. `ModelInstanceLifecycle` gets its threads from `LifecycleThreads` (#521), and in
  `LocalServerTest` and `SplitStartTest` each thread's work starts after a delay of up to 10 ms (#523). A test that
  assumes one order then fails in about half the runs. A failed test logs its seed: `DECK_TEST_THREAD_SEED=<seed>`
  with `--rerun` repeats its delays.
- To prove the fix, delay the thread that usually wins. Add a 300 ms sleep on the first call to
  `StartTurns.runInTurn`, and keep the sleep out of the commit. The old test then fails with CI's timeout, and the new
  test passes.

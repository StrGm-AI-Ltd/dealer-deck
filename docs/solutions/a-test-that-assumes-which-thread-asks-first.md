---
title: A test assumed the first lease's start would take its board's turn first
date: 2026-12-20
tags: [deck-local, tests, flaky, concurrency]
pr: StrGm-AI-Ltd/dealer-deck#483
---
**Symptoms:** `LocalServerTest.aLeaseThatEndsBeforeItsBoardsTurnStartsNothing` failed now and then in CI: the first lease
was never ready within 10 seconds (#481). It passed alone and on reruns. `aSecondStartInItsTurnCountsAllOfTheFirstInstance`
had failed the same way on 2026-12-17 (#439).

**Root cause:** each lease's start runs on a virtual thread of its own, and a worker's turn goes to whichever start asks
first (a fair semaphore orders them by arrival). Both tests acquired two leases one after the other and assumed the first
lease's start would ask first. When the second one's thread ran first, it took the turn and started its instance, and
the first lease fell short on a board with room for one.

**Fix:** #439's test now asserts what holds whichever start wins. #481's test needs the first start to win, since it shows
what happens to a start that takes the worker's turn after it, so it waits until that start holds the turn before
acquiring the second lease. The sign is `FakeWorkerPrograms.heldStatusReads`: a start reads its worker only in its turn,
and the test holds the replies.

**Prevention:** two calls one after the other on the test's thread don't order the threads they start. A test either
asserts what holds in every order, or waits for a sign that one thread is where it needs to be before starting the next.
That sign must be one only that thread can give: check what else in the test could give it (here, reconciliation and a
finished start read free memory too, but neither runs while the test waits). No check catches such a test today, since
`ModelInstanceLifecycle` makes the starts' threads itself and a test can't vary their order; #484 proposes a seam that
would let `LocalServerTest` vary it on every run. To prove the fix, delay the thread that usually wins (a 300 ms sleep on the first call to `StartTurns.runInTurn`,
kept out of the commit): the old test then fails with CI's timeout, and the new one passes.

---
title: Tests read a log line before a lease's start thread had written it
date: 2026-12-22
tags: [deck-local, tests, flaky, concurrency, logging]
pr: StrGm-AI-Ltd/dealer-deck#518
---
**Symptoms:** `LocalServerTest.aMainStartRefusedForFilesGoneAfterItsLeaseEndedStartsNothingElse` failed twice in 31
local runs of deck-local's tests (#517). The test expected "ended with its lease" in the log. The line wasn't there
yet. The test passed alone and on reruns.

**Root cause:** each lease's start runs on a thread of its own. That thread writes some log lines after the change of
state that a test waits for. The steps:
1. The start thread records the instance STOPPED.
2. The test sees no live instance, and reads the log at once.
3. The start thread logs "ended with its lease" a moment later.

Four more tests read a line that is logged after the state they waited for:
- the split twin, `aSplitsMainStartRefusedForFilesGoneAfterItsLeaseEndedStartsNothingElse`;
- `aLeaseFailsWhenNoBoardReallyHasRoom`: "failed: no worker can take it now", after the lease fails;
- `aWorkerWhoseFilesWentMissingSinceItsReportIsSkippedInItsTurn`: "no longer holds the files", after the lease fails;
- `aLeaseStartsAnInstanceOnABoardWithRoomAndIsReadyOnceItRuns`: "is running on worker", after the lease is ready.

Reading the code found four of the five. It missed `aWorkerWhoseFilesWentMissingSinceItsReportIsSkippedInItsTurn`. That
test's text, "no longer holds the files", is the reason inside the lease's failure line. I took it for a line that the
start logs in its turn, before the lease fails. Only the delays below showed it.

A second fault hid the split twin's race. A start thread can outlive its test, and print into a later test's output.
With a delay before the log line, the split twin still passed. The line that it found came from an earlier test's
thread.

**Fix:** each of the five tests waits for its line with `awaitLogged`, a helper in `LocalServerTest`. Where the line
names a lease or an instance, the test gives its own id. So an earlier test's line can't satisfy the wait.
`aStartThatFailsAfterItsLeaseEndedIsStoppedWithNoLeaseToFail` had a related race. It ended its lease before the start
thread had recorded the plan, so its wait for no live instance could pass at once. It now waits for the plan first,
as its two sibling tests do.

**Prevention:**
- `LocalServerTest` reads a line that a start thread writes with `awaitLogged`, never with a bare `getOut()`.
- An expected line names what the test made, where the line has an id.
- No check catches a bare read today. A start thread's timing can't be varied, and nothing ends a start thread with
  its test. #484's seam will track the threads that `ModelInstanceLifecycle` starts. Then each test waits for them to
  end, so lines can't cross tests. A test can also wait for them before it checks that a line is absent.
- To find and prove such a fix, put a delay before each log line in the production code. Keep the delay out of the
  commit. Then run the whole module's tests: the old tests fail, and the new ones pass. Run each old test alone too,
  since another test's line can make it pass. Reading the code isn't enough: it missed one test of five here.

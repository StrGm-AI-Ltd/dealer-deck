---
title: Tests read a log line before DECK's lifecycle thread had written it
date: 2026-12-22
tags: [deck-local, tests, flaky, concurrency, logging]
pr: StrGm-AI-Ltd/dealer-deck#517
---
**Symptoms:** `LocalServerTest.aMainStartRefusedForFilesGoneAfterItsLeaseEndedStartsNothingElse` failed twice in 31
local runs of deck-local's tests (#517). The test expected "ended with its lease" in the log, and the line wasn't there
yet. It passed alone and on reruns.

**Root cause:** a lease's start runs on a thread of its own, and that thread writes some log lines after the change of
state that a test waits for. The steps:
1. The lifecycle thread records the instance STOPPED.
2. The test sees no live instance, and reads the log at once.
3. The lifecycle thread logs "ended with its lease" a moment later.

Four more tests read a line logged after the state they waited for:
- the split twin, `aSplitsMainStartRefusedForFilesGoneAfterItsLeaseEndedStartsNothingElse`;
- `aLeaseFailsWhenNoBoardReallyHasRoom`: "failed: no worker can take it now", after the lease fails;
- `aWorkerWhoseFilesWentMissingSinceItsReportIsSkippedInItsTurn`: the same line's reason, "no longer holds the files";
- `aLeaseStartsAnInstanceOnABoardWithRoomAndIsReadyOnceItRuns`: "is running on worker", after the lease is ready.

Reading the code found four of the five. The fifth showed up only once the delays below were in.

A second fault hid the split twin's race. `CapturedOutput` holds what every thread prints, the threads of earlier tests
included. With a delay before the log line, the split twin still passed: the line it found was the previous test's.

**Fix:** each of the five tests waits for its line with Awaitility, and the line names the test's own instance or lease
by its id, so another test's line can't satisfy it.

**Prevention:**
- A log line that another thread writes is read with a wait, unless that thread wrote it before the state that the
  test already waited for. Check the order in the code: the line after a lease turns ready or fails needs a wait.
- An expected line names what the test made (its lease's or instance's id), since the captured output holds every
  thread's lines.
- To find and prove such a fix, put a delay before each log line in the production code, and keep the delay out of
  the commit. Then run the whole module's tests: the old tests fail, and the new ones pass. Run each old test alone
  too, since another test's line can make it pass. Reading the code isn't enough: it missed one test of five here.

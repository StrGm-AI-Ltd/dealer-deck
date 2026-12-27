---
title: A tick joined the dispatch that it was meant to follow
date: 2026-12-27
tags: [dealer, scheduler, threads, tests]
pr: StrGm-AI-Ltd/dealer-deck#580
---
**Symptoms:** on #580's CI, `SchedulerTest.aRequestThatCantBePlacedWaitsInTheQueueUntilItCan()` timed out at
`SchedulerTest.java:322`, in the first of the concurrency job's runs (#585). Every module's tagged tests ran at once.

**Root cause:** a wake that comes before the dispatcher's next run starts joins that run. The dispatcher resets its
"dispatch due" flag only when a run starts (`Scheduler.wakeDispatcher`, `Scheduler.runDueDispatch`). The test
called `tick()` once the request was queued. Under load, the dispatcher hadn't started the run that the request's own
wake asked for. So the tick's wake joined that run, and only one dispatch ran. Its lease call was refused, as the test
had set up, and the second call, which would place the request, never came.

**Fix:** the test waits for the refused lease call before it calls `tick()` (`SchedulerTest.java:321-323`). The
dispatcher has then reset its flag, so the tick's wake starts a run of its own.

**Prevention:** a 300 ms delay planted at the start of each dispatcher run made the test fail every time, and pass with
the fix. The concurrency job (#582) runs these tests 20 times on every pull request, under the build's parallel load.
A test that wants a second dispatch waits for a sign that the first one has started.

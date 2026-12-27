---
title: An interrupted reader made DECK calls for other clients
date: 2026-12-27
tags: [dealer, scheduler, threads, interrupts]
pr: StrGm-AI-Ltd/dealer-deck#576
---
**Symptoms:** found in #558's post-merge review, filed as #571. Nothing had been seen in a run yet. A client that left
at the wrong moment could make DEALER record an outage of a healthy DECK server. Every client's lease calls to that
server then waited 1 s, and each further failure doubled the wait, up to 30 s.

**Root cause:** `Scheduler.placeRequest` and `endRequest` ran `dispatch()` on the calling thread, and `dispatch()`
asks DECK for a lease for each queued request that holds none yet. Since #558, that thread can be a relay's reader,
which the relay interrupts when its client leaves. On a virtual thread with its interrupt flag set,
`HttpURLConnection`'s socket calls fail at once ("Closed by interrupt"), so other clients' lease calls failed. The
reviewers' probes on JDK 21.0.12 showed it. `ChatRelayTest` mocks the scheduler, so no test saw what `dispatch()` did
on the reader.

**Fix:** a dispatcher thread that the scheduler owns runs `dispatch()`, and with it every DECK call made for the queued
requests (D434). A request's thread queues, waits and wakes it. The eviction that `endRequest` started moved into
`dispatch()`. A request's own reads, its lease's readiness and its chat stream, stay on its thread: an interrupt there
is meant to stop them, and the registry records no outage for them.

**Prevention:** the rule is that work shared between clients never runs on a thread that one client can interrupt.
`SchedulerTest`'s two tests on interrupted threads have a stand-in for DECK that fails a call from an interrupted
thread. Running `dispatch()` inline again fails both. A third test ends a victim's request on an interrupted thread,
and fails if the eviction moves back onto that thread. `ChatRelayTest` still mocks the scheduler, so the scheduler's
own tests are the ones that check its threads.

---
title: A request queued again went to the back of the queue
date: 2026-12-28
tags: [dealer, scheduler, queue]
pr: StrGm-AI-Ltd/dealer-deck#592
---
**Symptoms:** found by #558's post-merge review (#573), not seen in use. A request that queued again lost its place:

| Step | What happens | Queue, in arrival order |
|---|---|---|
| 1 | Session s-1's request A queues. | A=1 |
| 2 | s-1's request B arrives, and waits behind A. | A=1 |
| 3 | Session s-2's request C queues. | A=1, C=2 |
| 4 | A's client leaves, A is cancelled, and B wakes. | C=2 |
| 5 | B queues again, with a new arrival order. | C=2, B=3 |
| 6 | At equal priorities, C is placed before B, although B arrived first. | |

A request placed again after its lease was lost queued with a new arrival order too.

**Root cause:** the scheduler gave a request its arrival order and its queue time when it created the request's lease
request, not when the request arrived. A request that queued again got new ones.

**Fix:**
- The public `placeRequest` gives each request a `RequestArrival` once, when it arrives: its order and its time.
- Each lease request that the request queues takes that arrival, so the request keeps its place after a cancel.
- `RequestPlacement` carries the arrival, so `replaceLostLease` keeps it too.
- `waiting_ms` in DEALER's state report counts from the arrival, as `dealer.yaml` now says.

**Prevention:** `SchedulerTest.aRequestQueuedAgainAfterACancelKeepsItsPlaceInTheQueue` and
`aRequestPlacedAgainAfterALostLeaseKeepsItsPlaceInTheQueue`. Both failed when each queueing took a new arrival again.

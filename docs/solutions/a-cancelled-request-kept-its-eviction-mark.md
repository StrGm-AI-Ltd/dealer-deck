---
title: A cancelled request kept its eviction mark, so a lease was evicted for nobody
date: 2026-12-27
tags: [dealer, scheduler, eviction]
pr: StrGm-AI-Ltd/dealer-deck#590
---
**Symptoms:** found by #558's post-merge review (#572), not seen in use. After a queued request was cancelled, the
eviction that it had started still happened:
1. Session V holds lease L, past its minimum lease time, and streams a long answer.
2. A higher-priority request needs L's room. Dispatch marks L for eviction.
3. The higher-priority request's client leaves, and its request is cancelled.
4. V's answer ends, and the next dispatch evicts L, for nobody. V's model then loads again.

A request that was placed before the eviction, because the room came free another way, left its mark the same way.

**Root cause:** `considerEviction` marked the victim's session, and only the lease's end cleared the mark
(`Session.clearLease`). `cancel` removed the request's reservation, but nothing knew which marks the request had made.

**Fix:**
- A session's mark holds the lease request that made it, the eviction's entry in the history, and the lease state
  that it replaced. It ends with the lease.
- When the request is cancelled or placed, the scheduler clears the marks that it made (`Session.unmarkEvicting`),
  and removes their entries from the history.
- The lease state goes back to what the mark replaced, unless DECK has reported the lease ready since.
- A request that the victim's session queued during the mark takes the lease once the mark is cleared. Dispatch
  doesn't release the lease as if the request switched models. #590's engineer reviewer found that gap in the first
  version of the fix.
- Then the dispatcher thread runs again, so that another request that outranks the victim marks it again.

**Prevention:** the tests. `SchedulerTest` covers a cancel, a placement, a second request and the victim's own queued
request. `SessionTest` covers the mark and the unmark. Each scheduler test failed without its part of the fix.

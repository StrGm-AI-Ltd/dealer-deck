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
- The scheduler records the leases that each lease request marked, with the eviction's entry in the history.
- When the request is cancelled or placed, it clears the marks on the leases that haven't ended
  (`Session.unmarkEvicting`), and removes their entries from the history.
- The lease state goes back to what the mark replaced, unless DECK has reported the lease ready since.
- Then the dispatcher thread runs again, so that another request that outranks the victim marks it again.

**Prevention:** the tests in `SchedulerTest` for a cancel, a placement and a second request, and in `SessionTest` for
the unmark. Each scheduler test failed against the scheduler on main.

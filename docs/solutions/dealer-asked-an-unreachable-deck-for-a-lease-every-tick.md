---
title: DEALER asked an unreachable DECK server for a lease on every tick, and warned each time
date: 2026-12-25
tags: [dealer, scheduler, deck-client, logging, backoff]
pr: StrGm-AI-Ltd/dealer-deck#552
---
**Symptoms:** found during #171's check on the boards (2026-12-19). A chat waited in DEALER's queue while its only DECK
server was down. DEALER logged "Lease on … failed: DECK server at … unreachable" hundreds of times, with no backoff.

**Root cause:** each step on its own was reasonable, but together they made a busy loop:
1. A queued request is dispatched on each tick, every 0.5 s (`dealer.timers.tick-millis`). It's also dispatched
   when a request arrives or ends.
2. `DeckRegistry.acquireLease` called DECK on each dispatch, whatever the last call had found.
3. `Scheduler.dispatch` logged each failed call as a warning. The profile refresh, every second, had already logged
   the outage once.

**Fix:**
- **A wait after a failure.** After a lease call can't reach a server, DEALER waits before its next lease call there.
  The wait is 1 s, then twice as long after each failure, up to 30 s (`dealer.timers.unreachable-backoff-millis` and
  `unreachable-backoff-max-millis`). Until the wait ends, `acquireLease` throws `DeckUnreachableException` without
  calling DECK.
- **A refresh ends the wait.** Suppose a refresh of the server failed, and a later refresh sees the server answer.
  That refresh ends the wait, so a server that comes back gets leases within about a second.
- **One warning per outage.** The refresh or the lease call logs the outage, whichever sees it first. The end is logged
  once too. Dispatch logs each failed or skipped try at debug.

**Prevention:** a loop that retries gets a backoff, and logs when its state changes, not each try. To test it, stop a
real server: a stopped WireMock server refuses the connection, as a stopped DECK does. A WireMock fault isn't the same
failure for a lease call. Spring's `SimpleClientHttpRequest` reads a POST's status only after it writes the body
(spring-web 7.0.9). So a connection that the server drops surfaces later, as Spring's `RestClientException`, which
`DeckClient` doesn't map. That gap is #211's. A stopped WireMock server on a dynamic port comes back on another port,
so the test gives it a fixed free port.

---
title: DEALER kept a request queued after its client had gone
date: 2026-12-26
tags: [dealer, scheduler, chat-relay, tomcat, server-sent-events, queue]
pr: StrGm-AI-Ltd/dealer-deck#558
---
**Symptoms:** found during #171's check on the boards (2026-12-19), with #463. A client gave up on a chat that waited
in DEALER's queue, but DEALER kept the request queued. Later DEALER placed a lease for it, for nobody. Pi gives up
after 300 s of silence and sends the same request again, so the queue held a request for a client that had gone.

**Root cause:**
1. A request waited for its lease on its HTTP thread, before DEALER wrote anything (`ChatService.openChatStream`,
   `Scheduler.awaitPlacement`). Only an interrupt of that thread cancelled the queued request.
2. Tomcat 11.0.30 doesn't tell a request that its client has gone until the server writes. A probe showed it: a thread
   that waited wasn't interrupted, and an async request got no error (the probe on #463).
3. Nothing was written while the request waited, so nothing ever interrupted the thread.

**Fix (D431):** the request waits for its lease inside the response's stream. `ChatService` checks the model, then
hands the relay a way to place the request. The relay's reader places it, while the relay writes a keep-alive comment
every 5 seconds. Once the client has gone, a write fails, the relay interrupts its reader, and
`Scheduler.awaitPlacement` cancels the queued request and logs it. A request still queued when the stream starts
gets no placement headers. A comment names its placement before the answer. `spring.mvc.async.request-timeout` rises
to 105 minutes, because the stream now includes the queue's wait.

**Prevention:**
- `DealerIntegrationTest.aClientThatLeavesWhileQueuedLeavesTheQueue` closes a raw socket after the first keep-alive.
  It checks that the queue no longer holds the request, and that DECK gets no more lease calls for it. With the
  relay's interrupt removed, the test fails.
- `ChatRelayTest` covers a request still queued when the stream starts, a client that leaves while queued, and a
  placement that arrives after the client left.
- A server notices a client that has gone only when it writes. Any wait that a client can't see, and that holds a
  resource, needs a write while it waits.

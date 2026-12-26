---
title: The placement headers named a lease that the answer didn't run on
date: 2026-12-26
tags: [dealer, chat-relay, headers, server-sent-events, lost-lease]
pr: StrGm-AI-Ltd/dealer-deck#554
---
**Symptoms:** found by reading the code while planning #463's second PR (#553). No run showed it. A response's
`X-Dealer-Server` and `X-Dealer-Profile` headers could name a profile that the answer didn't run on. Story EM22 relies
on those headers to show a user whether their work went outside.

**Root cause:** three facts, each right on its own:
1. The relay sets the headers just before its first write (`ChatRelay.relayTo`).
2. The first write can be a keep-alive comment, after 5 seconds of silence. A model can load for up to 11 minutes.
3. If DECK loses the lease during the load, the reader places the request again (#118). The controller's comment said
   that the headers then name the new lease. That held only while nothing had been written.

So after a keep-alive, the headers had gone out with the lost lease's profile, and the answer came from another one.

**Fix:** the reader reports a new placement through the queue that carries DECK's events (`Placed`), ahead of the new
lease's events. If the headers have gone out, the relay writes `: dealer-placement server=<server> profile=<profile>`
before the answer, even for a new lease on the same profile (D431). The controller encodes the comment, since a
service writes no wire format. `dealer.yaml` 0.8.0 documents the comment, and says that the last one counts (D431).

**Prevention:**
- `ChatRelayTest.aMoveToAnotherServerAfterTheHeadersIsNamedInAComment` loses the lease only after the first keep-alive
  has reached the client, so the headers have gone out. The new lease is on an external server, which is EM22's case.
  Five probes broke the fix, and a test caught each one.
- Whatever a response sends "before the first byte" can't change once a byte has gone out. When a later step can change
  what it said, the stream itself has to correct it.

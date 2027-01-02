---
title: Pi's compaction got DEALER's 400, because Pi sends no session id on its summary requests
date: 2027-01-02
tags: [dealer, sessions, pi, api]
pr: StrGm-AI-Ltd/dealer-deck#612
---
**Symptoms:** a live check on #606, with Pi 0.85.1 in RPC mode against DEALER and the stub DECK. Pi's `compact` command
answered "Summarization failed: 400: … Missing or invalid required header X-Session-Id". The session's normal prompts
worked. Pi doesn't retry a failed compaction (`agent-session.js:1868-1889`). So a long session can't go on once its
context is full. That it stops there is an inference from Pi's source; nobody ran a session that far.

**Root cause:** Pi sends the summary request with prompt caching off, and its OpenAI client passes the session id only
as a cache session id (`openai-completions.js:200-201`). So the request carries no `X-Session-Id`. DEALER answered any
request without the header with 400, although v0.6's domain model says that such a request starts a new session
(`Domain-Model-v0.6.md:320`).

**Fix:** a request without `X-Session-Id` opens a session with an id that DEALER makes: `dealer-` and a UUID v7. A
session whose id has that prefix stays inside (D384), even after the session ends. Every chat answer after DEALER
accepts the request returns the session's id in `X-Session-Id` (D435). Sessions idle for 24 hours end, so that
summaries' sessions don't pile up. A count of the requests being placed keeps a waiting request's session.

**Prevention:** `DealerIntegrationTest.aRequestWithoutASessionIdGetsASessionOfItsOwn` sends a request without the
header. #531's list before v0.6 goes onto the boards has a live run
with the owner's Pi through DEALER and the boards. The tests' stubs behave unlike a real agent.

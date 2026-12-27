---
title: Two clients could share one session reference through a slash in a name
date: 2026-12-26
tags: [dealer, sessions]
pr: StrGm-AI-Ltd/dealer-deck#569
---
**Symptoms:** found in #563's owner review, filed as #566. Nothing had broken yet; read from the code, not observed.
Client `team` with session `a/1`, and client `team/a` with session `1`, both got the reference `team/a/1`.

**Root cause:** `SessionRef.of` joined the client's name and the session id with `/`, and neither `ClientName` nor
`SessionId` refuses a `/`. DEALER keys its sessions by that reference (`Scheduler.java:277`), and DECK sees it as one
session.

**Fix:** `SessionRef.of` escapes `%` as `%25` and then `/` as `%2F` in the client's name, so the first `/` always ends
the name. A name with neither keeps its plain reference, so DECK's leases from before an upgrade still match. A name
with a `%` or a `/` gets a new reference at the upgrade, and DECK's acquire, which matches by reference, no longer
finds its old leases. An operator releases those with DECK's `DELETE /leases/{id}`, or restarts DECK. That's read
from `LeaseStore.java:48-66`; no repository configuration has such a name.

**Prevention:** `SessionRefTest`; swapping the two replacements fails it. #155 (v0.7) gives each session an id of
DEALER's own, as the domain model says, which replaces the joined reference.

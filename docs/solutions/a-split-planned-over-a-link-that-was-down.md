---
title: A worker reported its link address while the link was down, so DECK could plan a split that can't start
date: 2026-12-24
tags: [worker, deck-local, placement, link, splits]
pr: StrGm-AI-Ltd/dealer-deck#543, #544
---
**Symptoms:** found during #171's check on the boards (2026-12-19). After a reboot, the direct link between the boards
was down until someone brought it up by hand. Each worker still reported its configured `link.address` in
`GET /status`. So DECK could plan a split whose helper listens on an address that no interface has. That failure wasn't
seen: the link was brought up before a split was tried. A bind to an address that the host doesn't have fails with
`EADDRNOTAVAIL`, and a failed helper ends the split's lease (D416).

**Root cause:** the worker reported a fact from its configuration, not from the host. Nothing checked that the link
address was on an interface that was up. So DECK had no way to tell a board whose link was down from one whose link
was up.

**Fix** (D429):
- **The worker checks the link at each reading.** `GET /status` gives `link.state`. It's `up` while the address is on
  an interface that is up (`NetworkInterface.getByInetAddress`, then `isUp`), and `down` otherwise. The worker logs
  each change.
- **The worker refuses a split's part while its link is down.** That covers a helper, and a main instance with helpers.
  The refusal is a 409 with the code `link_down`. A main instance without helpers still starts.
- **DECK plans splits only over links that are up.** A board whose last reading says `down` gets no part of a split,
  and a profile that only such a split could hold isn't offered. One-board instances still go there.
- **A `link_down` refusal passes, like `model_files_missing` (D422).** It covers a link that went down after the
  reading. DECK ends the split, and moves its lease to a split without that worker, in any part. If none is left, the
  lease fails. DECK keeps no refusal, so the worker takes splits again once its reading says the link is up.

**Prevention:** a worker reports a fact about its host from the host, at each reading, not from its configuration. The
action checks it again when it happens. To test it, change the fact between the reading and the action, as
`FakeWorkerPrograms.takeLinkDownSinceTheReading` does, and check that the action notices. The check proves only this
board's side of the link. The boards' link goes through a switch, so a link that is up doesn't prove that the other
board can be reached.

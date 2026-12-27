---
title: Configuration lists keyed by a name that could repeat
date: 2026-12-26
tags: [dealer, dealer-ui, configuration]
pr: StrGm-AI-Ltd/dealer-deck#568
---
**Symptoms:** #563's review found two more cases of #562's bug. Nothing had broken yet; both are read from the code,
not observed.
- Two entries in `dealer.clients` named `agent-a`, with different keys, would share each other's sessions (#564).
  DEALER keys a session by its client's name and the session id (`Scheduler.java:277`), and the session keeps the
  first client's configuration (`Scheduler.java:179-181`). So the second client's requests would run with the first's
  external routing and priority.
- Two entries in `ui.decks` with one name would hide the first DECK from the dashboard (#565), because
  `DeckClients` keys each client by name.

**Root cause:** each list's entries are kept in a map by name, and nothing checked that each name was its own. The
domain model makes names unique when case is ignored (D306).

**Fix:** `UniqueNames.requireUniqueIgnoringCase` refuses a list with a repeated name, for DEALER's clients and servers
and dealer-ui's DECK servers. `ClientName` and `ServerName` each fold their case, and dealer-ui's DECK name is now a
`ServerName`.

**Prevention:** the tests in `UniqueNamesTest`, `DealerPropertiesTest` and `UiPropertiesTest`. A search for every
configuration list of named entries found only these three.

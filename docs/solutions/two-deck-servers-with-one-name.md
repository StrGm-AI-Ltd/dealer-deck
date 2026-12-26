---
title: Two DECK servers with one name, and DEALER silently kept only the second
date: 2026-12-26
tags: [dealer, configuration]
pr: StrGm-AI-Ltd/dealer-deck#563
---
**Symptoms:** found in #560's domain-model review, filed as #562. Nothing had broken yet. With two entries in
`dealer.servers` named `boards`, DEALER would start and send nothing to the first server. That's read from
`DeckRegistry.java:83`, not observed.

**Root cause:** `DeckRegistry` keeps each server and its client in a map by the server's name (`DeckRegistry.java:83`),
so the second entry replaced the first. `DealerProperties` refused two clients with one key, but it never compared
server names. Names that differ only in case, such as `boards` and `Boards`, passed too, although the model says that
names are unique when case is ignored.

**Fix:** `DealerProperties` refuses two servers whose names are equal when case is ignored, and names both entries.

**Prevention:** `DealerPropertiesTest.twoDeckServersWithOneNameStopDealer`. When the servers move into a table (#156),
a unique index on `lower(name)` keeps the rule. The general problem is a configuration list that the code keys by name,
with nothing that checks each name is unique. #563's review found two more: DEALER's clients (#564) and dealer-ui's
DECK servers (#565).

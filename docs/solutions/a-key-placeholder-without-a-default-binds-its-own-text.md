---
title: A key placeholder without a default binds its own text, which is published
date: 2026-12-23
tags: [configuration, security, spring-boot]
pr: StrGm-AI-Ltd/dealer-deck#526
---
**Symptoms:** every DECK server and DEALER accepted a key that is published in this repository. A deployment that
didn't set a key's variable fell back to the default in `application.yml`, such as `${DECK_STUB_KEY:deck-key-stub}`.
DEALER's clients and their keys were in the same file (#413).

**Root cause:** two facts.
1. The defaults were demo values, kept in the file that every deployment reads.
2. Removing a default isn't enough. When Spring Boot binds a `@ConfigurationProperties` value, it leaves a
   placeholder that it can't resolve as it is. `PropertySourcesPlaceholdersResolver` builds its
   `PropertyPlaceholderHelper` with `ignoreUnresolvablePlaceholders = true` (spring-boot 4.1.3). So
   `api-key: ${DECK_STUB_KEY}` without the variable starts the server with the key `${DECK_STUB_KEY}`, which is
   published too. A test showed it. The first plan had assumed that a missing variable stops the server.

**Fix:** each key reads its variable with an empty default, `${DECK_STUB_KEY:}`. A missing variable then gives an
empty key. The properties records refuse a blank key at startup. That covers:
- `DeckProperties`' key;
- DEALER's metrics key, each client's key, and each DECK key that DEALER sends;
- each key that the DEALER UI sends.

DEALER's clients and DECK servers are empty by default. The demo's keys, clients and servers are in `demo/`, outside
the jars, so no setting on a real deployment can turn them on. `demo.sh` loads them with
`--spring.config.additional-location`, and each keeps its service on 127.0.0.1.

**Prevention:** each module has a test that binds its real `application.yml`, as the server does at startup. Without the
key's variable, the test expects the server not to start. With the demo's file, it expects the demo's keys. A default
that comes back, or a placeholder that loses its empty default, fails that test. Each `application.yml` says why the
empty default must stay. For a new module or a new secret, `checkSecretDefaults` (#529) refuses a value or a default on
any key, password, secret or token in a module's configuration files.

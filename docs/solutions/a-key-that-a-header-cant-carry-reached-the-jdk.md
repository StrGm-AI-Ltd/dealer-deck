---
title: A key that a header can't carry passed DEALER's startup, and the JDK's refusal held the key
date: 2027-01-02
tags: [security, keys, dealer, deck-client, http]
pr: StrGm-AI-Ltd/dealer-deck#610
---
**Symptoms:** found by reading the code, and filed as #599. It wasn't seen on a deployment. A jshell probe on Java
21.0.12.1 showed the JDK's part. Both of its HTTP clients refuse a header value with a line break, and the exception's
message holds the value:
- `HttpURLConnection.setRequestProperty`: "Illegal character(s) in message header value: Bearer probe-key";
- `HttpRequest.Builder.header`: "invalid header value", followed by the quoted value.

**Root cause:** `ApiKey` checked only a key's length. A DECK key or a provider credential with a trailing line break,
from a file for example, passed startup. The first call to DECK then built the `Authorization` header, and the JDK's
exception carried the whole key to whatever logged it.

**Fix:** `ApiKey.isSendable` allows only visible ASCII, from `!` to `~`. `ApiKey`'s constructor and `DeckEndpoint`'s
constructor refuse a value that fails it, at startup, with a message that never holds the value.

**Prevention:** `ApiKeyTest` and `DeckEndpointTest` assert each refusal's exact message. The boards' file keys are
still text: DECK strips them, but a space inside one would pass. #537 gives them a type, which uses the same check.

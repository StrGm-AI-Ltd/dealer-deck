---
title: DECK's client let Spring's exceptions escape when DECK answered outside deck.yaml
date: 2027-01-01
tags: [deck-client, dealer, spring, http]
pr: StrGm-AI-Ltd/dealer-deck#598
---
**Symptoms:** found in #206's review, and filed as #211. A DECK answer outside `deck.yaml` reached DEALER's callers as
Spring's exception or a `NullPointerException`, not as the client's own. A probe with WireMock's faults showed each
case on 2027-01-01:
- a body that doesn't parse, or a lease state that `deck.yaml` doesn't allow: Spring's `RestClientException`;
- a `201` or a `200` without its body: a `NullPointerException` from `requireNonNull`;
- a lease call whose connection DECK drops before it answers: Spring's `RestClientException`;
- random bytes instead of an HTTP answer: `IllegalArgumentException` ("Status code '-1' should be a three-digit
  positive integer");
- a `409` whose body isn't DECK's conflict: Jackson's `StreamReadException`.

**Root cause:** `DeckClient.call` turned only two of Spring's exceptions into its own: `RestClientResponseException`
and `ResourceAccessException`. Spring reports the other failures as a plain `RestClientException`. A POST's dropped
connection is one of them. Spring's `SimpleClientHttpRequest` reads a POST's status only while it reads the answer
(spring-web 7.0.9), so the failure comes late, caused by an `IOException`. The other cases failed outside Spring's
exceptions. They failed in `requireNonNull`, in Spring's check of the status code, and in a parse of the `409` body.

**Fix:**
- `DeckClient.call` catches `RestClientException` last. One caused by an `IOException` is a `DeckConnectionException`,
  so DEALER counts it as an outage (D430, amended for #211). Any other is a `DeckContractException`.
- `call` also turns an `IllegalArgumentException` into a `DeckContractException`. A helper takes each answer's body,
  and another parses the `409`.
- DEALER's `DeckRegistry` turns `DeckContractException` into `DeckContractBrokenException`. A request's lease read
  answers it with a `502` and a warning, or with an error event and a warning once its stream has started. A lease
  call that meets one ends an outage, since DECK answered, and the dispatcher tries the next candidate. A release or an
  eviction that meets one is retried.
- A chat's start doesn't meet one. It uses the JDK's HTTP client, which turns random bytes into a connection failure
  (the same probe).

**Prevention:** `DeckClientTest` has a test for each case above, and `DeckRegistryTest` has one for each of DEALER's
answers. A client whose `call` maps a library's exceptions catches the library's base exception last, so no other
exception of that library can escape. A lease without a required field still reads as a null field, with no error.
#211's next pull request checks the required fields.

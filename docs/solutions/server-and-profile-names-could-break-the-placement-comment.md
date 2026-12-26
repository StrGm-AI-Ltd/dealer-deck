---
title: Server and profile names could break DEALER's placement comment
date: 2026-12-26
tags: [dealer, deck, types, openapi, bean-validation, server-sent-events]
pr: StrGm-AI-Ltd/dealer-deck#560
---
**Symptoms:** found in #554's review, filed as #556. No name broke anything yet. DEALER writes a DECK server's name
and a profile's name unchanged into `X-Dealer-Server`, `X-Dealer-Profile` and `: dealer-placement server=… profile=…`
(D431). A space or an `=` in a name would make the comment ambiguous. A line break would end the comment, and the rest
of the name would become new lines in the stream.

**Root cause:** neither `ServerName` nor `ModelProfileId` checked anything but null, `common.yaml` gave neither schema
a pattern, and DECK's `model_profile.name` was any text. Only operators set these names, so the risk was low.

**Fix (D432):** both records check one shared form, `PlacementNameForm`: 1 to 128 characters from A–Z, a–z, 0–9 and
`. _ : / -`, the first a letter or a digit. `common.yaml` states the form as each schema's `pattern`. DECK's migration
`V5` adds a `CHECK` on `model_profile.name`.

One surprise: OpenAPI Generator copies a schema's `pattern`, `minLength` and `maxLength` onto a query parameter, even
when the parameter's type is a record. `GET /leases?profileId=` then failed with
`HV000030: No validator could be found for constraint 'jakarta.validation.constraints.Pattern'`. DEALER's generated
chat operation had the same gap already: `@Size` on a `SessionId`, and `@Min` and `@Max` on a `Priority`. Four
validators in `types` now check `@Pattern` and `@Size` on a microtype's text, and `@Min` and `@Max` on its number.
Java's service loader registers them in each service that has bean validation.

**Prevention:**
- `PlacementNameFormTest`, the configuration tests of DEALER and DECK, `JooqModelProfileRepositoryTest` and
  `DeckWebIntegrationTest` cover the form at each place a name enters.
- `NameSchemasTest` and `JooqModelProfileRepositoryTest` fail when a copy of the form drifts from the records'.
- `GeneratedConstraintsTest` validates every operation of the generated server interfaces. A constraint without a
  validator fails it with `HV000030`, as DEALER's chat operation and DECK's `listLeases` did without the validators.

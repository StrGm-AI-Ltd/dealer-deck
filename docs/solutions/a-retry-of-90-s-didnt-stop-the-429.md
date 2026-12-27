---
title: A retry of 90 s didn't stop Maven Central's 429
date: 2026-12-27
tags: [ci, gradle, github-actions, maven-central]
pr: StrGm-AI-Ltd/dealer-deck#588
---
**Symptoms:** two CI jobs failed before any test ran (#586):
1. On 2026-12-27 at 18:15, three PRs merged within a minute, and GitHub updated two open branches.
2. About 25 jobs then downloaded Vaadin 25.3.10 at once, by my count from the workflows.
3. One concurrency job's three attempts, 30 s and 60 s apart, each got a 429, the last at 18:17:50 (run 52150911398).
4. PIT's job on another branch failed the same way (run 52150966202).

**Root cause:**
- Every job of a run downloaded the same new files. On a pull request, each job only read the cache, so none could
  save the files for the others.
- Gradle 8.14.4 retries a refused download three times within 3 s
  (`ErrorHandlingModuleComponentRepository.java:246-276` at Gradle's tag v8.14.4). The job's own retry, from
  [the first 429](maven-central-refused-a-burst-of-ci-jobs-with-429.md), waited 90 s more. Neither outlasted the limit.
- Sonatype's [FAQ on 429](https://central.sonatype.org/faq/429-error/) says that "the right answer is not to retry
  harder". It recommends "avoiding repeated downloads from clean or ephemeral environments".

**Fix:**
- CI's first job, "Dependencies", runs `./gradlew downloadDependencies` and saves the cache, on a pull request too.
- The later jobs restore its entry and save none (`cache-read-only: true`). The retry is gone.
- `downloadDependencies` resolves every resolvable configuration. The PIT and jOOQ plugins make theirs consumable too,
  so my first filter, resolvable and not consumable, skipped PIT's.

**Prevention:** the later jobs run Gradle with `--offline`. A file that `downloadDependencies` missed then fails the
job, where online it would be downloaded quietly. That's how #588's probe found PIT's configuration
(run 52159686469: "No cached version available for offline mode").

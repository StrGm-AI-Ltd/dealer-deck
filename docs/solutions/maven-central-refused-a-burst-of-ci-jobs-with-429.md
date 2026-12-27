---
title: Maven Central refused a burst of CI jobs with 429
date: 2026-12-27
tags: [ci, gradle, github-actions, maven-central]
pr: StrGm-AI-Ltd/dealer-deck#582
---
**Symptoms:** on #582's first CI run, one of ten concurrency jobs failed before any test ran (#583). Gradle's error:

```
Could not resolve org.jacoco:org.jacoco.agent:0.8.16.
  Repository MavenRepo is disabled due to earlier error below:
    Failed to list versions for org.jspecify:jspecify.
      Could not HEAD '…/org/jspecify/jspecify/maven-metadata.xml'.
      Received status code 429 from server: Too Many Requests
```

**Root cause:**
1. `io.cucumber:ci-environment:15.1.0` asks for `org.jspecify:jspecify:[1.0.0,2.0.0)`, a range. Only deck-local uses
   Cucumber (`deck-local/build.gradle`).
2. To settle a range, Gradle reads Maven Central's list of versions once its cached list is 24 hours old (Gradle's
   user guide, "Dynamic versions").
3. #582 starts ten jobs at once, beside CI's three others, and one request got 429.
4. After that error, Gradle disabled the repository for the rest of the build, so the next resolution failed too.

**Fix:**
- `concurrencyTest` runs without the JaCoCo agent (`jacoco.enabled = false`), since nothing reads its coverage.
- CI runs four jobs, each testing every tagged module at once, instead of ten jobs of one module each.
- A run that fails to download a dependency tries again, up to three times, after pauses of 30 s and 60 s. #586
  removed this retry, which didn't help (below).

**Prevention:** one job downloads the dependencies, and the other jobs only read its cache (#586). A job that starts
beside many others needs its downloads checked, not only its tests.

**Later, the retry failed (#586):**
1. On 2026-12-27 at 18:15, three PRs merged within a minute, and GitHub updated two open branches.
2. About 25 jobs then downloaded Vaadin 25.3.10 at once, by my count from the workflows.
3. One concurrency job's three attempts, 30 s and 60 s apart, each got a 429, the last at 18:17:50 (run 52150911398).
4. Gradle had also retried each of them, three times within 3 s (`ErrorHandlingModuleComponentRepository.java:246-276`
   at Gradle's tag v8.14.4).

Sonatype's [FAQ on 429](https://central.sonatype.org/faq/429-error/) says that "the right answer is not to retry
harder". It recommends "avoiding repeated downloads from clean or ephemeral environments".

So CI's first job, "Dependencies", runs `./gradlew downloadDependencies` and saves the cache, on a pull request too. The
other jobs restore its entry and save none (`cache-read-only: true`).

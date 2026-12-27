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
- A run that fails to download a dependency tries again, up to three times, after pauses of 30 s and 60 s. #588
  removed this retry, which didn't help ([a retry of 90 s didn't stop the 429](a-retry-of-90-s-didnt-stop-the-429.md)).

**Prevention:** one job downloads the dependencies, and the other jobs only read its cache (#588). A job that starts
beside many others needs its downloads checked, not only its tests.

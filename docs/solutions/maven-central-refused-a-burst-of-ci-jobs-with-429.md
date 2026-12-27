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
1. `io.cucumber:ci-environment:15.1.0` asks for `org.jspecify:jspecify:[1.0.0,2.0.0)`, a range. Only dealer and
   deck-local use Cucumber.
2. To settle a range, Gradle reads Maven Central's list of versions once its cached list is 24 hours old (Gradle's
   user guide, "Dynamic versions").
3. #582 starts ten jobs at once, beside CI's three others, and one request got 429.
4. After that error, Gradle disabled the repository for the rest of the build, so the next resolution failed too.

**Fix:** each concurrency job first resolves its module's dependencies (`testClasses` and `dependencies`), with up to
three attempts and a pause of 30 s, then 60 s. The runs then use the job's own Gradle cache (`ci.yml`, the step
"Resolve the module's dependencies").

**Prevention:** the step itself. A job that starts beside many others should resolve its dependencies once, with
retries, before work that a refused download would fail. A check can't predict Maven Central's limits; the step only
retries. That it covers a real 429 is my inference: no run has shown a retry yet.

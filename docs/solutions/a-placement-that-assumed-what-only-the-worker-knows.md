---
title: A split's main part was placed on a board that didn't have the model's files
date: 2026-12-21
tags: [deck-local, placement, workers, model-files]
pr: StrGm-AI-Ltd/dealer-deck#466, #470, #486, #488, #489
---
**Symptoms:** on the boards, before #171's check, Qwen4-35B-A3B's files were on board 2 only. DECK split the model over
both boards and put the main part on the board with the most free memory. When that was board 1, its `llama-server`
couldn't open the model, the start failed, and the whole instance and its lease failed with it (#460).

**Root cause:** placement depended on a fact that only the worker knew. A main part reads the model's files from its own
disk, but DECK assumed any worker running the engine could take any part of any profile. Nothing told DECK which board
held which files, and nothing checked before the start. The worker's refusal then went through DECK's refusal path,
which kept the board out of the whole profile, helper parts included, though it could still help.

**Fix,** over five PRs:
- **The worker reports what only it knows.** `GET /models` gives each configured model's file state (#466), and
  `GET /status` gives the engines it runs (#470). A main start without its files gets a 409 with a code of its own,
  which DECK doesn't treat as a refusal (D422).
- **DECK places by the reports** (#486). A one-worker instance or a split's main part goes only on a worker holding the
  files, and every part only on a worker whose report runs the engine. The offer follows the same rules. A model one
  worker could hold alone is never split, since a split slows every token while a copy costs once (D419, amended).
- **The checks happen at the start too** (#488, #489). A main start reads its worker's models again in its turn. A
  409 that still comes moves the lease to another worker, or to another split in which that worker may still help
  (D425). The workers tried stay out of the lease's MAIN part, so the lease ends when none is left. A refusal keeps a
  worker out only of the role it refused (D424).
- **A refused part isn't stopped** (#489's review). A worker refuses a start, with a 400 or a 409
  `model_files_missing`, before it launches anything. DECK had still asked that worker to stop the part. If the worker
  didn't answer, the instance stayed stopping and held the board's memory, and on two boards a split lease failed.
  Its record isn't marked stopping either: when the refused part is the instance's only part, nothing of it ran, so
  the record goes from STARTING to STOPPED at once, as the domain model's "fails" arrow says.

**Prevention:** when a decision depends on a fact that a remote component owns (files on its disk, the engines it runs,
its free memory), the component reports the fact, the decider reads it before deciding, and the action checks it again
at the moment it happens. A declared or assumed copy of such a fact goes stale with nothing to tell the decider. To test
it, make the fact change between the reading and the action, as `FakeWorkerPrograms.loseModelFilesSinceTheReport` does,
and check that the action notices.

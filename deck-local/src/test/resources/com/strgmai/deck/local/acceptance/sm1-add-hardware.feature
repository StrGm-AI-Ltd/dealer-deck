# SM1 (#151), its acceptance test (#320): what v0.6 delivers of it.
Feature: SM1. Add hardware of our own
  As a server manager, I want to add hardware of our own,
  so that there's more capacity and nobody has to change anything.

  In v0.6 a worker is added by a deployment migration. DECK takes it in the next
  time it reconciles with its workers: when it starts, and then on its timer.

  Background:
    Given the LOCAL DECK server has worker "board-1", with 14 GiB, which runs llama.cpp
    And it offers profile "boards/qwen3-8b", which needs 6 GiB on llama.cpp

  Scenario: A model runs on a board and answers
    When a session takes a lease on "boards/qwen3-8b"
    Then DECK starts an instance of the model on "board-1"
    And the lease is ready once the instance runs
    And a chat on the lease is answered by the instance's inference server

  Scenario: A board the deployment adds takes leases, with nothing else changed
    Given two sessions hold leases on "boards/qwen3-8b", which fill "board-1"
    And a third session's lease on "boards/qwen3-8b" is refused, as no worker has room for it
    When the deployment adds worker "board-2", with 14 GiB, which runs llama.cpp
    And DECK reconciles with its workers
    Then the third session's lease on "boards/qwen3-8b" starts its instance on "board-2"
    And "boards/qwen3-8b" is offered as before, so no client has to change

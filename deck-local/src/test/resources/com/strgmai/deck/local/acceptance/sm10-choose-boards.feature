# SM10 (#151), its acceptance test (#329): what #171 delivers of it, a model split across boards included.
@two-boards
Feature: SM10. Have DECK choose which boards run a model
  As a server manager, I want to have DECK choose which boards run a model, several on one board or one across several,
  so that I only need to say how much memory it needs.

  DECK spreads a model's instances over its boards, so that two models rarely share a board's GPU, and puts several on
  one board when only that board has room. A model no board can hold alone is split across boards: its main part runs on
  one, and uses helper parts on the others. The main part reads the model's files, so it runs on a board that holds
  them; a helper gets its share over the link. A board whose link is down takes no part in a split, though it still runs
  a model alone. Before it starts anything on a board, it checks the board's real free memory, its models and its link,
  as well as its own records.

  Background:
    Given the LOCAL DECK server has workers "board-1" and "board-2", each with 14 GiB, which run llama.cpp
    And it offers profile "boards/qwen3-8b", which needs 6 GiB on llama.cpp

  Scenario: Instances are spread over the boards
    When two sessions take leases on "boards/qwen3-8b"
    Then both leases are ready, with an instance on "board-1" and one on "board-2"

  Scenario: Several instances share a board when only it has room
    Given "board-2" reads no memory free
    When two sessions take leases on "boards/qwen3-8b"
    Then both leases are ready, with both instances on "board-1"

  Scenario: A board fuller than DECK's records gets no instance it can't hold
    Given "board-1" reads only 4 GiB free, although DECK's records give it room
    When a session takes a lease on "boards/qwen3-8b"
    Then DECK starts an instance of the model on "board-2"
    And the lease is ready once the instance runs
    And DECK starts nothing on "board-1"

  Scenario: A model no board can hold alone is split across the boards
    Given it offers profile "boards/qwen3-8b-128k", which needs 20 GiB on llama.cpp
    When a session takes a lease on "boards/qwen3-8b-128k"
    Then DECK starts the model's main part on "board-1", which uses its helper part on "board-2"
    And the lease is ready once the instance runs
    And a chat on the lease is answered by the instance's inference server

  Scenario: A split's main part runs on the board that holds the model's files
    Given it offers profile "boards/qwen3-8b-128k", which needs 20 GiB on llama.cpp
    And only "board-2" holds the model's files
    When a session takes a lease on "boards/qwen3-8b-128k"
    Then DECK starts the model's main part on "board-2", which uses its helper part on "board-1"
    And the lease is ready once the instance runs

  Scenario: A board whose link is down runs only instances on one board
    Given it offers profile "boards/qwen3-8b-128k", which needs 20 GiB on llama.cpp
    And the last reading of "board-2" says its link is down
    When a session asks for a lease on "boards/qwen3-8b-128k"
    Then DECK refuses the lease, naming "board-2", and still offers "boards/qwen3-8b-128k"
    When two sessions take leases on "boards/qwen3-8b"
    Then both leases are ready, with an instance on "board-1" and one on "board-2"

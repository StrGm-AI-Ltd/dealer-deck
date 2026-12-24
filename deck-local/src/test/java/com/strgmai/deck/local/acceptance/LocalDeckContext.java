package com.strgmai.deck.local.acceptance;

import com.strgmai.deck.local.DeckLocalApplication;
import com.strgmai.deck.repository.TestDatabase;
import com.strgmai.deck.repository.TestDatabaseConfiguration;
import io.cucumber.spring.CucumberContextConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The LOCAL DECK server the scenarios run against: the whole server, over HTTP, on a real PostgreSQL, whose deployment
 * has one worker, "board-1", a stand-in board, and two profiles of one model: one it can run, and one with a larger
 * context that only a split across two boards can hold. Reconciliation runs when a scenario says so.
 */
@CucumberContextConfiguration
@SpringBootTest(
        classes = DeckLocalApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "deck.server-name=boards",
                "deck.api-key=" + LocalDeckContext.DECK_KEY,
                "deck.local.readiness-interval=20ms",
                "deck.local.load-timeout=10s",
                "deck.local.reconcile-interval=1h"
        }
)
@Import(TestDatabaseConfiguration.class)
public class LocalDeckContext {
    static final String DECK_KEY = "deck-key-of-at-least-32-characters";
    static final long GIB = 1L << 30;

    /**
     * The deployment's migrations, written once board-1 has an address. The shared database is emptied first, before
     * this context's migrations run, as another context's test may have left rows in it.
     */
    @DynamicPropertySource
    static void theDeploymentHasBoardOne(final DynamicPropertyRegistry registry) throws IOException {
        TestDatabase.reset();
        final var deployment = StandInBoards.DEPLOYMENT;
        Files.writeString(
                deployment.resolve("V1__deck_settings.sql"),
                "INSERT INTO deck.deck_settings (server_type, currency) VALUES ('LOCAL', 'USD');\n"
        );
        Files.writeString(deployment.resolve("V2__board_1.sql"), """
                INSERT INTO deck.model_definition (id, name) VALUES ('019b0c30-0000-7000-8000-000000000501', 'Qwen3-8B');
                INSERT INTO deck.model_profile (id, name, model_definition_id, context_window, capabilities, upstream_model_name, engine, memory_bytes)
                VALUES ('019b0c30-0001-7000-8000-000000000501', 'boards/qwen3-8b', '019b0c30-0000-7000-8000-000000000501',
                        32768, '{}', 'qwen3-8b', 'LLAMA_CPP', %s),
                       ('019b0c30-0001-7000-8000-000000000502', 'boards/qwen3-8b-128k', '019b0c30-0000-7000-8000-000000000501',
                        131072, '{}', 'qwen3-8b', 'LLAMA_CPP', %s);
                INSERT INTO deck.profile_price (model_profile_id, valid_from, input_per_million, cached_input_per_million, output_per_million)
                SELECT id, timestamptz '2026-01-01 00:00:00+00', 0, 0, 0 FROM deck.model_profile;
                %s
                """.formatted(6 * GIB, 20 * GIB, workerMigration("board-1", "019b1a2c-3d4e-7f50-8a61-72b3c4d5e601", 14)));
        registry.add("deck.deployment-migrations.locations", () -> "filesystem:" + deployment);
    }

    /** The SQL a deployment migration adds a worker with: its program's address and key, its memory, and llama.cpp. */
    static String workerMigration(
            final String workerName,
            final String workerId,
            final int memoryGib
    ) {
        return """
                INSERT INTO deck.worker (id, name, address, key_ref, memory_bytes)
                VALUES ('%s', '%s', '%s', '%s', %s);
                INSERT INTO deck.worker_engine (worker_id, engine, key_ref)
                VALUES ('%s', 'LLAMA_CPP', '%s');
                """.formatted(
                workerId,
                workerName,
                StandInBoards.board(workerName).workerAddress(),
                StandInBoards.workerKeyFile(workerName),
                memoryGib * GIB,
                workerId,
                StandInBoards.inferenceKeyFile(workerName)
        );
    }
}

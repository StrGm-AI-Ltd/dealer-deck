package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.MODEL_DEFINITION;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.deck.jooq.Tables.WORKER;

import com.strgmai.deck.service.ModelInstanceRepository;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;

/** The database's repository keeps the rules for model instances that the services' fake keeps too. */
class JooqModelInstanceRepositoryContractTest extends ModelInstanceRepositoryContract {
    private static final UUID DEFINITION_ID = UUID.fromString(
            "019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f"
    );
    private static final long GIB = 1L << 30;

    private final ModelInstanceRepository repository = new JooqModelInstanceRepository(
            TestDatabase.dslContext()
    );

    @BeforeEach
    void startWithItsProfileAndWorker() {
        TestDatabase.reset();
        final var dslContext = TestDatabase.dslContext();
        dslContext.insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, DEFINITION_ID)
                .set(MODEL_DEFINITION.NAME, "Qwen4-35B-A3B")
                .execute();
        dslContext.insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, PROFILE_ID.value())
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, DEFINITION_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, 65536)
                .set(MODEL_PROFILE.CAPABILITIES, new String[] {"CODING"})
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, "qwen4-35b-a3b")
                .set(MODEL_PROFILE.ENGINE, "LLAMA_CPP")
                .set(MODEL_PROFILE.MEMORY_BYTES, 22 * GIB)
                .execute();
        dslContext.insertInto(WORKER)
                .set(WORKER.ID, BOARD_1.value())
                .set(WORKER.NAME, "board-1")
                .set(WORKER.ADDRESS, "http://192.0.2.11:8083")
                .set(WORKER.KEY_REF, "/etc/deck/board-1.key")
                .set(WORKER.MEMORY_BYTES, 14 * GIB)
                .execute();
    }

    @Override
    ModelInstanceRepository repository() {
        return repository;
    }
}

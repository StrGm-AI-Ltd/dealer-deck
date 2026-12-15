package com.strgmai.worker.controller;

import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceHelper;
import com.strgmai.worker.api.model.InstanceStart;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** worker.yaml's rules for a start request, which the worker checks itself: each broken rule names its field. */
class InstanceStartChecksTest {
    private static final WorkerModelName QWEN = new WorkerModelName("qwen4-35b-a3b");

    private static InstanceStart splitMain() {
        return new InstanceStart(MAIN, QWEN).contextWindow(65536).share(0.55)
                .helpers(List.of(new InstanceHelper(new InferenceServerAddress("10.0.0.2:50100"), 0.45)));
    }

    private static void assertRefused(final InstanceStart instanceStart, final String param) {
        assertThatThrownBy(() -> InstanceStartChecks.checked(instanceStart))
                .isInstanceOfSatisfying(InvalidInstanceStartException.class, refusal -> assertThat(refusal.param()).isEqualTo(param))
                .hasMessageStartingWith("Invalid request body: " + param + " ");
    }

    @Test
    void aRequestThatMeetsTheRulesPassesUnchanged() {
        final var instanceStart = splitMain();

        assertThat(InstanceStartChecks.checked(instanceStart)).isSameAs(instanceStart);
        assertThat(
                InstanceStartChecks.checked(
                        new InstanceStart(HELPER, QWEN).share(1.0).helpers(null)
                )
        )
                .isNotNull();
    }

    @Test
    void eachBrokenRuleNamesItsField() {
        assertRefused(new InstanceStart().model(QWEN), "role");
        assertRefused(new InstanceStart().role(MAIN), "model");
        assertRefused(splitMain().contextWindow(0), "contextWindow");
        assertRefused(splitMain().share(0.0), "share");
        assertRefused(splitMain().share(1.01), "share");
        assertRefused(splitMain().helpers(List.of(new InstanceHelper().share(0.45))), "helpers");
        assertRefused(
                splitMain()
                        .helpers(
                                List.of(
                                        new InstanceHelper(
                                                new InferenceServerAddress("10.0.0.2:50100"),
                                                0.0
                                        )
                                )
                        ),
                "helpers"
        );
    }
}

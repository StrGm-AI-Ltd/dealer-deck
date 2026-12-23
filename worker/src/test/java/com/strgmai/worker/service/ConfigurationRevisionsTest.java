package com.strgmai.worker.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.model.ModelFile;
import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A worker's configuration revision follows exactly the settings that its starts depend on. The same settings always
 * give the same revision, and a change to any of them gives another (D426).
 */
class ConfigurationRevisionsTest {
    private static final WorkerModelName QWEN_8B = new WorkerModelName("qwen3-8b");
    private static final WorkerModelName QWEN_35B = new WorkerModelName("qwen4-35b-a3b");
    private static final List<String> JINJA = List.of("--jinja");
    private static final WorkerModel QWEN_8B_MODEL = model("qwen3-8b.gguf", 32768, JINJA);
    private static final WorkerModel QWEN_35B_MODEL = model(
            "qwen4-35b-a3b.gguf",
            65536,
            List.of("-np", "1")
    );
    private static final List<String> HELPER_ARGS = List.of("-c");

    @Test
    void theSameSettingsGiveTheSameRevisionWhateverTheModelsOrder() {
        final var oneOrder = new LinkedHashMap<WorkerModelName, WorkerModel>();
        oneOrder.put(QWEN_8B, QWEN_8B_MODEL);
        oneOrder.put(QWEN_35B, QWEN_35B_MODEL);
        final var otherOrder = new LinkedHashMap<WorkerModelName, WorkerModel>();
        otherOrder.put(QWEN_35B, QWEN_35B_MODEL);
        otherOrder.put(QWEN_8B, QWEN_8B_MODEL);

        assertThat(ConfigurationRevisions.revisionOf(oneOrder, HELPER_ARGS))
                .isEqualTo(ConfigurationRevisions.revisionOf(otherOrder, HELPER_ARGS))
                .isEqualTo(ConfigurationRevisions.revisionOf(
                        Map.copyOf(oneOrder),
                        List.copyOf(HELPER_ARGS)
                ));
    }

    /** Each setting that a start's refusal can depend on changes the revision. */
    @Test
    void aChangeToAnySettingThatAStartDependsOnGivesAnotherRevision() {
        final var revision = revisionOf(QWEN_8B_MODEL);

        assertThat(List.of(
                revisionOf(model("qwen3-8b.gguf", 65536, JINJA)),
                revisionOf(model("qwen3-8b-q8.gguf", 32768, JINJA)),
                revisionOf(model("qwen3-8b.gguf", 32768, List.of())),
                ConfigurationRevisions.revisionOf(
                        Map.of(QWEN_8B, QWEN_8B_MODEL, QWEN_35B, QWEN_35B_MODEL),
                        HELPER_ARGS
                ),
                ConfigurationRevisions.revisionOf(Map.of(), HELPER_ARGS),
                ConfigurationRevisions.revisionOf(Map.of(QWEN_8B, QWEN_8B_MODEL), List.of())
        )).doesNotContain(revision).doesNotHaveDuplicates();
    }

    /**
     * Every setting of a configured model is in the revision: a model that differs in any one component gives another
     * revision. Suppose a later change adds a component, such as an engine under #204. This test then fails until the
     * revision covers it, or until the test says why it stays out.
     */
    @Test
    void everyComponentOfAConfiguredModelIsInTheRevision() throws ReflectiveOperationException {
        final var components = WorkerModel.class.getRecordComponents();
        final var constructor = WorkerModel.class.getDeclaredConstructor(
                Arrays.stream(components)
                        .map(RecordComponent::getType)
                        .toArray(Class<?>[]::new)
        );
        for (final var changed : components) {
            final var arguments = new Object[components.length];
            for (var componentIndex = 0; componentIndex < components.length; componentIndex++) {
                final var component = components[componentIndex];
                final var value = component.getAccessor().invoke(QWEN_8B_MODEL);
                arguments[componentIndex] = component == changed
                        ? anotherValue(component, value)
                        : value;
            }
            assertThat(revisionOf(constructor.newInstance(arguments)))
                    .as("a model that differs only in %s", changed.getName())
                    .isNotEqualTo(revisionOf(QWEN_8B_MODEL));
        }
    }

    /** A value of {@code component}'s type other than {@code value}; a type this test doesn't know fails it. */
    private static Object anotherValue(final RecordComponent component, final Object value) {
        return switch (value) {
            case ModelFile file -> new ModelFile(
                    file.value().resolveSibling("other-" + file.value().getFileName())
            );
            case Integer number -> number + 1;
            case List<?> list -> Stream.concat(list.stream(), Stream.of("--other")).toList();
            default -> throw new AssertionError(
                    "WorkerModel.%s is a %s: say how to change it here, and put it in the revision"
                            .formatted(component.getName(), component.getType().getSimpleName())
            );
        };
    }

    /** Each value goes after its length, so values that split differently don't give the same text. */
    @Test
    void argumentsThatSplitDifferentlyGiveDifferentRevisions() {
        assertThat(ConfigurationRevisions.revisionOf(Map.of(), List.of("-c", "-v")))
                .isNotEqualTo(ConfigurationRevisions.revisionOf(Map.of(), List.of("-c -v")))
                .isNotEqualTo(ConfigurationRevisions.revisionOf(Map.of(), List.of("-c", "", "-v")));
    }

    /** The revision of a worker that runs only {@code qwenModel}, as {@code qwen3-8b}, with {@code -c} for helpers. */
    private static ConfigurationRevision revisionOf(final WorkerModel qwenModel) {
        return ConfigurationRevisions.revisionOf(Map.of(QWEN_8B, qwenModel), HELPER_ARGS);
    }

    private static WorkerModel model(
            final String fileName,
            final int maxContextWindow,
            final List<String> mainArgs
    ) {
        return new WorkerModel(
                new ModelFile(Path.of("/models", fileName)),
                maxContextWindow,
                mainArgs
        );
    }
}

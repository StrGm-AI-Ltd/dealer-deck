package com.strgmai.worker.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.worker.WorkerFixtures;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** A worker without its key doesn't start: an open worker API would let anyone run its models. */
@ExtendWith(OutputCaptureExtension.class)
class WorkerKeyFilterTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    private Path directory;

    /**
     * A refused call is a warning that an operator sees. The warning says where the call came from, but never the key
     * that the call presented.
     */
    @Test
    void aRefusedCallIsLoggedWithoutTheKey(final CapturedOutput output) throws Exception {
        Files.writeString(directory.resolve("worker.key"), "the-worker-key");
        final var filter = new WorkerKeyFilter(WorkerFixtures.properties(directory), JSON);
        final var request = new MockHttpServletRequest("GET", "/instances");
        request.addHeader("Authorization", "Bearer a-guessed-key");
        final var response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(output.getOut())
                .contains("WARN")
                .contains("Refused GET /instances")
                .contains("a wrong worker key")
                .doesNotContain("a-guessed-key")
                .doesNotContain("the-worker-key");
    }

    @Test
    void aMissingOrEmptyKeyFileStopsTheWorker() throws IOException {
        assertThatThrownBy(() -> new WorkerKeyFilter(WorkerFixtures.properties(directory), JSON))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("worker.key");

        Files.writeString(directory.resolve("worker.key"), "  \n");
        assertThatThrownBy(() -> new WorkerKeyFilter(WorkerFixtures.properties(directory), JSON))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is empty");
    }
}

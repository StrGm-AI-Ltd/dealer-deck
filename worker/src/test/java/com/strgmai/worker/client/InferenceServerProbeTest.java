package com.strgmai.worker.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.WorkerFixtures;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

/**
 * A main instance is ready once llama-server answers /health with 200. A helper is ready once rpc-server accepts a
 * connection.
 */
class InferenceServerProbeTest {
    private static final IpAddress LOCALHOST = new IpAddress("127.0.0.1");

    @RegisterExtension
    static final WireMockExtension LLAMA_SERVER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    private Path directory;

    private InferenceServerProbe probe() {
        return new InferenceServerProbe(WorkerFixtures.properties(directory));
    }

    private static int closedPort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void aMainInstanceIsReadyOnceItsHealthIsOk() throws IOException {
        LLAMA_SERVER.stubFor(get("/health").willReturn(aResponse().withStatus(503)));
        assertThat(probe().isReady(MAIN, LOCALHOST, LLAMA_SERVER.getPort())).isFalse();

        LLAMA_SERVER.stubFor(
                get("/health")
                        .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"ok\"}"))
        );
        assertThat(probe().isReady(MAIN, LOCALHOST, LLAMA_SERVER.getPort())).isTrue();

        assertThat(probe().isReady(MAIN, LOCALHOST, closedPort())).isFalse();
    }

    @Test
    void aHelperIsReadyOnceItAcceptsAConnection() throws IOException {
        try (var rpcServer = new ServerSocket(0)) {
            assertThat(probe().isReady(HELPER, LOCALHOST, rpcServer.getLocalPort())).isTrue();
        }
        assertThat(probe().isReady(HELPER, LOCALHOST, closedPort())).isFalse();
    }
}

package com.strgmai.worker;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/**
 * Stand-ins for llama.cpp's servers, as scripts in a directory: each records its arguments and its library path in
 * {@code <name>-<port>.args}, then listens on its port. The fake {@code llama-server} answers {@code /health} with 200;
 * the fake {@code rpc-server} accepts connections.
 *
 * <p>Each fake takes its own path as an argument. So its command line names its server and port, as a real server's
 * command line does. The tests find each fake by its directory.
 *
 * <p>Each fake ends when the JVM that started it ends. So no server is left behind when a test is killed midway, for
 * example by PIT's timeout. The fakes need Python 3.
 */
public final class FakeLlamaCpp {
    private static final String RECORD_ARGUMENTS = """
            #!/bin/sh
            port=""
            previous=""
            for argument in "$@"; do
              if [ "$previous" = "--port" ]; then port="$argument"; fi
              previous="$argument"
            done
            printf '%s\\n' "$*" "LD_LIBRARY_PATH=$LD_LIBRARY_PATH" > "$(dirname "$0")/$(basename "$0")-$port.args"
            """;
    /** Ends the fake once the process that started it has gone. */
    private static final String END_WITH_PARENT = """
            import os, threading, time
            def end_with_parent(parent=os.getppid()):
                while os.getppid() == parent:
                    time.sleep(1)
                os._exit(0)
            threading.Thread(target=end_with_parent, daemon=True).start()
            """;
    private static final String LLAMA_SERVER = """
            %s\
            exec python3 -c '
            %s\
            import http.server, sys
            class Health(http.server.BaseHTTPRequestHandler):
                def do_GET(self):
                    self.send_response(200 if self.path == "/health" else 404)
                    self.end_headers()
                    self.wfile.write(b"{}")
                def log_message(self, *arguments):
                    pass
            http.server.HTTPServer(("127.0.0.1", int(sys.argv[1])), Health).serve_forever()
            ' "$port" "$0"
            """.formatted(RECORD_ARGUMENTS, END_WITH_PARENT);
    private static final String RPC_SERVER = """
            %s\
            exec python3 -c '
            %s\
            import socket, sys
            listener = socket.socket()
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind(("127.0.0.1", int(sys.argv[1])))
            listener.listen()
            while True:
                connection, _ = listener.accept()
                connection.close()
            ' "$port" "$0"
            """.formatted(RECORD_ARGUMENTS, END_WITH_PARENT);
    /** Where the scan for free ports starts: above the ports the system hands out for its own connections. */
    private static final int FIRST_CANDIDATE_PORT = 20_000;

    private FakeLlamaCpp() {}

    /** Writes the fake {@code llama-server} and {@code rpc-server} into {@code directory}. */
    public static void writeInto(final Path directory) {
        write(directory.resolve("llama-server"), LLAMA_SERVER);
        write(directory.resolve("rpc-server"), RPC_SERVER);
    }

    /** What the fake server {@code name} on {@code port} was started with: its arguments, then its library path. */
    public static String arguments(final Path directory, final String name, final int port) {
        try {
            return Files.readString(directory.resolve(name + "-" + port + ".args"));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /** The first of {@code count} consecutive ports that are all free now. */
    public static int freePorts(final int count) {
        return IntStream.iterate(FIRST_CANDIDATE_PORT, port -> port + count)
                .filter(first -> IntStream.range(first, first + count).allMatch(FakeLlamaCpp::isFree))
                .findFirst()
                .orElseThrow();
    }

    /**
     * Free on every interface and on the loopback one, where the fakes listen. On macOS, a bind on every interface can
     * succeed while the loopback one fails.
     */
    private static boolean isFree(final int port) {
        return canBind(port, InetAddress.getLoopbackAddress()) && canBind(port, null);
    }

    /** Whether {@code port} can be bound on {@code address}, or on every interface when it's null. */
    private static boolean canBind(final int port, final @Nullable InetAddress address) {
        try (var socket = new ServerSocket(port, 1, address)) {
            return socket.getLocalPort() == port;
        } catch (IOException exception) {
            // taken: the scan moves on
            return false;
        }
    }

    private static void write(final Path script, final String text) {
        try {
            Files.writeString(script, text, UTF_8);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}

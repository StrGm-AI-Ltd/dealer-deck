package com.strgmai.api.contract;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.OpenApiInteractionValidator.SpecSource;
import com.atlassian.oai.validator.model.Request.Method;
import com.atlassian.oai.validator.model.SimpleRequest;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.MessageResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import com.atlassian.oai.validator.schema.SchemaValidator;
import com.atlassian.oai.validator.util.OpenApiLoader;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.PathItem.HttpMethod;
import io.swagger.v3.parser.core.models.ParseOptions;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The contract tests: a request or a response that the OpenAPI document doesn't allow fails the test. The documents are
 * the contract between DEALER, DECK and their clients (§15.2), so the code can't drift from what the documents promise.
 * A streamed response is checked event by event. Each chunk is checked against the stream's schema. An error event is
 * checked against the error body that the documents give their 502 responses (#116).
 */
public final class ApiContract {
    private static final Path DOCUMENTS = copyOfTheDocuments();
    public static final ApiContract DEALER = new ApiContract("dealer.yaml");
    public static final ApiContract DECK = new ApiContract("deck.yaml");
    public static final ApiContract WORKER = new ApiContract("worker.yaml");

    private static final String EVENT_STREAM = "text/event-stream";
    private static final String JSON = "application/json";
    private static final String DATA_LINE_PREFIX = "data:";
    private static final String DONE = "[DONE]";
    /** The status whose documented body an error event carries. */
    private static final int ERROR_EVENT_STATUS = 502;

    private final String document;
    private final OpenApiInteractionValidator validator;
    /** The document's model, to check each event of a stream against the stream's documented schema. */
    private final OpenAPI api;
    private final SchemaValidator schemaValidator;

    private ApiContract(final String document) {
        this.document = document;
        final var documentUrl = DOCUMENTS.resolve(document).toUri().toString();
        this.validator = OpenApiInteractionValidator.createForSpecificationUrl(documentUrl).build();
        final var parseOptions = new ParseOptions();
        parseOptions.setResolve(true);
        this.api = new OpenApiLoader()
                .loadApi(SpecSource.specUrl(documentUrl), List.of(), parseOptions);
        this.schemaValidator = new SchemaValidator(api, new MessageResolver());
    }

    /**
     * The documents, copied out of the api jar. The documents reference {@code common.yaml}, and the validator resolves
     * it relative to a file, not to an entry in a jar.
     */
    private static Path copyOfTheDocuments() {
        try {
            final var directory = Files.createTempDirectory("openapi");
            for (final var name : List.of("common.yaml", "dealer.yaml", "deck.yaml", "worker.yaml")) {
                try (var documentStream = requireNonNull(ApiContract.class.getResourceAsStream("/static/openapi/" + name), name + " isn't on the classpath")) {
                    Files.copy(documentStream, directory.resolve(name));
                }
            }
            return directory;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * An operation that a document has: its method, and its path as a template, such as
     * {@code /instances/{instanceId}}.
     */
    public record Operation(HttpMethod method, String pathTemplate) {}

    /** Every operation that the document has, in its order. */
    public List<Operation> operations() {
        return api.getPaths().entrySet().stream()
                .flatMap(ApiContract::operationsOf)
                .toList();
    }

    /** The operations on one path of the document: {@code pathEntry} is its template and its item. */
    private static Stream<Operation> operationsOf(final Map.Entry<String, PathItem> pathEntry) {
        return pathEntry.getValue().readOperationsMap().keySet().stream()
                .map(method -> new Operation(method, pathEntry.getKey()));
    }

    /** Fails when the document doesn't allow the request. */
    public void assertRequest(
            final String method,
            final String path,
            final Map<String, String> headers,
            final @Nullable String body
    ) {
        final var request = new SimpleRequest.Builder(Method.valueOf(method), pathOnly(path));
        queryOf(path).forEach(request::withQueryParam);
        headers.forEach(request::withHeader);
        if (body != null) {
            request.withBody(body);
        }
        assertValid(
                "request %s %s".formatted(method, path),
                validator.validateRequest(request.build())
        );
    }

    /** Fails when the document doesn't allow the response to the request. */
    public void assertResponse(
            final String method,
            final String path,
            final int status,
            final @Nullable String contentType,
            final @Nullable String body
    ) {
        if (contentType != null && contentType.startsWith(EVENT_STREAM)) {
            assertStream(method, path, status, body == null ? "" : body);
            return;
        }
        assertValid(
                "response %s to %s %s".formatted(status, method, path),
                validator.validateResponse(
                        pathOnly(path),
                        Method.valueOf(method),
                        response(status, contentType, body)
                )
        );
    }

    /**
     * A stream of events, as the documents promise it. Each chunk matches the stream's documented schema, and an error
     * event carries the documented error body. The stream ends with {@code [DONE]} or an error event.
     */
    private void assertStream(
            final String method,
            final String path,
            final int status,
            final String stream
    ) {
        final var events = eventData(stream);
        final var what = "stream of the response to %s %s".formatted(method, path);
        if (events.isEmpty() || !(events.getLast().equals(DONE) || isError(events.getLast()))) {
            throw new AssertionError(
                    "The %s breaks %s: it must end with [DONE] or an error event, but ends with %s"
                            .formatted(
                                    what,
                                    document,
                                    events.isEmpty() ? "nothing" : events.getLast()
                            )
            );
        }
        final var eventSchema = api.getPaths()
                .get(pathOnly(path))
                .readOperationsMap()
                .get(HttpMethod.valueOf(method))
                .getResponses()
                .get(String.valueOf(status))
                .getContent()
                .get(EVENT_STREAM)
                .getSchema();
        events.forEach(eventData -> {
            if (isError(eventData)) {
                assertResponse(method, path, ERROR_EVENT_STATUS, JSON, eventData);
            } else if (!eventData.equals(DONE)) {
                assertValid(
                        "event %s of the %s".formatted(eventData, what),
                        schemaValidator.validate(eventData, eventSchema, "response.body")
                );
            }
        });
    }

    private static boolean isError(final String eventData) {
        return eventData.matches("(?s)\\{\\s*\"error\"\\s*:.*");
    }

    private static SimpleResponse response(
            final int status,
            final @Nullable String contentType,
            final @Nullable String body
    ) {
        final var response = SimpleResponse.Builder.status(status);
        if (contentType != null) {
            response.withContentType(contentType);
        }
        if (body != null) {
            response.withBody(body);
        }
        return response.build();
    }

    /** The data of each event in a stream, its data lines joined. */
    private static List<String> eventData(final String stream) {
        return Arrays.stream(stream.split("\n\n"))
                .map(event -> event.lines()
                        .filter(line -> line.startsWith(DATA_LINE_PREFIX))
                        .map(line -> line.substring(DATA_LINE_PREFIX.length()).trim())
                        .collect(joining("\n")))
                .filter(eventData -> !eventData.isEmpty())
                .toList();
    }

    private void assertValid(final String what, final ValidationReport report) {
        if (report.hasErrors()) {
            final var errorLines = report.getMessages().stream()
                    .filter(message -> message.getLevel() == ValidationReport.Level.ERROR)
                    .map(message -> "  - " + message.getKey() + ": " + message.getMessage())
                    .collect(joining("\n"));
            throw new AssertionError("The %s breaks %s:\n%s".formatted(what, document, errorLines));
        }
    }

    private static String pathOnly(final String path) {
        final var queryStart = path.indexOf('?');
        return queryStart < 0 ? path : path.substring(0, queryStart);
    }

    private static Map<String, String> queryOf(final String path) {
        final var queryStart = path.indexOf('?');
        if (queryStart < 0) {
            return Map.of();
        }
        final var query = new LinkedHashMap<String, String>();
        Arrays.stream(path.substring(queryStart + 1).split("&"))
                .map(parameter -> parameter.split("=", 2))
                .forEach(parameter -> query.put(parameter[0], parameter.length > 1 ? parameter[1] : ""));
        return query;
    }
}

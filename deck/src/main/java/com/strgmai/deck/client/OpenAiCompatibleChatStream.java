package com.strgmai.deck.client;

import static com.strgmai.deck.exception.ProviderErrorException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.RATE_LIMITED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.REQUEST_REJECTED;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.UNAVAILABLE;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.UNREADABLE;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.CHUNK;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.DONE;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.ERROR;
import static com.strgmai.util.Nulls.mapNullable;

import com.strgmai.deck.exception.ProviderErrorException;
import com.strgmai.deck.exception.ProviderErrorException.Reason;
import com.strgmai.deck.exception.ProviderStreamFailedException;
import com.strgmai.deck.exception.ProviderUnreachableException;
import com.strgmai.deck.model.UpstreamChatEvent;
import com.strgmai.deck.model.UpstreamChatEvent.Kind;
import com.strgmai.deck.model.UpstreamChatEvent.Usage;
import com.strgmai.openai.client.OpenAiChatStream;
import com.strgmai.openai.client.exception.OpenAiErrorResponseException;
import com.strgmai.openai.client.exception.OpenAiStreamBrokeOffException;
import com.strgmai.openai.client.exception.OpenAiUnreachableException;
import com.strgmai.openai.client.model.OpenAiChatEvent;
import com.strgmai.openai.client.model.OpenAiUsage;
import java.io.IOException;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The adapter for a server that speaks OpenAI's chat API (D405), as the EXTERNAL server's provider and the LOCAL
 * server's inference servers do: an {@link OpenAiChatStream} as DECK's {@link UpstreamChatStream}, with the client's
 * events and failures as DECK's own. Its events keep the server's text, since DEALER and DECK share OpenAI's format.
 */
public final class OpenAiCompatibleChatStream implements UpstreamChatStream {
    private final OpenAiChatStream openAiChatStream;

    private OpenAiCompatibleChatStream(final OpenAiChatStream openAiChatStream) {
        this.openAiChatStream = openAiChatStream;
    }

    /**
     * The stream {@code openStream} opens. A server that refuses the chat is a {@link ProviderErrorException}, and one that
     * can't be reached a {@link ProviderUnreachableException}.
     */
    public static UpstreamChatStream open(final Supplier<OpenAiChatStream> openStream) {
        try {
            return new OpenAiCompatibleChatStream(openStream.get());
        } catch (OpenAiErrorResponseException exception) {
            throw new ProviderErrorException(
                    reasonOf(exception.reason()),
                    String.valueOf(exception.getMessage()),
                    exception.errorBody(),
                    exception.retryAfter(),
                    exception
            );
        } catch (OpenAiUnreachableException exception) {
            throw new ProviderUnreachableException(
                    String.valueOf(exception.getMessage()),
                    exception
            );
        }
    }

    @Override
    public @Nullable UpstreamChatEvent nextEvent() {
        final OpenAiChatEvent event;
        try {
            event = openAiChatStream.nextEvent();
        } catch (OpenAiStreamBrokeOffException exception) {
            throw new ProviderStreamFailedException(
                    String.valueOf(exception.getMessage()),
                    exception
            );
        }
        return mapNullable(event, OpenAiCompatibleChatStream::upstreamEvent);
    }

    private static UpstreamChatEvent upstreamEvent(final OpenAiChatEvent event) {
        return new UpstreamChatEvent(
                event.text(),
                kindOf(event.kind()),
                mapNullable(event.usage(), OpenAiCompatibleChatStream::usageOf),
                event.contentChars()
        );
    }

    private static Usage usageOf(final OpenAiUsage usage) {
        return new Usage(usage.promptTokens(), usage.cachedTokens(), usage.completionTokens());
    }

    private static Kind kindOf(final OpenAiChatEvent.Kind kind) {
        return switch (kind) {
            case CHUNK -> CHUNK;
            case DONE -> DONE;
            case ERROR -> ERROR;
        };
    }

    /** What the server's refusal means for DECK's caller. */
    private static Reason reasonOf(final OpenAiErrorResponseException.Reason reason) {
        return switch (reason) {
            case RATE_LIMITED -> RATE_LIMITED;
            case CREDENTIAL_REJECTED -> CREDENTIAL_REJECTED;
            case REQUEST_REJECTED -> REQUEST_REJECTED;
            case UNAVAILABLE -> UNAVAILABLE;
            case UNREADABLE -> UNREADABLE;
        };
    }

    @Override
    public void close() throws IOException {
        openAiChatStream.close();
    }
}

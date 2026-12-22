package com.strgmai.deck.upstream.client;

import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.RATE_LIMITED;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.REQUEST_REJECTED;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.UNAVAILABLE;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.UNREADABLE;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.CHUNK;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.DONE;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.ERROR;
import static com.strgmai.util.Nulls.mapNullable;

import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamRefusedException.Reason;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UpstreamUnreachableException;
import com.strgmai.deck.model.UpstreamChatEvent;
import com.strgmai.deck.model.UpstreamChatEvent.Kind;
import com.strgmai.deck.model.UpstreamChatEvent.Usage;
import com.strgmai.deck.service.UpstreamChatStream;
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
 * server's inference servers do. It presents an {@link OpenAiChatStream} as DECK's {@link UpstreamChatStream}, with the
 * client's events and failures as DECK's own. Its events keep the server's text, since DEALER and DECK share OpenAI's
 * format.
 */
public final class OpenAiCompatibleChatStream implements UpstreamChatStream {
    private final OpenAiChatStream openAiChatStream;

    private OpenAiCompatibleChatStream(final OpenAiChatStream openAiChatStream) {
        this.openAiChatStream = openAiChatStream;
    }

    /**
     * The stream that {@code openStream} opens. A server that refuses the chat is an {@link UpstreamRefusedException}.
     * A server that can't be reached is an {@link UpstreamUnreachableException}.
     */
    public static UpstreamChatStream open(final Supplier<OpenAiChatStream> openStream) {
        try {
            return new OpenAiCompatibleChatStream(openStream.get());
        } catch (OpenAiErrorResponseException exception) {
            throw new UpstreamRefusedException(
                    reasonOf(exception.reason()),
                    String.valueOf(exception.getMessage()),
                    exception.errorBody(),
                    exception.retryAfter(),
                    exception
            );
        } catch (OpenAiUnreachableException exception) {
            throw new UpstreamUnreachableException(
                    String.valueOf(exception.getMessage()),
                    exception.timedOut(),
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
            throw new UpstreamStreamFailedException(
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

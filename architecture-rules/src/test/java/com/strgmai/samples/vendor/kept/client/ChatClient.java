package com.strgmai.samples.vendor.kept.client;

import com.strgmai.openai.sample.ChatApi;

/** An adapter may use a vendor's API. */
public final class ChatClient {
    public String chat() {
        return new ChatApi().complete();
    }
}

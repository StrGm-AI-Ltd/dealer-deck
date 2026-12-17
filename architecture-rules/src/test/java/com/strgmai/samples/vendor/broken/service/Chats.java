package com.strgmai.samples.vendor.broken.service;

import com.strgmai.openai.sample.ChatApi;

/** Breaks the rule: a service uses a vendor's API. */
public final class Chats {
    public String chat() {
        return new ChatApi().complete();
    }
}

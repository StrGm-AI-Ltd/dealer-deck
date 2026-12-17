package com.strgmai.samples.core.kept.client;

import java.net.http.HttpClient;

/** An adapter may use an HTTP client. */
public final class Fetcher {
    public HttpClient client() {
        return HttpClient.newHttpClient();
    }
}

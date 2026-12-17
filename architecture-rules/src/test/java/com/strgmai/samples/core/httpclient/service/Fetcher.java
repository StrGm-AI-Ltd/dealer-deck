package com.strgmai.samples.core.httpclient.service;

import java.net.http.HttpClient;

/** Breaks the rule: a service uses an HTTP client. */
public final class Fetcher {
    public HttpClient client() {
        return HttpClient.newHttpClient();
    }
}

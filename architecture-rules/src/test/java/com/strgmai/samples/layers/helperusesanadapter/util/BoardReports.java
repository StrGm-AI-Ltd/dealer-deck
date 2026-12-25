package com.strgmai.samples.layers.helperusesanadapter.util;

import com.strgmai.samples.layers.helperusesanadapter.client.BoardsClient;

/** Breaks the layers: a helper that uses an adapter, so a service that calls it would use the adapter too. */
public final class BoardReports {
    private BoardReports() {}

    public static String reportOf(final BoardsClient boardsClient) {
        return boardsClient.report();
    }
}

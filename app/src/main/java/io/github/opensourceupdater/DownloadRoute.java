package io.github.opensourceupdater;

import android.os.SystemClock;

import java.io.EOFException;
import java.io.IOException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;

final class DownloadRoute {
    private static final long SAMPLE_MS = 8_000;
    private static final long SLOW_BYTES_PER_SECOND = 256 * 1024;
    private static final long MIN_REMAINING = 2 * 1024 * 1024;

    private final Http first;
    private final Http fallback;
    private final ApkTransfer.Meter meter;
    private volatile int attempt;
    private int sampleTicket = -1;
    private long sampleStart;
    private long sampleBytes;

    DownloadRoute(Http first, Http fallback, ApkTransfer.Meter meter) {
        this.first = first;
        this.fallback = fallback;
        this.meter = meter;
        meter.proxied = false;
    }

    int attempt() { return attempt; }

    Http http(int attempt) { return attempt == 1 ? fallback : first; }

    void check(int attempt) throws IOException {
        if (attempt != this.attempt) throw new IOException("下载线路已切换");
    }

    synchronized void received(int attempt, int ticket, int count) throws IOException {
        check(attempt);
        if (fallback == null || attempt != 0) return;
        long now = SystemClock.elapsedRealtime();
        if (sampleTicket != ticket) {
            sampleTicket = ticket;
            sampleStart = now;
            sampleBytes = 0;
        }
        sampleBytes += count;
        long elapsed = now - sampleStart;
        if (elapsed < SAMPLE_MS) return;
        boolean substantial = meter.total < 0 || meter.total - meter.received.get() > MIN_REMAINING;
        if (substantial && sampleBytes * 1000 < SLOW_BYTES_PER_SECOND * elapsed) {
            select(1);
            check(attempt);
        }
        sampleBytes = 0;
        sampleStart = now;
    }

    synchronized boolean retry(int attempt, IOException error) {
        if (attempt != this.attempt) return true;
        if (fallback == null || attempt == 2 || !connectionFailure(error)) return false;
        // A failed proxy gets one return to direct, with no further route oscillation.
        select(attempt + 1);
        return true;
    }

    private void select(int next) {
        meter.proxied = next == 1;
        attempt = next;
    }

    static boolean transportEnded(IOException error) {
        // Android's HTTP client wraps a truncated response header in IOException.
        return error instanceof EOFException || error.getCause() instanceof EOFException;
    }

    private static boolean connectionFailure(IOException error) {
        if (error instanceof Http.Status status) {
            return status.code == 403 || status.code == 408 || status.code == 429
                    || status.code == 451 || status.code >= 500;
        }
        return error instanceof SocketException || error instanceof SocketTimeoutException
                || error instanceof UnknownHostException || error instanceof ProtocolException
                || error instanceof SSLException || transportEnded(error);
    }
}

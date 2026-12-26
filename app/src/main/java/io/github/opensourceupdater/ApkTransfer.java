package io.github.opensourceupdater;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

final class ApkTransfer {
    static final int MAX_CONNECTIONS = 4;
    static final long MAX_BYTES = 1_500_000_000;
    private static final long RANGE_MIN = 16L * 1024 * 1024;
    private static final int BUFFER_SIZE = 128 * 1024;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");

    static final class Meter {
        final AtomicLong received = new AtomicLong();
        final AtomicLong wireBytes;
        volatile long total = -1;
        volatile int connections;
        volatile boolean proxied;

        Meter(AtomicLong wireBytes) { this.wireBytes = wireBytes; }

        void reset(long total, int connections) {
            this.total = total;
            this.connections = connections;
            received.set(0);
        }

        void record(int bytes) {
            received.addAndGet(bytes);
            wireBytes.addAndGet(bytes);
        }
    }

    private record Bytes(long start, long end, long total) {}
    private record Representation(long size, String etag) {
        boolean canResume(boolean hasHash) { return etag != null || hasHash; }
    }

    private final Http http;
    private final Http fallback;
    private final TransferGate gate;
    private final ExecutorService ranges;

    ApkTransfer(Http http, Http fallback, TransferGate gate, ExecutorService ranges) {
        this.http = http;
        this.fallback = fallback;
        this.gate = gate;
        this.ranges = ranges;
    }

    void fetch(File file, String url, long size, boolean hasHash, int slots, Meter meter)
            throws IOException {
        if (size > MAX_BYTES) throw new IOException("APK 超出允许大小");
        meter.reset(size, 1);
        DownloadRoute route = new DownloadRoute(http, fallback, meter);
        try {
            if (slots > 1 && (size < 0 || size >= RANGE_MIN)) {
                Representation representation = probe(url, size, hasHash, route);
                if (representation != null) {
                    int lanes = (int) Math.min(slots, representation.size() / (RANGE_MIN / 2));
                    if (lanes > 1 && split(file, url, representation, lanes, meter, route)) return;
                }
            }
            stream(file, url, size, hasHash, meter, route);
        } finally {
            meter.connections = 0;
        }
    }

    private Representation probe(String url, long expected, boolean hasHash, DownloadRoute route)
            throws IOException {
        while (true) {
            int ticket = gate.await();
            int attempt = route.attempt();
            try (Http.Response response = route.http(attempt).download(url, "0-0", null, gate, ticket)) {
                Bytes bytes = range(response);
                sizeCheck(bytes.total(), expected);
                if (bytes.start() != 0 || bytes.end() != 0 || bytes.total() < RANGE_MIN) return null;
                Representation representation = new Representation(bytes.total(), etag(response));
                return representation.canResume(hasHash) ? representation : null;
            } catch (IOException e) {
                if (!gate.interrupted(ticket) && !route.retry(attempt, e)) return null;
            }
        }
    }

    private boolean split(File file, String url, Representation representation, int lanes, Meter meter,
                          DownloadRoute route) throws IOException {
        requireSpace(file, representation.size());
        meter.reset(representation.size(), lanes);
        List<CompletableFuture<Void>> transfers = new ArrayList<>(lanes);
        for (int lane = 0; lane < lanes; lane++) {
            long start = representation.size() * lane / lanes;
            long end = representation.size() * (lane + 1) / lanes - 1;
            transfers.add(CompletableFuture.runAsync(() -> {
                try {
                    segment(file, url, start, end, representation, meter, route);
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }, ranges));
        }
        boolean succeeded = true;
        try {
            CompletableFuture.allOf(transfers.toArray(new CompletableFuture<?>[0])).join();
        } catch (CompletionException e) {
            succeeded = false;
        }
        // All segment writers have stopped before returning to the caller.
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("下载已中断");
        return succeeded && meter.received.get() == representation.size();
    }

    private void segment(File file, String url, long position, long end, Representation expected,
                         Meter meter, DownloadRoute route) throws IOException {
        try (var output = new RandomAccessFile(file, "rw")) {
            output.seek(position);
            int failures = 0;
            while (output.getFilePointer() <= end) {
                int ticket = gate.await();
                int attempt = route.attempt();
                long start = output.getFilePointer();
                try (Http.Response response = route.http(attempt).download(url, start + "-" + end,
                        expected.etag(), gate, ticket)) {
                    Bytes bytes = range(response);
                    validateRange(bytes, start, end, expected, response);
                    receive(response, output, end + 1, meter, ticket, route, attempt);
                } catch (IOException e) {
                    if (gate.interrupted(ticket) || route.retry(attempt, e)) continue;
                    if (!retryable(e) || ++failures > 2) throw e;
                    backoff(failures);
                }
            }
        }
    }

    private void stream(File file, String url, long expectedSize, boolean hasHash, Meter meter,
                        DownloadRoute route) throws IOException {
        Representation representation = null;
        int failures = 0;
        boolean allowRange = true;
        try (var output = new RandomAccessFile(file, "rw")) {
            output.setLength(0);
            meter.reset(expectedSize, 1);
            while (true) {
                int ticket = gate.await();
                int attempt = route.attempt();
                long start = output.getFilePointer();
                if (start > 0 && representation != null && start == representation.size()) return;
                boolean resume = start > 0 && allowRange && representation != null
                        && representation.canResume(hasHash);
                if (!resume && start > 0) {
                    output.setLength(0);
                    output.seek(0);
                    meter.reset(expectedSize, 1);
                    start = 0;
                }
                try (Http.Response response = route.http(attempt).download(url, resume ? start + "-" : null,
                        resume ? representation.etag() : null, gate, ticket)) {
                    if (resume) {
                        Bytes bytes = range(response);
                        sizeCheck(bytes.total(), expectedSize);
                        validateRange(bytes, start, bytes.total() - 1, representation, response);
                        representation = new Representation(bytes.total(), representation.etag());
                    } else {
                        sizeCheck(response.length(), expectedSize);
                        long total = response.length() > 0 ? response.length() : expectedSize;
                        String encoding = response.connection().getContentEncoding();
                        if (encoding != null && !"identity".equalsIgnoreCase(encoding)) allowRange = false;
                        representation = new Representation(total, etag(response));
                        requireSpace(file, total);
                    }
                    meter.total = representation.size();
                    receive(response, output, representation.size(), meter, ticket, route, attempt);
                    return;
                } catch (IOException e) {
                    if (gate.interrupted(ticket) || route.retry(attempt, e)) continue;
                    if (resume && invalidResume(e)) {
                        allowRange = false;
                        continue;
                    }
                    if (!retryable(e) || ++failures > 2) throw e;
                    backoff(failures);
                }
            }
        }
    }

    private void receive(Http.Response response, RandomAccessFile output, long end, Meter meter,
                         int ticket, DownloadRoute route, int attempt) throws IOException {
        long position = output.getFilePointer();
        long limit = end > 0 ? end : MAX_BYTES;
        byte[] buffer = new byte[BUFFER_SIZE];
        while (position < limit) {
            gate.check(ticket);
            route.check(attempt);
            int count = response.stream().read(buffer, 0, (int) Math.min(buffer.length, limit - position));
            gate.check(ticket);
            route.check(attempt);
            if (count < 0) {
                if (end > 0 || position == 0) throw new EOFException("APK 下载不完整");
                return;
            }
            output.write(buffer, 0, count);
            position += count;
            meter.record(count);
            route.received(attempt, ticket, count);
        }
        gate.check(ticket);
        route.check(attempt);
        if (response.stream().read() != -1) throw new IOException("APK 大小与发布记录不符");
    }

    private static void sizeCheck(long size, long expected) throws IOException {
        if (size > MAX_BYTES || size == 0 || (size > 0 && expected > 0 && size != expected)) {
            throw new IOException("APK 大小与发布记录不符");
        }
    }

    private static void requireSpace(File file, long size) throws IOException {
        // Check immediately available space without reclaiming other apps' cache files.
        //noinspection UsableSpace
        if (size > file.getUsableSpace()) throw new IOException("存储空间不足");
    }

    private static Bytes range(Http.Response response) throws IOException {
        String header = response.connection().getHeaderField("Content-Range");
        if (header != null) {
            var match = CONTENT_RANGE.matcher(header);
            if (match.matches() && header.length() < 65) {
                try {
                    long start = Long.parseLong(match.group(1));
                    long end = Long.parseLong(match.group(2));
                    long total = Long.parseLong(match.group(3));
                    if (start <= end && end < total
                            && (response.length() < 0 || response.length() == end - start + 1)) {
                        return new Bytes(start, end, total);
                    }
                } catch (NumberFormatException ignored) { }
            }
        }
        throw new InvalidRange();
    }

    private static void validateRange(Bytes bytes, long start, long end, Representation expected,
                                      Http.Response response) throws IOException {
        if (bytes.start() != start || bytes.end() != end
                || (expected.size() > 0 && expected.size() != bytes.total())
                || (expected.etag() != null && !expected.etag().equals(etag(response)))) {
            throw new InvalidRange();
        }
    }

    private static String etag(Http.Response response) {
        String value = response.connection().getHeaderField("ETag");
        return value != null && value.startsWith("\"") && value.endsWith("\"") ? value : null;
    }

    private static boolean invalidResume(IOException error) {
        return error instanceof InvalidRange
                || (error instanceof Http.Status status
                    && (status.code == HttpURLConnection.HTTP_OK || status.code == 412 || status.code == 416));
    }

    private static boolean retryable(IOException error) {
        if (error instanceof InvalidRange) return false;
        if (error instanceof Http.Status status) {
            return status.code == 408 || status.code == 429 || status.code >= 500;
        }
        return DownloadRoute.transportEnded(error) || error instanceof java.net.SocketException
                || error instanceof java.net.SocketTimeoutException
                || error instanceof java.io.InterruptedIOException;
    }

    private static void backoff(int failures) throws IOException {
        try {
            Thread.sleep(500L * failures);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("下载已中断");
        }
    }

    private static final class InvalidRange extends IOException {
        InvalidRange() { super("服务器返回的 APK 片段无效"); }
    }
}

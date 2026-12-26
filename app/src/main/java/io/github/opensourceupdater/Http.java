package io.github.opensourceupdater;

import android.net.Network;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

final class Http {
    private final Proxy proxy;
    private final Network network;

    Http(String host, int port) {
        this(host.isBlank() ? null
                : new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port)), null);
    }

    private Http(Proxy proxy, Network network) {
        this.proxy = proxy;
        this.network = network;
    }

    static Http direct(Network network) {
        return new Http(Proxy.NO_PROXY, network);
    }

    boolean hasExplicitProxy() { return proxy != null && proxy != Proxy.NO_PROXY; }

    Response open(String address) throws IOException {
        return open(address, null, 9000, null, null, 0);
    }

    Response range(String address, String bytes) throws IOException {
        return open(address, bytes, 6500, null, null, 0);
    }

    Response storefront(String address) throws IOException {
        return open(address, null, 4500, null, null, 0);
    }

    Response download(String address, String range, String validator, TransferGate gate, int ticket)
            throws IOException {
        return open(address, range, 6000, validator, gate, ticket);
    }

    private Response open(String address, String range, int timeout, String validator,
                          TransferGate gate, int ticket) throws IOException {
        URL url = new URL(address);
        for (int hops = 0; hops < 8; hops++) {
            if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null) {
                throw new IOException("下载地址必须使用 HTTPS");
            }
            HttpURLConnection connection = (HttpURLConnection) (network != null
                    ? network.openConnection(url, proxy) : proxy == null
                    ? url.openConnection() : url.openConnection(proxy));
            boolean opened = false;
            try {
                if (gate != null) gate.register(connection, ticket);
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(timeout);
                connection.setReadTimeout(gate == null ? 16000 : 9000);
                connection.setRequestProperty("User-Agent", "OpenUpdate/1.8 (Android)");
                connection.setRequestProperty("Accept-Encoding",
                        range == null && gate == null ? "gzip" : "identity");
                if (range != null) {
                    connection.setRequestProperty("Range", "bytes=" + range);
                    if (validator != null) connection.setRequestProperty("If-Range", validator);
                }
                if (gate != null) gate.check(ticket);
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400) {
                    String target = connection.getHeaderField("Location");
                    if (target == null) throw new IOException("重定向缺少地址");
                    url = new URL(url, target);
                    continue;
                }
                if (status != (range == null ? 200 : 206)) throw new Status(status, url);
                if (gate != null) gate.check(ticket);
                InputStream stream = connection.getInputStream();
                long contentLength = connection.getContentLengthLong();
                String encoding = connection.getContentEncoding();
                if (range != null && encoding != null && !"identity".equalsIgnoreCase(encoding)) {
                    throw new IOException("下载服务器返回了无法续传的编码");
                }
                if ("gzip".equalsIgnoreCase(encoding)) {
                    stream = new GZIPInputStream(stream, 32768);
                    contentLength = -1;
                }
                opened = true;
                return new Response(connection, stream, url, contentLength, gate);
            } finally {
                if (!opened) {
                    if (gate != null) gate.unregister(connection);
                    connection.disconnect();
                }
            }
        }
        throw new IOException("重定向次数过多");
    }

    static byte[] read(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (InputStream bounded = bounded(in, limit)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = bounded.read(buffer)) != -1) {
                result.write(buffer, 0, count);
            }
        }
        return result.toByteArray();
    }

    static String text(InputStream in, int limit) throws IOException {
        return new String(read(in, limit), StandardCharsets.UTF_8);
    }

    static InputStream bounded(InputStream stream, long limit) {
        return new FilterInputStream(stream) {
            long count;

            private void add(int amount) throws IOException {
                if (amount > 0 && (count += amount) > limit) throw new IOException("文件超出允许大小");
            }

            @Override public int read() throws IOException {
                int value = in.read();
                if (value != -1) add(1);
                return value;
            }

            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                int amount = in.read(buffer, offset, length);
                add(amount);
                return amount;
            }
        };
    }

    static final class Status extends IOException {
        final int code;
        final URL url;

        Status(int code, URL url) {
            super("HTTP " + code);
            this.code = code;
            this.url = url;
        }
    }

    record Response(HttpURLConnection connection, InputStream stream, URL finalUrl, long length,
                    TransferGate gate) implements AutoCloseable {
        @Override public void close() throws IOException {
            try {
                stream.close();
            } finally {
                if (gate != null) gate.unregister(connection);
                connection.disconnect();
            }
        }
    }
}

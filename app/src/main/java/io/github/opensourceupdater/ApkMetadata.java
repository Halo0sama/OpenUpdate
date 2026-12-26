package io.github.opensourceupdater;


import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

final class ApkMetadata {
    private static final int END_OF_DIRECTORY = 0x06054b50;
    private static final int DIRECTORY_ENTRY = 0x02014b50;
    private static final int LOCAL_HEADER = 0x04034b50;
    private static final int MAX_DIRECTORY = 8_000_000;
    private static final int MAX_MANIFEST = 1_000_000;
    private static final String MANIFEST = "AndroidManifest.xml";

    record Metadata(String packageName, String version, long code, long size, int minSdk, long modified) {}
    private record Part(byte[] data, long start, long total, String url, long modified) {}
    private record ManifestEntry(long offset, int method, int length) {}

    private static final int MAX_TAIL = 22 + 65535;

    private static Part readTail(Http http, String url) throws IOException {
        try {
            return fetch(http, url, "-" + MAX_TAIL, MAX_TAIL);
        } catch (Http.Status error) {
            // Some release CDNs support explicit byte ranges but reject suffix ranges.
            if (error.code != 501 && error.code != 416 && error.code != 400) throw error;
            Part probe = fetch(http, error.url.toExternalForm(), "0-0", 1);
            if (probe.start() != 0 || probe.total() < 22 || probe.total() > Download.MAX_APK_BYTES) {
                throw new IOException("APK 大小无效");
            }
            long start = Math.max(0, probe.total() - MAX_TAIL);
            Part tail = fetch(http, probe.url(), start + "-" + (probe.total() - 1), MAX_TAIL);
            if (tail.total() != probe.total() || tail.start() != start
                    || tail.data().length != probe.total() - start) {
                throw new IOException("APK 在检查过程中发生变化");
            }
            return tail;
        }
    }

    static Metadata peek(Http http, String url) throws IOException {
        return peek(http, url, null);
    }

    static Metadata peek(Http http, String url, InstalledApp expected) throws IOException {
        Part tail = readTail(http, url);
        if (tail.total() > Download.MAX_APK_BYTES) throw new IOException("APK 过大");
        int end = directoryEnd(tail.data());
        long start = u32(tail.data(), end + 16);
        long length = u32(tail.data(), end + 12);
        if (length < 1 || length > MAX_DIRECTORY || start + length > tail.start() + end
                || u16(tail.data(), end + 4) != 0 || u16(tail.data(), end + 6) != 0) {
            throw new IOException("不支持此 APK 的 ZIP 目录");
        }
        byte[] directory = section(http, tail, start, Math.toIntExact(length));
        ManifestEntry entry = findManifest(directory);
        byte[] header = section(http, tail, entry.offset(), 30);
        if (u32(header, 0) != LOCAL_HEADER || u16(header, 8) != entry.method()) {
            throw new IOException("APK 清单记录不一致");
        }
        long offset = entry.offset() + 30 + u16(header, 26) + u16(header, 28);
        byte[] compressed = section(http, tail, offset, entry.length());
        byte[] manifest = unpack(compressed, entry.method());

        ApkManifest.Info info = ApkManifest.read(manifest);
        if (expected != null && info.packageName().equals(expected.id()) && !expected.signers().isEmpty()) {
            // Only reject a known mismatch. Download.checkInstalled still verifies the full APK.
            var hints = signerHints(http, tail, start);
            if (!hints.isEmpty() && java.util.Collections.disjoint(expected.signers(), hints))
                return null;
        }
        return new Metadata(info.packageName(), info.version(), info.code(), tail.total(), info.minSdk(), tail.modified());
    }

    private static java.util.Set<String> signerHints(Http http, Part tail, long directory) {
        try {
            int size = SigningHint.blockLength(section(http, tail, directory - 24, 24));
            if (size > 0 && size <= directory) {
                return SigningHint.certificates(section(http, tail, directory - size, size));
            }
        } catch (IOException unsupported) {
            // No preview when the CDN cannot serve the extra ranges.
        }
        return java.util.Set.of();
    }

    private static byte[] unpack(byte[] data, int method) throws IOException {
        if (method == 0) return data;
        if (method != 8) throw new IOException("不支持 APK 清单的压缩方式");
        Inflater inflater = new Inflater(true);
        try {
            return Http.read(new InflaterInputStream(new ByteArrayInputStream(data), inflater), MAX_MANIFEST);
        } finally {
            inflater.end();
        }
    }

    private static byte[] section(Http http, Part archive, long start, int length) throws IOException {
        if (start < 0 || length <= 0 || start + length > archive.total()) {
            throw new IOException("APK 文件偏移无效");
        }
        long withinTail = start - archive.start();
        if (withinTail >= 0) {
            int index = Math.toIntExact(withinTail);
            return java.util.Arrays.copyOfRange(archive.data(), index, index + length);
        }
        Part range = fetch(http, archive.url(), start + "-" + (start + length - 1), length);
        if (range.total() != archive.total() || range.start() != start || range.data().length != length) {
            throw new IOException("APK 在检查过程中发生变化");
        }
        return range.data();
    }

    private static Part fetch(Http http, String url, String bytes, int limit) throws IOException {
        try (Http.Response response = http.range(url, bytes)) {
            String contentRange = response.connection().getHeaderField("Content-Range");
            if (contentRange == null) throw new IOException("下载服务器未提供 APK 片段");
            var match = java.util.regex.Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)").matcher(contentRange);
            if (!match.matches()) throw new IOException("APK 片段大小无效");
            long start = Long.parseLong(match.group(1));
            long end = Long.parseLong(match.group(2));
            long total = Long.parseLong(match.group(3));
            byte[] data = Http.read(response.stream(), limit);
            if (end + 1 > total || data.length != end - start + 1
                    || (bytes.startsWith("-") && end + 1 != total)) {
                throw new IOException("APK 片段内容不完整");
            }
            return new Part(data, start, total, response.finalUrl().toExternalForm(),
                    response.connection().getLastModified());
        }
    }

    private static int directoryEnd(byte[] tail) throws IOException {
        for (int offset = tail.length - 22; offset >= 0; offset--) {
            if (u32(tail, offset) == END_OF_DIRECTORY
                    && offset + 22 + u16(tail, offset + 20) == tail.length) return offset;
        }
        throw new IOException("找不到 APK 的 ZIP 目录");
    }

    private static ManifestEntry findManifest(byte[] directory) throws IOException {
        int offset = 0;
        while (offset + 46 <= directory.length && u32(directory, offset) == DIRECTORY_ENTRY) {
            int nameLength = u16(directory, offset + 28);
            int next = offset + 46 + nameLength + u16(directory, offset + 30) + u16(directory, offset + 32);
            if (next > directory.length) break;
            String name = new String(directory, offset + 46, nameLength, StandardCharsets.UTF_8);
            if (MANIFEST.equals(name)) {
                long length = u32(directory, offset + 20);
                if (length <= 0 || length > MAX_MANIFEST || u32(directory, offset + 24) > MAX_MANIFEST) {
                    throw new IOException("APK 清单过大");
                }
                return new ManifestEntry(u32(directory, offset + 42), u16(directory, offset + 10), (int) length);
            }
            offset = next;
        }
        throw new IOException("找不到 APK 清单");
    }

    private static int u16(byte[] data, int offset) {
        return (data[offset] & 255) | ((data[offset + 1] & 255) << 8);
    }

    private static long u32(byte[] data, int offset) {
        return u16(data, offset) | ((long) u16(data, offset + 2) << 16);
    }
}

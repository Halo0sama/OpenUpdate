package io.github.opensourceupdater;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Filter only. A certificate in a remote byte range does not authenticate the APK. */
final class SigningHint {
    private static final int V2 = 0x7109871a;
    private static final int V3 = 0xf05368c0;

    static int blockLength(byte[] footer) {
        if (footer.length != 24 || !"APK Sig Block 42".equals(
                new String(footer, 8, 16, StandardCharsets.US_ASCII))) return 0;
        long length = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN).getLong();
        return length >= 24 && length <= 1024 * 1024 ? (int) length + 8 : 0;
    }

    private static ByteBuffer take(ByteBuffer from, long length) {
        if (length < 0 || length > from.remaining()) throw new IllegalArgumentException();
        ByteBuffer part = from.slice().order(ByteOrder.LITTLE_ENDIAN);
        part.limit((int) length);
        from.position(from.position() + (int) length);
        return part;
    }

    private static ByteBuffer field(ByteBuffer from) { return take(from, from.getInt()); }

    static Set<String> certificates(byte[] data) {
        try {
            ByteBuffer block = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            if (block.getLong() != data.length - 8L) return Set.of();
            block.limit(data.length - 24);
            Set<String> result = new HashSet<>();
            while (block.hasRemaining()) {
                ByteBuffer pair = take(block, block.getLong());
                int id = pair.getInt();
                if (id != V2 && id != V3) continue;
                ByteBuffer signers = field(pair);
                while (signers.hasRemaining()) {
                    ByteBuffer signed = field(field(signers));
                    field(signed); // content digests
                    ByteBuffer leaf = field(field(signed));
                    var digest = Crypto.sha256();
                    digest.update(leaf);
                    result.add(Crypto.hex(digest.digest()));
                }
            }
            return result;
        } catch (IllegalArgumentException | java.nio.BufferUnderflowException invalid) {
            return Set.of();
        }
    }
}

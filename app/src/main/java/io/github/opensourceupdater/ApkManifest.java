package io.github.opensourceupdater;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

final class ApkManifest {
    private static final int XML = 0x0003;
    private static final int STRING_POOL = 0x0001;
    private static final int START_ELEMENT = 0x0102;
    private static final int UTF8 = 0x100;
    private static final int TYPE_STRING = 0x03;

    record Info(String packageName, String version, long code, int minSdk) {}

    static Info read(byte[] bytes) throws IOException {
        try {
            ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            if (u16(data, 0) != XML || data.getInt(4) != bytes.length) {
                throw new IOException("APK 没有有效的二进制清单");
            }
            StringPool pool = null;
            String packageName = null;
            String version = null;
            int low = 0;
            int major = 0;
            int minSdk = 1;
            for (int offset = u16(data, 2); offset + 8 <= data.limit();) {
                int type = u16(data, offset);
                int header = u16(data, offset + 2);
                int size = data.getInt(offset + 4);
                if (header < 8 || size < header || size > data.limit() - offset) {
                    throw new IOException("APK 清单数据块无效");
                }
                if (type == STRING_POOL) {
                    pool = new StringPool(data, offset, header, size);
                } else if (type == START_ELEMENT && pool != null) {
                    int element = offset + header;
                    String tag = pool.get(data.getInt(element + 4));
                    if ("manifest".equals(tag) || "uses-sdk".equals(tag)) {
                        int start = u16(data, element + 8);
                        int stride = u16(data, element + 10);
                        int count = u16(data, element + 12);
                        if (start < 20 || stride < 20 || element + start + stride * (long) count > offset + size) {
                            throw new IOException("APK 清单属性超出范围");
                        }
                        for (int i = 0; i < count; i++) {
                            int attr = element + start + i * stride;
                            String name = pool.get(data.getInt(attr + 4));
                            if (name == null) continue;
                            int value = data.getInt(attr + 16);
                            int valueType = data.get(attr + 15) & 255;
                            if ("manifest".equals(tag)) {
                                switch (name) {
                                    case "package" -> packageName = stringValue(pool, data, attr, valueType, value);
                                    case "versionName" -> version = stringValue(pool, data, attr, valueType, value);
                                    case "versionCode" -> low = integerValue(valueType, value, low);
                                    case "versionCodeMajor" -> major = integerValue(valueType, value, major);
                                    default -> { }
                                }
                            } else if ("minSdkVersion".equals(name)) {
                                minSdk = integerValue(valueType, value, minSdk);
                            }
                        }
                    }
                }
                offset += size;
            }
            if (packageName == null || low < 0 || major < 0 || minSdk < 1) {
                throw new IOException("APK 缺少有效的包名或版本");
            }
            long code = ((long) major << 32) | Integer.toUnsignedLong(low);
            return new Info(packageName, version, code, minSdk);
        } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
            throw new IOException("APK 清单损坏", e);
        }
    }

    private static String stringValue(StringPool pool, ByteBuffer data, int attr, int type, int value) {
        if (type == TYPE_STRING) return pool.get(value);
        int literal = data.getInt(attr + 8);
        return type == 0x01 ? null : pool.get(literal);
    }

    private static int integerValue(int type, int value, int fallback) {
        return type == 0x10 || type == 0x11 ? value : fallback;
    }

    private static int u16(ByteBuffer data, int offset) {
        return Short.toUnsignedInt(data.getShort(offset));
    }

    private static final class StringPool {
        private final ByteBuffer data;
        private final int offsets;
        private final int count;
        private final int start;
        private final int end;
        private final boolean utf8;

        StringPool(ByteBuffer data, int offset, int header, int size) throws IOException {
            if (header < 28) throw new IOException("APK 字符串池头无效");
            this.data = data;
            count = data.getInt(offset + 8);
            utf8 = (data.getInt(offset + 16) & UTF8) != 0;
            offsets = offset + header;
            int relativeStart = data.getInt(offset + 20);
            if (count < 0 || relativeStart < header + 4L * count || relativeStart > size) {
                throw new IOException("APK 字符串池偏移无效");
            }
            start = offset + relativeStart;
            end = offset + size;
        }

        String get(int index) {
            if (index < 0 || index >= count) return null;
            int relative = data.getInt(offsets + index * 4);
            if (relative < 0 || relative >= end - start) throw new IndexOutOfBoundsException();
            int cursor = start + relative;
            int dataStart;
            int size;
            if (utf8) {
                cursor += (data.get(cursor) & 128) != 0 ? 2 : 1;
                int length = data.get(cursor) & 255;
                if ((length & 128) != 0) {
                    size = ((length & 127) << 8) | (data.get(cursor + 1) & 255);
                    dataStart = cursor + 2;
                } else {
                    size = length;
                    dataStart = cursor + 1;
                }
            } else {
                int length = u16(data, cursor);
                if ((length & 32768) != 0) {
                    size = Math.multiplyExact(((length & 32767) << 16) | u16(data, cursor + 2), 2);
                    dataStart = cursor + 4;
                } else {
                    size = length * 2;
                    dataStart = cursor + 2;
                }
            }
            if (size < 0 || size > end - dataStart) throw new IndexOutOfBoundsException();
            return new String(data.array(), dataStart, size,
                    utf8 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_16LE);
        }
    }
}

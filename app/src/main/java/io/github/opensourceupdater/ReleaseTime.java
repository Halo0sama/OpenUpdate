package io.github.opensourceupdater;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

record ReleaseTime(long millis, Kind kind, boolean dayOnly) {
    enum Kind {
        PUBLISHED("发布时间"), INDEXED("仓库收录时间"), MODIFIED("APK 文件更新时间");

        final String label;
        Kind(String label) { this.label = label; }
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.CHINA);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm", Locale.CHINA);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.CHINA);

    static ReleaseTime from(long millis, Kind kind) {
        return millis > 0 ? new ReleaseTime(millis, kind, false) : null;
    }

    static ReleaseTime published(String value) {
        try {
            return from(Instant.parse(value).toEpochMilli(), Kind.PUBLISHED);
        } catch (DateTimeParseException | ArithmeticException ignored) {
            return null;
        }
    }

    static ReleaseTime publishedDay(String value) {
        try {
            long millis = LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
            return millis > 0 ? new ReleaseTime(millis, Kind.PUBLISHED, true) : null;
        } catch (DateTimeParseException | ArithmeticException ignored) {
            return null;
        }
    }

    String formatted(boolean compact) {
        ZoneId zone = dayOnly ? ZoneOffset.UTC : ZoneId.systemDefault();
        DateTimeFormatter format = compact ? DATE : dayOnly ? DAY : TIME;
        return format.format(Instant.ofEpochMilli(millis).atZone(zone));
    }

    int precision() {
        return switch (kind) {
            case PUBLISHED -> 3;
            case INDEXED -> 2;
            case MODIFIED -> 1;
        };
    }
}

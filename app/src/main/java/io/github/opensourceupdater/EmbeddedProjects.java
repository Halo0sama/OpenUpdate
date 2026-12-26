package io.github.opensourceupdater;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Local hints only. A dependency URL is never proof of an app's identity. */
final class EmbeddedProjects {
    private static final int LIMIT = 64 * 1024 * 1024;
    private static final int WINDOW = 256;
    private static final Pattern ENTRY = Pattern.compile(
            "classes[0-9]*\\.dex|resources\\.arsc|AndroidManifest\\.xml|assets/.*\\.(html|js|json)|lib/arm64-v8a/libapp\\.so");
    private static final Pattern LINK = Pattern.compile(
            "(?:github\\.com/(?:repos/)?|githubusercontent\\.com/)([a-zA-Z0-9_-]{1,39})/([a-zA-Z0-9_.-]{1,100})(/releases)?");
    private static final Set<String> GENERIC = Set.of("android", "github", "mobile", "client",
            "release", "plugin", "tool", "tools", "game", "free", "pro", "app", "main", "debug");
    private final SharedPreferences cache;

    EmbeddedProjects(Context context) {
        cache = context.getSharedPreferences("embedded-projects-v3", Context.MODE_PRIVATE);
    }

    List<String> find(InstalledApp app, PackageInfo info) {
        String stamp = info.lastUpdateTime + ":" + app.code() + ":";
        String saved = cache.getString(app.id(), "");
        if (saved.startsWith(stamp)) {
            String names = saved.substring(stamp.length());
            return names.isEmpty() ? List.of() : List.of(names.split(","));
        }
        try {
            List<String> projects = scan(info.applicationInfo.sourceDir, app.id(), app.label());
            cache.edit().putString(app.id(), stamp + String.join(",", projects)).apply();
            return projects;
        } catch (IOException | RuntimeException unavailable) {
            return List.of();
        }
    }

    static List<String> scan(String path, String id, String label) throws IOException {
        String[] parts = id.toLowerCase(Locale.ROOT).split("\\.");
        String title = normalize(label);
        Map<String, Integer> scores = new HashMap<>();
        int left = LIMIT;
        int attempts = 4096;
        byte[] data = new byte[65536 + WINDOW];
        try (ZipFile zip = new ZipFile(path)) {
            var entries = zip.entries();
            while (left > 0 && entries.hasMoreElements() && scores.size() < 64) {
                var entry = entries.nextElement();
                if (!ENTRY.matcher(entry.getName()).matches()
                        && !appLibrary(entry.getName(), parts, title)) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    // Retain an overlap so links crossing a read boundary stay intact.
                    int carry = 0;
                    long consumed = 0;
                    while (left > 0 && scores.size() < 64) {
                        int n = in.read(data, carry, Math.min(left, data.length - carry));
                        if (n < 0) break;
                        left -= n;
                        consumed += n;
                        int end = carry + n;
                        for (int i = 0; i + 12 < end && scores.size() < 64; i++) {
                            if (data[i] != 'g' || data[i+1] != 'i' || data[i+2] != 't'
                                    || data[i+3] != 'h' || data[i+4] != 'u' || data[i+5] != 'b') continue;
                            if (--attempts < 0) return List.of();
                            var link = LINK.matcher(new String(data, i, Math.min(WINDOW, end - i),
                                    StandardCharsets.ISO_8859_1));
                            if (!link.lookingAt() || i + link.end() <= carry) continue;
                            if (i + link.end() == end && entry.getSize() > consumed) continue;
                            String owner = link.group(1);
                            String name = link.group(2).replaceFirst("\\.+$", "").replaceFirst("\\.git$", "");
                            if (name.isEmpty() || name.contains("..") || owner.startsWith("-") || owner.endsWith("-")) continue;
                            String repo = normalize(name);
                            int score = affinity(repo, title, parts, normalize(owner));
                            if (score > 0 && (repo.endsWith("release") || repo.endsWith("releases"))) score += 5;
                            if (score > 0) scores.merge(owner + "/" + name,
                                    score + (link.group(3) == null ? 0 : 3), Math::max);
                        }
                        carry = Math.min(end, WINDOW);
                        System.arraycopy(data, end - carry, data, 0, carry);
                    }
                }
            }
        }
        return scores.keySet().stream().sorted(Comparator.<String>comparingInt(scores::get)
                .reversed().thenComparing(String::compareTo)).limit(2).toList();
    }

    // Native frameworks often compile the project's update URL into lib<app>.so.
    private static boolean appLibrary(String path, String[] parts, String title) {
        if (!path.startsWith("lib/") || !path.endsWith(".so")) return false;
        String library = normalize(path.substring(path.lastIndexOf('/') + 1, path.length() - 3));
        if (title.length() >= 5 && library.contains(title)) return true;
        for (int i = 1; i < parts.length; i++) {
            String part = normalize(parts[i]);
            if (part.length() >= 5 && !GENERIC.contains(part) && library.contains(part)) return true;
        }
        return false;
    }

    // Host apps sometimes link to separate repositories of installable plugins.
    List<String> pluginFeeds(InstalledApp host, PackageInfo info) {
        String key = "plugin:" + host.id();
        String stamp = info.lastUpdateTime + ":";
        String saved = cache.getString(key, "");
        if (saved.startsWith(stamp)) {
            String names = saved.substring(stamp.length());
            return names.isEmpty() ? List.of() : List.of(names.split(","));
        }
        var repos = new java.util.LinkedHashSet<String>();
        try (ZipFile zip = new ZipFile(info.applicationInfo.sourceDir)) {
            int left = LIMIT;
            var entries = zip.entries();
            byte[] data = new byte[65536 + WINDOW];
            while (left > 0 && entries.hasMoreElements() && repos.size() < 4) {
                var entry = entries.nextElement();
                if (!ENTRY.matcher(entry.getName()).matches()) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    int carry = 0;
                    while (left > 0 && repos.size() < 4) {
                        int n = in.read(data, carry, Math.min(left, data.length - carry));
                        if (n < 0) break;
                        left -= n;
                        String chunk = new String(data, 0, carry + n, StandardCharsets.ISO_8859_1);
                        var link = LINK.matcher(chunk);
                        while (link.find() && repos.size() < 4) {
                            if (link.group(3) != null && link.group(2).toLowerCase(Locale.ROOT).contains("plugin")
                                    && !link.group(2).contains("..")) repos.add(link.group(1) + "/" + link.group(2));
                        }
                        carry = Math.min(chunk.length(), WINDOW);
                        System.arraycopy(data, chunk.length() - carry, data, 0, carry);
                    }
                }
            }
            cache.edit().putString(key, stamp + String.join(",", repos)).apply();
        } catch (IOException | RuntimeException unavailable) { return List.of(); }
        return List.copyOf(repos);
    }

    private static int affinity(String repo, String title, String[] parts, String owner) {
        if (repo.length() < 3 || GENERIC.contains(repo)) return 0;
        if (repo.equals(title)) return 10;
        int best = 0;
        for (int i = 1; i < parts.length; i++) {
            String token = normalize(parts[i]);
            if (GENERIC.contains(token) || token.length() < 3) continue;
            if (repo.equals(token)) return 9;
            if (token.length() >= 4 && repo.contains(token)) best = Math.max(best, 6);
            if (token.length() >= 5 && owner.equals(token)) best = Math.max(best, 4);
        }
        if (title.length() >= 5 && repo.contains(title)) best = Math.max(best, 6);
        return best;
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
}

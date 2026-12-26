package io.github.opensourceupdater;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Comparator;
import java.util.function.Consumer;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Optional GitHub search. Results are hints, never accepted without APK inspection. */
final class ReverseLookup {
    private static final Set<String> GENERIC = Set.of("android", "client", "mobile", "plugin",
            "launcher", "github", "release", "browser", "player", "service", "manager");
    private final SharedPreferences cache;
    private final Http http;
    private int remaining = 4;
    private boolean unavailable;
    private long lastRequest;

    ReverseLookup(Context context, Http http) {
        cache = context.getSharedPreferences("repo-search-v1", Context.MODE_PRIVATE);
        this.http = http;
    }

    static boolean validId(String id) {
        return id.matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
                && id.length() <= 200;
    }

    static String keyword(String id, String label) {
        if (!validId(id)) return "";
        String title = label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        String[] parts = id.toLowerCase(Locale.ROOT).split("\\.");
        for (int i = parts.length - 1; i >= 1; i--) {
            String part = parts[i].replace("_", "");
            if (part.length() >= 5 && !GENERIC.contains(part) && title.contains(part)) return part;
        }
        return "";
    }

    static String distinctiveSuffix(String id) {
        if (!validId(id)) return "";
        String suffix = id.substring(id.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return suffix.matches("[a-z][a-z_]{6,38}") && !GENERIC.contains(suffix) ? suffix : "";
    }

    boolean unavailable() { return unavailable; }

    static boolean variant(String id) {
        return id.toLowerCase(Locale.ROOT).matches(".*[._](?:unofficial|fork|community)[a-z0-9_]*$");
    }

    static String labelQuery(String label) {
        String name = label.strip();
        if (!name.matches("[\\p{L}\\p{N} ·._-]{4,48}")) return "";
        return "\"" + name + "\" in:readme fork:true";
    }

    static int affinity(String id, String repo) {
        String name = repo.substring(repo.indexOf('/') + 1).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (name.contains("backup") || name.contains("bakup") || name.contains("adblock")) return 0;
        int score = 0;
        for (String token : id.toLowerCase(Locale.ROOT).split("\\.")) {
            if (token.length() < 5 || GENERIC.contains(token)) continue;
            if (name.equals(token)) return 3;
            if (name.contains(token)) score = 2;
            else if (name.length() >= 6 && token.contains(name)) score = Math.max(1, score);
        }
        return score;
    }

    List<String> cached(String id) {
        String saved = cache.getString(id, "");
        return saved.isEmpty() ? List.of() : List.of(saved.split(","));
    }

    private void save(String id, List<String> repos) {
        cache.edit().putString(id, String.join(",", repos)).putLong("time:" + id,
                System.currentTimeMillis()).apply();
    }

    // Only an explicit CLI bulk request sends every unmatched ID. Keep normal scans bounded.
    int bulk(List<InstalledApp> apps, Consumer<String> status) throws InterruptedException {
        int done = 0;
        while (done < apps.size()) {
            int start = done;
            String special = variant(apps.get(start).id()) ? labelQuery(apps.get(start).label()) : "";
            List<String> terms = new ArrayList<>();
            int length = 0;
            while (done < apps.size() && terms.size() < 6) {
                String id = apps.get(done).id();
                if (done > start && (variant(id) || !special.isEmpty())) break;
                if (length + id.length() + 6 > 230) break;
                terms.add("\"" + id + "\"");
                length += id.length() + 6;
                done++;
            }
            status.accept("GitHub 包名反查 " + start + " / " + apps.size());
            long delay = lastRequest + 7000 - android.os.SystemClock.elapsedRealtime();
            if (delay > 0) Thread.sleep(delay);
            try {
                lastRequest = android.os.SystemClock.elapsedRealtime();
                String query = String.join(" OR ", terms);
                if (!special.isEmpty()) query += " OR " + special;
                else query += " in:name,readme";
                List<String> hits = search(query, 50);
                for (InstalledApp app : apps.subList(start, done)) {
                    String id = app.id();
                    var combined = new LinkedHashSet<String>();
                    if (!special.isEmpty()) hits.stream().limit(2).forEach(combined::add);
                    hits.stream().filter(r -> affinity(id, r) > 0)
                            .sorted(Comparator.<String>comparingInt(r -> affinity(id, r)).reversed())
                            .limit(2).forEach(combined::add);
                    combined.addAll(cached(id));
                    if (!combined.isEmpty()) save(id, combined.stream().limit(4).toList());
                }
            } catch (Exception error) {
                unavailable = true;
                return start;
            }
        }
        return done;
    }

    List<String> find(InstalledApp app, boolean explicit) {
        String id = app.id();
        String common = keyword(id, app.label());
        // Localized titles often have no Latin letters in common with the repository.
        String term = common.isEmpty() && explicit ? distinctiveSuffix(id) : common;
        List<String> previous = cached(id);
        if (!explicit && term.isEmpty() && !(validId(id) && (id.startsWith("io.github.")
                || id.startsWith("com.github.") || id.contains(".xposed.")))) return previous;
        long age = System.currentTimeMillis() - cache.getLong("time:" + id, 0);
        if (remaining <= 0 || (!explicit && age >= 0 && age < TimeUnit.DAYS.toMillis(7))) return previous;
        try {
            var repos = new LinkedHashSet<String>();
            if (explicit && variant(id) && !labelQuery(app.label()).isEmpty()) {
                repos.addAll(search(labelQuery(app.label()), 2));
            }
            repos.addAll(search("\"" + id + "\" in:name,readme", 2));
            if (!term.isEmpty() && repos.stream().noneMatch(r -> affinity(id, r) > 0)) {
                if (remaining == 0) return previous;
                repos.addAll(search(term + " in:name", 3));
            }
            repos.addAll(previous);
            List<String> ranked = repos.stream().sorted(Comparator.<String>comparingInt(
                    r -> affinity(id, r)).reversed()).limit(4).toList();
            save(id, ranked);
            return ranked;
        } catch (Exception failed) {
            // Stop the batch on rate limits or connectivity problems. Never cache as a miss.
            remaining = 0;
            unavailable = true;
            return previous;
        }
    }

    private List<String> search(String query, int limit) throws Exception {
        remaining--;
        String url = "https://api.github.com/search/repositories?per_page=" + Math.max(5, limit) + "&q="
                + URLEncoder.encode(query, StandardCharsets.UTF_8.name());
        try (Http.Response response = http.open(url)) {
            JSONObject result = new JSONObject(Http.text(response.stream(), 512_000));
            if (result.optBoolean("incomplete_results")) throw new java.io.IOException("搜索未完成");
            var items = result.getJSONArray("items");
            List<String> names = new ArrayList<>();
            for (int i = 0; i < items.length() && names.size() < limit; i++) {
                JSONObject item = items.getJSONObject(i);
                String name = item.optString("full_name");
                if (!item.optBoolean("disabled") && !name.contains("..")
                        && name.matches("[A-Za-z0-9_-]{1,39}/[A-Za-z0-9_.-]{1,100}")) names.add(name);
            }
            return names;
        }
    }
}

package io.github.opensourceupdater;

import android.content.Context;
import android.util.AtomicFile;
import android.util.JsonReader;

import java.io.InputStreamReader;
import java.util.TreeSet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

final class Discovery {
    record Directory(Map<String, List<GitHub.Project>> projects, boolean cached) {}

    static Directory community(Context context, Http http) throws Exception {
        AtomicFile cache = new AtomicFile(new File(context.getFilesDir(), "community-sources.json"));
        JSONObject saved = null;
        try {
            saved = new JSONObject(new String(cache.readFully(), StandardCharsets.UTF_8));
            if (System.currentTimeMillis() - saved.getLong("time") < TimeUnit.DAYS.toMillis(1)) {
                return new Directory(projects(saved.getJSONArray("apps")), false);
            }
        } catch (Exception ignored) {
            // The first scan has no public directory yet.
        }
        try {
            JSONArray configs = new JSONArray();
            int pages = 1;
            for (int page = 1; page <= pages; page++) {
                String address = "https://apps.obtainium.imranr.dev/api/apps?limit=200&sort=name&page=" + page;
                JSONObject response;
                try (Http.Response result = http.open(address)) {
                    response = new JSONObject(Http.text(result.stream(), 2_000_000));
                }
                pages = Math.min(12, response.getJSONObject("pagination").getInt("totalPages"));
                JSONArray rows = response.getJSONArray("apps");
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    JSONObject single = row.optJSONObject("config");
                    JSONArray variants = row.optJSONArray("configs");
                    if (single != null) retain(configs, single);
                    if (variants != null) {
                        for (int j = 0; j < variants.length(); j++) retain(configs, variants.getJSONObject(j));
                    }
                }
            }
            JSONObject document = new JSONObject().put("time", System.currentTimeMillis()).put("apps", configs);
            var output = cache.startWrite();
            try {
                output.write(document.toString().getBytes(StandardCharsets.UTF_8));
                cache.finishWrite(output);
            } catch (IOException e) {
                cache.failWrite(output);
                throw e;
            }
            return new Directory(projects(configs), false);
        } catch (Exception error) {
            if (saved == null) throw error;
            return new Directory(projects(saved.getJSONArray("apps")), true);
        }
    }

    static Map<String, GitHub.Project> xposed(Context context, Http http, java.util.Set<String> installed)
            throws Exception {
        AtomicFile cache = new AtomicFile(new File(context.getFilesDir(), "xposed-projects.json"));
        JSONObject saved = null;
        try {
            saved = new JSONObject(new String(cache.readFully(), StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
        if (saved == null || saved.optInt("schema") != 2
                || System.currentTimeMillis() - saved.optLong("time") >= TimeUnit.DAYS.toMillis(1)) {
            try {
                Set<String> names = moduleNames(http);
                JSONObject refreshed = new JSONObject().put("time", System.currentTimeMillis())
                        .put("schema", 2).put("names", new JSONArray(names));
                var output = cache.startWrite();
                try {
                    output.write(refreshed.toString().getBytes(StandardCharsets.UTF_8));
                    cache.finishWrite(output);
                } catch (IOException e) {
                    cache.failWrite(output);
                    throw e;
                }
                saved = refreshed;
            } catch (Exception e) {
                if (saved == null) throw e;
            }
        }
        Map<String, GitHub.Project> results = new HashMap<>();
        JSONArray names = saved.getJSONArray("names");
        for (int i = 0; i < names.length(); i++) {
            String id = names.getString(i);
            if (installed.contains(id)) results.put(id, new GitHub.Project("Xposed-Modules-Repo/" + id, ""));
        }
        return results;
    }

    private static Set<String> moduleNames(Http http) throws IOException {
        String index = "https://raw.githubusercontent.com/rushiranpise/xposed-modules/main/data/repos.json";
        Set<String> names = new TreeSet<>();
        try (Http.Response response = http.open(index);
             JsonReader json = new JsonReader(new InputStreamReader(
                     Http.bounded(response.stream(), 20_000_000), StandardCharsets.UTF_8))) {
            json.beginArray();
            while (json.hasNext()) {
                json.beginObject();
                while (json.hasNext()) {
                    String key = json.nextName();
                    if (("html_url".equals(key) || "org_repo".equals(key))
                            && json.peek() == android.util.JsonToken.STRING) {
                        String id = moduleId(json.nextString());
                        if (id != null) names.add(id);
                    } else json.skipValue();
                }
                json.endObject();
            }
            json.endArray();
            if (names.isEmpty()) throw new IOException("Xposed 目录为空");
        }
        return names;
    }

    static String moduleId(String value) {
        String prefix = "Xposed-Modules-Repo/";
        if (value.startsWith("https://github.com/")) value = value.substring("https://github.com/".length());
        if (!value.startsWith(prefix)) return null;
        String id = value.substring(prefix.length());
        return ReverseLookup.validId(id) ? id : null;
    }

    private static void retain(JSONArray result, JSONObject config) throws Exception {
        String url = config.optString("url");
        String id = config.optString("id");
        String name = config.optString("name");
        String tags = (url + " " + name).toLowerCase(Locale.ROOT);
        if (id.isBlank() || tags.contains("revanced") || tags.contains("patched") || tags.contains("modded")
                || GitHub.from(url, "") == null) return;
        String settings = config.optString("additionalSettings");
        if (!settings.isEmpty()) {
            try {
                JSONObject flags = new JSONObject(settings);
                if (flags.optBoolean("includePrereleases") || flags.optBoolean("trackOnly")) return;
            } catch (org.json.JSONException ignored) {
                return;
            }
        }
        result.put(new JSONObject().put("id", id).put("url", url));
    }

    private static Map<String, List<GitHub.Project>> projects(JSONArray configs) throws Exception {
        Map<String, List<GitHub.Project>> result = new HashMap<>();
        for (int i = 0; i < configs.length(); i++) {
            JSONObject entry = configs.getJSONObject(i);
            GitHub.Project source = GitHub.from(entry.getString("url"), "");
            if (source != null) result.computeIfAbsent(entry.getString("id"), key -> new ArrayList<>()).add(source);
        }
        return result;
    }
}

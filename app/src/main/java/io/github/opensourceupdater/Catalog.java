package io.github.opensourceupdater;

import android.util.AtomicFile;
import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

record Catalog(String id, String name, String base, String fingerprint) {
    static final Catalog[] SOURCES = {
            new Catalog("fdroid", "F-Droid", "https://f-droid.org/repo",
                    "43238d512c1e5eb2d6569f4a3afbf5523418b82e0a3ed1552770abb9a9c9ccab"),
            new Catalog("izzy", "IzzyOnDroid", "https://apt.izzysoft.de/fdroid/repo",
                    "3bf0d6abfeae2f401707b6d966be743bf0eee49c2561b9ba39073711f628937a")
    };

    record Snapshot(long time, String scope, JSONObject packages) {}

    Snapshot sync(Http http, File directory, Set<String> installed) throws Exception {
        Snapshot previous = cached(directory);
        String scope = Crypto.hex(Crypto.sha256().digest(
                String.join("\n", new TreeSet<>(installed)).getBytes(StandardCharsets.UTF_8)));
        JSONObject entry = entry(http, directory);
        long time = entry.getLong("timestamp");
        if (time <= 0 || (previous != null && time < previous.time())) {
            throw new IOException("仓库索引已回退");
        }
        Snapshot matching = previous != null && scope.equals(previous.scope()) ? previous : null;
        if (matching != null && time == matching.time()) return matching;

        JSONObject patches = entry.optJSONObject("diffs");
        JSONObject diff = matching == null || patches == null ? null
                : patches.optJSONObject(Long.toString(matching.time()));
        JSONObject result = null;
        if (diff != null) {
            try {
                JSONObject changes = readIndex(http, diff, installed);
                result = merge(matching.packages(), changes);
            } catch (IOException | JSONException ignored) {
                // The repository can rotate old diffs while a refresh is in progress.
            }
        }
        if (result == null) {
            result = readIndex(http, entry.getJSONObject("index"), installed);
        }
        Snapshot snapshot = new Snapshot(time, scope, result);
        store(directory, snapshot);
        return snapshot;
    }

    Snapshot cached(File directory) {
        AtomicFile cache = cache(directory);
        try {
            JSONObject content = new JSONObject(new String(cache.readFully(), StandardCharsets.UTF_8));
            return new Snapshot(content.getLong("time"), content.getString("scope"),
                    content.getJSONObject("packages"));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private AtomicFile cache(File directory) {
        return new AtomicFile(new File(directory, id + ".json"));
    }

    private void store(File directory, Snapshot snapshot) throws Exception {
        JSONObject content = new JSONObject();
        content.put("time", snapshot.time());
        content.put("scope", snapshot.scope());
        content.put("packages", snapshot.packages());
        byte[] bytes = content.toString().getBytes(StandardCharsets.UTF_8);
        AtomicFile cache = cache(directory);
        var stream = cache.startWrite();
        try {
            stream.write(bytes);
            cache.finishWrite(stream);
        } catch (IOException | RuntimeException e) {
            cache.failWrite(stream);
            throw e;
        }
    }

    Catalog at(String address) {
        return new Catalog(id, name, address, fingerprint);
    }

    private JSONObject entry(Http http, File directory) throws Exception {
        File file = File.createTempFile(id + "-entry-", ".jar", directory);
        try {
            try (Http.Response response = http.open(base + "/entry.jar");
                 FileOutputStream output = new FileOutputStream(file)) {
                output.write(Http.read(response.stream(), 256 * 1024));
            }
            // The manifest can appear after entry.json in an F-Droid JAR.
            try (JarFile jar = new JarFile(file, true)) {
                JarEntry part = jar.getJarEntry("entry.json");
                if (part == null) throw new IOException("缺少签名目录");
                byte[] bytes = Http.read(jar.getInputStream(part), 256 * 1024);
                Certificate[] certificates = part.getCertificates();
                if (certificates != null && certificates.length == 1) {
                    String hash = Crypto.hex(Crypto.sha256().digest(certificates[0].getEncoded()));
                    if (fingerprint.equals(hash)) {
                        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    }
                }
                throw new IOException("仓库签名不匹配");
            }
        } finally {
            file.delete();
        }
    }

    private JSONObject readIndex(Http http, JSONObject pointer, Set<String> installed) throws Exception {
        long size = pointer.getLong("size");
        String hash = Crypto.hash(pointer.getString("sha256"));
        String path = pointer.getString("name");
        if (size < 1 || size > 200_000_000 || hash.isEmpty()
                || !path.matches("/(?:index-v2\\.json|diff/[0-9]+\\.json)")) {
            throw new IOException("索引文件信息无效");
        }
        JSONObject result = new JSONObject();
        MessageDigest digest = Crypto.sha256();
        try (Http.Response response = http.open(base + path);
             InputStreamReader input = new InputStreamReader(new DigestInputStream(
                     Http.bounded(response.stream(), size), digest), StandardCharsets.UTF_8);
             JsonReader json = new JsonReader(input)) {
            json.beginObject();
            while (json.hasNext()) {
                String name = json.nextName();
                if ("packages".equals(name) && json.peek() == JsonToken.BEGIN_OBJECT) {
                    json.beginObject();
                    while (json.hasNext()) {
                        String id = json.nextName();
                        if (installed.contains(id)) result.put(id, readValue(json));
                        else json.skipValue();
                    }
                    json.endObject();
                } else {
                    json.skipValue();
                }
            }
            json.endObject();
            if (json.peek() != JsonToken.END_DOCUMENT || !hash.equals(Crypto.hex(digest.digest()))) {
                throw new IOException("索引内容与签名目录不匹配");
            }
        }
        return result;
    }

    private static Object readValue(JsonReader json) throws Exception {
        return switch (json.peek()) {
            case BEGIN_OBJECT -> {
                JSONObject value = new JSONObject();
                json.beginObject();
                while (json.hasNext()) value.put(json.nextName(), readValue(json));
                json.endObject();
                yield value;
            }
            case BEGIN_ARRAY -> {
                JSONArray value = new JSONArray();
                json.beginArray();
                while (json.hasNext()) value.put(readValue(json));
                json.endArray();
                yield value;
            }
            case NUMBER -> {
                String number = json.nextString();
                if (number.matches("-?[0-9]+")) yield Long.parseLong(number);
                yield Double.parseDouble(number);
            }
            case BOOLEAN -> json.nextBoolean();
            case NULL -> {
                json.nextNull();
                yield JSONObject.NULL;
            }
            default -> json.nextString();
        };
    }

    static JSONObject merge(JSONObject base, JSONObject changes) throws JSONException {
        JSONObject merged = new JSONObject();
        Iterator<String> keys = base.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            merged.put(key, base.get(key));
        }
        keys = changes.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = changes.get(key);
            if (value == JSONObject.NULL) {
                merged.remove(key);
            } else if (value instanceof JSONObject object && base.optJSONObject(key) != null) {
                merged.put(key, merge(base.optJSONObject(key), object));
            } else {
                merged.put(key, value);
            }
        }
        return merged;
    }

    Candidate candidate(JSONObject raw) {
        JSONObject file = raw.optJSONObject("file");
        JSONObject manifest = raw.optJSONObject("manifest");
        if (file == null || manifest == null) return null;
        String path = file.optString("name");
        String hash = Crypto.hash(file.optString("sha256"));
        long size = file.optLong("size", -1);
        long code = manifest.optLong("versionCode", -1);
        if (!path.matches("/[A-Za-z0-9._+%()@-]+\\.apk") || hash.isEmpty() || code < 0 || size < 1
                || size > Download.MAX_APK_BYTES) return null;
        JSONObject signer = manifest.optJSONObject("signer");
        Set<String> signers = new HashSet<>();
        for (String value : strings(signer == null ? null : signer.optJSONArray("sha256"))) {
            String normalized = Crypto.hash(value);
            if (!normalized.isEmpty()) signers.add(normalized);
        }
        if (signers.isEmpty()) return null;
        return new Candidate(name, base + path, manifest.optString("versionName", Long.toString(code)),
                code, size, hash, Set.copyOf(signers),
                ReleaseTime.from(raw.optLong("added"), ReleaseTime.Kind.INDEXED));
    }

    static boolean deviceCompatible(JSONObject raw) {
        JSONObject manifest = raw.optJSONObject("manifest");
        if (manifest == null) return false;
        JSONObject sdk = manifest.optJSONObject("usesSdk");
        if (sdk != null && (sdk.optInt("minSdkVersion", 1) > android.os.Build.VERSION.SDK_INT
                || sdk.optInt("maxSdkVersion", Integer.MAX_VALUE) < android.os.Build.VERSION.SDK_INT)) {
            return false;
        }
        Set<String> abis = strings(manifest.optJSONArray("nativecode"));
        if (abis.isEmpty()) return true;
        for (String abi : android.os.Build.SUPPORTED_ABIS) {
            if (abis.contains(abi)) return true;
        }
        return false;
    }

    private static Set<String> strings(JSONArray array) {
        Set<String> values = new HashSet<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) values.add(array.optString(i));
        }
        return values;
    }
}

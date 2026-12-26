package io.github.opensourceupdater;

import android.os.Build;

import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class DirectSources {
    record Source(String name, String homepage, String address, String linkPattern) {
        Source(String name, String homepage, String address) { this(name, homepage, address, ""); }
    }

    private static final Pattern MT_DATE = Pattern.compile("发布时间[：:]\\s*(\\d{4}-\\d{2}-\\d{2})");

    static final Map<String, Source> APPS = Map.ofEntries(
            Map.entry("com.epicgames.portal", new Source("Epic Games 官网",
                    "https://store.epicgames.com/zh-CN/mobile", "https://installer.ega.ol.epicgames.com/download")),
            Map.entry("com.tongyi.intl", new Source("千问官网", "https://www.qwen.ai/",
                    "https://download.qwen.ai/android/Qwen_release.apk")),
            Map.entry("com.deepseek.chat", new Source("DeepSeek 官网", "https://www.deepseek.com/",
                    "https://download.deepseek.com/apk/deepseek.apk")),
            Map.entry("com.taptap", new Source("TapTap 官网", "https://www.taptap.cn/download",
                    "https://pub.taptapdada.com/api/version/v2/56aef1a629826/228003000/default/zh-CN")),
            Map.entry("com.qooapp.qoohelper", new Source("QooApp 官网", "https://apps.qoo-app.com/en/app/880",
                    "https://d.qoo-apk.com/QooApp.apk")),
            Map.entry("com.coolapk.market", new Source("酷安官网", "https://www.coolapk.com/",
                    "https://www.coolapk.com/", "https://dl\\.coolapk\\.com/down\\?pn=com\\.coolapk\\.market[^\"']+")),
            Map.entry("io.taowen.arlinux", new Source("ARLinux 官网", "https://www.arlinux.com/download/",
                    "https://www.arlinux.com/download/",
                    "https://download\\.largedroid\\.com/android/arlinux-v[^\"'<> ]+\\.apk")),
            Map.entry("bin.mt.plus", new Source("MT 管理器官网", "https://mt.cc/download/",
                    "https://mt.cc/download/", "https://pan\\.mt2\\.cn/apk/[0-9]+(?=\\\")")),
            Map.entry("com.moondroplab.moondrop.moondrop_app", new Source("水月雨官网",
                    "https://moondroplab.com/cn/download", "https://download.moondroplab.com/moondroplink/android-release.apk")),
            Map.entry("cyou.joiplay.joiplay", new Source("JoiPlay 官网", "https://www.joiplay.net/#downloads", "")),
            Map.entry("com.microsoft.math", new Source("微软官网", "https://mathsolver.microsoft.com/", ""))
    );

    static ReleaseCheck check(Http http, InstalledApp app, Source source)
            throws Exception {
        if (source.address().isEmpty()) return ReleaseCheck.EMPTY;
        String apk = source.address();
        String hint = "";
        long knownCode = -1;
        long size = -1;
        ReleaseTime releaseTime = null;
        if (source.address().startsWith("https://pub.taptapdada.com/api/version/")) {
            try (Http.Response response = http.open(source.address())) {
                JSONObject result = new JSONObject(Http.text(response.stream(), 256_000));
                apk = result.getString("update_url");
                hint = result.getString("version_name");
                knownCode = result.getLong("code");
                size = result.optLong("file_size", -1);
                if (!apk.startsWith("https://rls.tapurl.com/")) return ReleaseCheck.EMPTY;
                releaseTime = ReleaseTime.from(result.optLong("update_time"), ReleaseTime.Kind.PUBLISHED);
            }
        } else if (!source.linkPattern().isEmpty()) {
            try (Http.Response response = http.open(source.address())) {
                String page = Http.text(response.stream(), 5_000_000);
                var match = Pattern.compile(source.linkPattern(), Pattern.CASE_INSENSITIVE).matcher(page);
                if (!match.find()) return ReleaseCheck.EMPTY;
                apk = match.group().replace("&amp;", "&").replace("&#38;", "&");
                if (app.id().equals("bin.mt.plus")) {
                    var date = MT_DATE.matcher(page);
                    if (date.find()) releaseTime = ReleaseTime.publishedDay(date.group(1));
                }
            }
        }
        var candidate = new Candidate(source.name(), apk, hint, knownCode, size, "", Set.of(), releaseTime);
        Candidate latest = verifyVersion(http, app, candidate);
        if (latest == null) return ReleaseCheck.EMPTY;
        return new ReleaseCheck(latest.release(), newer(latest, app) ? List.of(latest) : List.of());
    }

    static Candidate verifyVersion(Http http, InstalledApp app, Candidate item)
            throws IOException {
        return verifyVersion(http, app, item, false);
    }

    static Candidate verifyVersion(Http http, InstalledApp app, Candidate item, boolean inspectSigner)
            throws IOException {
        URL url = new URL(item.url());
        if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null) {
            throw new IOException("来源必须提供公开 HTTPS 下载");
        }
        ApkMetadata.Metadata meta;
        try {
            meta = ApkMetadata.peek(http, item.url(), inspectSigner ? app : null);
        } catch (IOException error) {
            // Some CDNs only serve whole files. Keep explicit version hints for install-time verification.
            if (item.code() >= 0 || GitHub.compare(item.version(), app.version()) > 0) {
                return item;
            }
            throw error;
        }
        if (meta == null || !app.id().equals(meta.packageName()) || meta.minSdk() > Build.VERSION.SDK_INT) return null;
        ReleaseTime time = item.releaseTime() == null
                ? ReleaseTime.from(meta.modified(), ReleaseTime.Kind.MODIFIED) : item.releaseTime();
        return new Candidate(item.source(), item.url(),
                meta.version() == null ? Long.toString(meta.code()) : meta.version(),
                meta.code(), meta.size(), item.sha256(), item.signers(), time);
    }

    static boolean newer(Candidate item, InstalledApp app) {
        return item.code() >= 0 ? item.code() > app.code() : GitHub.compare(item.version(), app.version()) > 0;
    }
}

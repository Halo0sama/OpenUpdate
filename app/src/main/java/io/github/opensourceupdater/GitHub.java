package io.github.opensourceupdater;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class GitHub {
    record Project(String host, String repository, String license) {
        Project(String repository, String license) { this("github.com", repository, license); }
        String url() { return "https://" + host + "/" + repository; }
        String name() {
            return switch (host) {
                case "gitlab.com" -> "GitLab";
                case "codeberg.org" -> "Codeberg";
                default -> repository.startsWith("Xposed-Modules-Repo/") ? "Xposed 仓库" : "GitHub";
            };
        }
    }

    static final Map<String, Project> PROJECTS = Map.ofEntries(
            Map.entry("com.ai.assistance.operit", new Project("AAswordman/Operit", "LGPL-3.0")),
            Map.entry("com.tungsten.fcl", new Project("FCL-Team/FoldCraftLauncher", "GPL-3.0")),
            Map.entry("com.movtery.zalithlauncher.v2",
                    new Project("ZalithLauncher/ZalithLauncher2", "GPL-3.0")),
            Map.entry("li.songe.gkd", new Project("gkd-kit/gkd", "GPL-3.0")),
            Map.entry("org.flos.phira", new Project("TeamFlos/phira", "GPL-3.0")),
            Map.entry("com.rosan.installer.x.revived",
                    new Project("wxxsfxyzm/InstallerX-Revived", "GPL-3.0")),
            Map.entry("moe.ouom.neriplayer", new Project("cwuom/NeriPlayer", "GPL-3.0")),
            Map.entry("com.xyoye.dandanplay",
                    new Project("xyoye/DanDanPlayForAndroid", "Apache-2.0")),
            Map.entry("com.adguard.android", new Project("AdguardTeam/AdguardForAndroid", "")),
            Map.entry("tool.xfy9326.milink.nfc", new Project("XFY9326/MiLinkNFC", "MIT")),
            Map.entry("com.moefactory.bettermiuiexpress", new Project("Robotxm/BetterMiuiExpress", "GPL-3.0")),
            Map.entry("com.limelight", new Project("moonlight-stream/moonlight-android", "GPL-3.0")),
            Map.entry("com.predidit.kazumi", new Project("Predidit/Kazumi", "GPL-3.0"))
    );
    private static final Pattern HOSTED = Pattern.compile(
            "^https://(github\\.com|gitlab\\.com|codeberg\\.org)/([A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+?)(?:\\.git)?/?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern VERSION = Pattern.compile(
            "^(?:[a-z][a-z-]*-)?[vV]?(\\d{1,8}(?:\\.\\d{1,8}){1,4})(?:[-.+_].*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NERI = Pattern.compile(
            "^(?:NeriPlayer-)?[a-f0-9]{8,40}\\.(\\d{8})$", Pattern.CASE_INSENSITIVE);
    private static final Pattern APK_LINK = Pattern.compile("href=\"([^\"]+\\.apk)\"",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELEASE_DATE = Pattern.compile(
            "released\\s+this\\s*<relative-time\\b[^>]*\\bdatetime=\"([^\"]+)\"");
    private static final Pattern EXCLUDED = Pattern.compile(
            "(?:^|[-_.])(?:debug|nightly|unsigned|test|split|xapk|apkm|androidtest)(?:$|[-_.])");

    static Project from(String url, String license) {
        var match = HOSTED.matcher(url);
        if (!match.matches() || match.group(2).contains("..")
                || match.group(2).contains("/-/")) return null;
        String host = match.group(1).toLowerCase(Locale.ROOT);
        String repo = match.group(2);
        if (!host.equals("gitlab.com") && repo.split("/").length != 2) return null;
        return new Project(host, repo, license);
    }

    ReleaseCheck check(Http http, Project project, InstalledApp app) throws Exception {
        if (!project.host().equals("github.com")) return checkApi(http, project, app);
        return checkGitHub(http, project, app, false);
    }

    ReleaseCheck checkEmbedded(Http http, Project project, InstalledApp app) throws Exception {
        return checkGitHub(http, project, app, true);
    }

    private ReleaseCheck checkGitHub(Http http, Project project, InstalledApp app,
                                     boolean requireManifest) throws Exception {
        String repository = project.repository();
        String tag;
        ReleaseTime time;
        try (Http.Response response = http.open(project.url() + "/releases/latest")) {
            String path = response.finalUrl().getPath();
            String[] segments = path.split("/");
            if ("github.com".equalsIgnoreCase(response.finalUrl().getHost())
                    && segments.length == 6 && "releases".equals(segments[3])
                    && "tag".equals(segments[4]) && segments[5].matches("[A-Za-z0-9_.%+~-]+")) {
                repository = segments[1] + "/" + segments[2];
                tag = segments[5];
                var stamp = RELEASE_DATE.matcher(Http.text(response.stream(), 5_000_000));
                time = stamp.find() ? ReleaseTime.published(stamp.group(1)) : null;
            } else {
                return ReleaseCheck.EMPTY;
            }
        } catch (IOException e) {
            if ("HTTP 404".equals(e.getMessage())) return ReleaseCheck.EMPTY;
            throw e;
        }
        if (!requireManifest && (versionLabel(tag).equalsIgnoreCase(versionLabel(app.version()))
                || tag.equals("NeriPlayer-" + app.version()))) {
            return new ReleaseCheck(new ReleaseInfo(app.version(), project.name(), -1, time), List.of());
        }

        ReleaseCheck release = githubAssets(http, project, app, repository, tag, time, requireManifest);
        if (release.latest() != null || !otherPlatform(tag)) return release;
        // A project can mark an iOS/desktop build as latest even when Android ships independently.
        try (Http.Response response = http.open("https://github.com/" + repository + "/releases")) {
            String page = Http.text(response.stream(), 5_000_000);
            String section = androidSection(page);
            if (section == null) return release;
            var alt = ANDROID_TAG.matcher(section);
            if (!alt.find()) return release;
            var date = Pattern.compile("<relative-time[^>]+datetime=\"([^\"]+)\"").matcher(section);
            ReleaseTime published = date.find() ? ReleaseTime.published(date.group(1)) : null;
            return githubAssets(http, project, app, repository, alt.group(1), published, true);
        }
    }

    private static final Pattern ANDROID_TAG = Pattern.compile(
            "/releases/tag/([A-Za-z0-9_.%+~-]+)\"");
    private static boolean otherPlatform(String tag) {
        return tag.toLowerCase(Locale.ROOT).matches(".*(?:^|[-_.])(ios|desktop|windows|win|macos|linux|web)(?:[-_.]|$).*");
    }

    static String androidSection(String page) {
        for (String section : page.split("<section ", 14)) {
            if (!section.startsWith("id=\"release-") || !section.contains("</section>")) continue;
            section = section.substring(0, section.indexOf("</section>"));
            var link = ANDROID_TAG.matcher(section);
            if (!link.find() || section.toLowerCase(Locale.ROOT).contains("pre-release")) continue;
            String tag = link.group(1).toLowerCase(Locale.ROOT);
            if (tag.matches(".*(?:^|[-_.])android(?:[-_.]|$).*") && !isPreview(tag)) return section;
        }
        return null;
    }

    static int assetAffinity(String filename, String id, String label) {
        String file = filename.toLowerCase(Locale.ROOT).replaceFirst("\\.apk$", "").replaceAll("[^a-z0-9]", "");
        if (file.length() < 4) return 0;
        String title = label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        String pkg = id.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (file.equals(title) || pkg.endsWith(file)) return 200;
        int score = 0;
        for (String token : filename.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (token.length() >= 4 && (title.contains(token) || pkg.contains(token))) score += 20;
        }
        return Math.min(score, 100);
    }

    private ReleaseCheck githubAssets(Http http, Project project, InstalledApp app, String repository,
                                       String tag, ReleaseTime time, boolean requireManifest) throws Exception {
        String path = "/" + repository + "/releases/download/" + tag + "/";
        List<Asset> assets = new ArrayList<>();
        try (Http.Response response = http.open("https://github.com/" + repository
                + "/releases/expanded_assets/" + tag)) {
            var links = APK_LINK.matcher(Http.text(response.stream(), 4_000_000));
            while (links.find()) {
                String link = links.group(1);
                if (!link.regionMatches(true, 0, path, 0, path.length())) continue;
                String filename = link.substring(path.length());
                if (!filename.matches("[A-Za-z0-9._%+()@~-]+\\.apk")) continue;
                int score = assetScore(filename);
                if (score >= 0 && requireManifest) {
                    int affinity = assetAffinity(filename, app.id(), app.label());
                    if (app.id().contains(".plugin.") && affinity == 0
                            && repository.toLowerCase(Locale.ROOT).contains("plugin")) continue;
                    score += affinity;
                }
                if (app.id().equals("com.adguard.android") && filename.startsWith("adguard-tv-")) continue;
                if (score >= 0) assets.add(new Asset("https://github.com" + link, score));
            }
        }
        return verifiedAssets(http, project, app, tag, time, assets, requireManifest);
    }

    private ReleaseCheck checkApi(Http http, Project project, InstalledApp app)
            throws Exception {
        boolean gitlab = project.host().equals("gitlab.com");
        String resource = gitlab ? "https://gitlab.com/api/v4/projects/"
                + URLEncoder.encode(project.repository(), StandardCharsets.UTF_8.name())
                + "/releases/permalink/latest"
                : "https://codeberg.org/api/v1/repos/" + project.repository() + "/releases/latest";
        JSONObject release;
        try (Http.Response response = http.open(resource)) {
            release = new JSONObject(Http.text(response.stream(), 2_000_000));
        } catch (Http.Status e) {
            if (e.code == 404) return ReleaseCheck.EMPTY;
            throw e;
        }
        String tag = release.optString("tag_name");
        if (tag.isBlank() || isPreview(tag) || release.optBoolean("prerelease")
                || release.optBoolean("draft")) return ReleaseCheck.EMPTY;
        ReleaseTime time = ReleaseTime.published(release.optString(gitlab ? "released_at" : "published_at"));
        if (versionLabel(tag).equalsIgnoreCase(versionLabel(app.version()))) {
            return new ReleaseCheck(new ReleaseInfo(app.version(), project.name(), -1, time), List.of());
        }
        JSONObject group = release.optJSONObject("assets");
        JSONArray links = gitlab ? group == null ? null : group.optJSONArray("links")
                : release.optJSONArray("assets");
        if (links == null) return ReleaseCheck.EMPTY;
        List<Asset> assets = new ArrayList<>();
        for (int i = 0; i < links.length(); i++) {
            JSONObject link = links.optJSONObject(i);
            if (link == null) continue;
            String address = gitlab ? link.optString("direct_asset_url", link.optString("url"))
                    : link.optString("browser_download_url");
            if (!address.startsWith("https://")) continue;
            String path = new URL(address).getPath();
            String filename = path.substring(path.lastIndexOf('/') + 1);
            if (!filename.toLowerCase(Locale.ROOT).endsWith(".apk")) filename = link.optString("name");
            if (!filename.toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
            int score = assetScore(filename);
            if (score >= 0) assets.add(new Asset(address, score));
        }
        return verifiedAssets(http, project, app, tag, time, assets, false);
    }

    private ReleaseCheck verifiedAssets(Http http, Project project, InstalledApp app,
                                        String tag, ReleaseTime time, List<Asset> assets, boolean requireManifest) {
        assets.sort(Comparator.comparingInt(Asset::score).reversed());
        long moduleCode = -1;
        String name = versionLabel(tag);
        if (!requireManifest && project.name().equals("Xposed 仓库") && tag.matches("[0-9]{1,12}-.+")) {
            int divider = tag.indexOf('-');
            moduleCode = Long.parseLong(tag.substring(0, divider));
            name = tag.substring(divider + 1);
            if (isPreview(name)) return ReleaseCheck.EMPTY;
            if (moduleCode <= app.code()) {
                return new ReleaseCheck(new ReleaseInfo(name, project.name(), moduleCode, time), List.of());
            }
        }
        List<Candidate> candidates = new ArrayList<>();
        for (Asset asset : assets.subList(0, Math.min(3, assets.size()))) {
            try {
                Candidate item = DirectSources.verifyVersion(http, app,
                        new Candidate(project.name(), asset.path(), name, moduleCode, -1, "", Set.of(), time), requireManifest);
                if (item != null && (!requireManifest || item.code() >= 0)) {
                    candidates.add(item);
                    if (requireManifest && app.id().contains(".plugin.") && assets.size() > 3
                            && asset.score() >= 200) break;
                }
            } catch (IOException e) {
                android.util.Log.d("OpenUpdate", "Could not read APK release metadata for " + app.id(), e);
            }
        }
        Candidate latest = candidates.stream().max(Comparator.comparingLong(Candidate::code)).orElse(null);
        if (latest == null) return ReleaseCheck.EMPTY;
        return new ReleaseCheck(latest.release(),
                candidates.stream().filter(item -> DirectSources.newer(item, app)).toList());
    }

    static String versionLabel(String tag) {
        return tag.replaceFirst("^[vV](?=\\d)", "");
    }

    private record Asset(String path, int score) {}

    private static int assetScore(String filename) {
        String name = filename.toLowerCase(Locale.ROOT);
        if (EXCLUDED.matcher(name).find() || name.startsWith("config.")) return -1;
        String abi = "";
        if (name.contains("arm64") || name.contains("aarch64")) abi = "arm64-v8a";
        else if (name.contains("armeabi") || name.contains("armv7")) abi = "armeabi-v7a";
        else if (name.contains("x86_64") || name.contains("x86-64")) abi = "x86_64";
        else if (name.contains("x86")) abi = "x86";
        if (abi.isEmpty()) {
            return name.contains("universal") || name.contains("-all.") ? 50 : 25;
        }
        String[] supported = android.os.Build.SUPPORTED_ABIS;
        for (int i = 0; i < supported.length; i++) {
            if (abi.equals(supported[i])) return 100 - i;
        }
        return -1;
    }

    static int compare(String left, String right) {
        var a = VERSION.matcher(left);
        var b = VERSION.matcher(right);
        if (!a.matches() || !b.matches()) {
            var leftNeri = NERI.matcher(left);
            var rightNeri = NERI.matcher(right);
            if (!leftNeri.matches() || !rightNeri.matches()) return 0;
            return neriDate(leftNeri.group(1), rightNeri.group(1));
        }
        String[] x = a.group(1).split("\\.");
        String[] y = b.group(1).split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int comparison = Integer.compare(i < x.length ? Integer.parseInt(x[i]) : 0,
                    i < y.length ? Integer.parseInt(y[i]) : 0);
            if (comparison != 0) return comparison;
        }
        return Boolean.compare(isPreview(right), isPreview(left));
    }

    private static int neriDate(String left, String right) {
        int a = Integer.parseInt(left);
        int b = Integer.parseInt(right);
        int aMonth = a / 1_000_000;
        int bMonth = b / 1_000_000;
        if (aMonth <= 2 && bMonth >= 11) return 1;
        if (bMonth <= 2 && aMonth >= 11) return -1;
        return Integer.compare(a, b);
    }

    static boolean isPreview(String version) {
        return version.toLowerCase(Locale.ROOT)
                .matches(".*(?:[-._ ](?:alpha|beta|rc|nightly|preview|dev|canary|snapshot)[-.0-9_ ]*).*");
    }
}

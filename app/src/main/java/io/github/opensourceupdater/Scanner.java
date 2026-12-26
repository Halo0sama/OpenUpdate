package io.github.opensourceupdater;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.json.JSONObject;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

final class Scanner {
    private final Context context;
    private final ExecutorService network;

    Scanner(Context context, ExecutorService network) {
        this.context = context;
        this.network = network;
    }

    ScanResult scan(Http http, StoreLookup shops, boolean upstreamEnabled, boolean reverse, String lookupId, Map<String, String> custom,
                    Set<String> ignored, java.util.function.Consumer<String> status) throws Exception {
        PackageManager pm = context.getPackageManager();
        Map<String, InstalledApp> installed = new LinkedHashMap<>();
        Map<String, PackageInfo> local = new LinkedHashMap<>();
        int total = 0;
        int storeExcluded = 0;
        for (PackageInfo info : pm.getInstalledPackages(PackageManager.GET_SIGNING_CERTIFICATES)) {
            if (info.applicationInfo == null || context.getPackageName().equals(info.packageName)) continue;
            total++;
            InstalledApp app = InstalledApp.from(pm, info);
            if (app.storeManaged()) storeExcluded++;
            else {
                installed.put(info.packageName, app);
                if ((info.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
                        && !ignored.contains(app.id())) local.put(app.id(), info);
            }
        }

        status.accept("正在同步仓库和发布目录…");
        List<String> problems = new ArrayList<>();
        List<Future<Feed>> feeds = new ArrayList<>();
        for (Catalog catalog : Catalog.SOURCES) {
            feeds.add(network.submit(() -> sync(catalog, http, installed.keySet())));
        }
        Future<Discovery.Directory> directory = upstreamEnabled
                ? network.submit(() -> Discovery.community(context, http)) : null;
        Future<Map<String, GitHub.Project>> xposed = upstreamEnabled
                ? network.submit(() -> Discovery.xposed(context, http, installed.keySet())) : null;
        int online = 0;
        Map<String, Match> matches = new LinkedHashMap<>();
        for (Future<Feed> future : feeds) {
            Feed feed = future.get();
            if (feed.problem().isEmpty()) online++;
            else problems.add(feed.problem());
            if (feed.snapshot() == null) continue;
            JSONObject packages = feed.snapshot().packages();
            for (InstalledApp app : installed.values()) {
                JSONObject raw = packages.optJSONObject(app.id());
                if (raw != null) merge(matches, app, feed.catalog(), raw);
            }
        }

        Map<String, List<GitHub.Project>> community = Map.of();
        if (directory != null) {
            try {
                Discovery.Directory list = directory.get();
                community = list.projects();
                if (list.cached()) problems.add("社区目录使用上次缓存");
                else online++;
            } catch (Exception e) {
                problems.add("社区发布目录暂未同步");
                android.util.Log.w("OpenUpdate", "Community sources", e);
            }
        }
        Map<String, GitHub.Project> moduleRepos = Map.of();
        if (xposed != null) {
            try {
                moduleRepos = xposed.get();
                online++;
            } catch (Exception e) {
                problems.add("Xposed 模块目录暂未同步");
                android.util.Log.w("OpenUpdate", "Xposed sources", e);
            }
        }

        for (InstalledApp app : installed.values()) {
            GitHub.Project official = GitHub.PROJECTS.get(app.id());
            if (app.id().equals("moe.shizuku.privileged.api") && app.version().contains("thedjchi")) {
                official = new GitHub.Project("thedjchi/Shizuku", "Apache-2.0");
            }
            if (official != null) match(matches, app).add(official);
            GitHub.Project module = moduleRepos.get(app.id());
            if (module != null) match(matches, app).add(module);
            for (GitHub.Project project : community.getOrDefault(app.id(), List.of())) {
                match(matches, app).add(project);
            }
            DirectSources.Source site = DirectSources.APPS.get(app.id());
            if (site != null) match(matches, app).add(site);
            String binding = custom.get(app.id());
            if (binding != null) {
                GitHub.Project project = GitHub.from(binding, "");
                if (project != null) match(matches, app).add(project);
                else match(matches, app).add(new DirectSources.Source("自定义来源", binding, binding));
            }
        }

        if (upstreamEnabled) {
            status.accept("正在从本机应用查找项目链接…");
            EmbeddedProjects embedded = new EmbeddedProjects(context);
            List<Callable<Match>> tasks = new ArrayList<>();
            for (var entry : local.entrySet()) {
                if (matches.containsKey(entry.getKey())) continue;
                InstalledApp app = installed.get(entry.getKey());
                tasks.add(() -> discover(http, app, embedded.find(app, entry.getValue())));
            }
            for (Future<Match> pending : network.invokeAll(tasks)) {
                Match found = pending.get();
                if (found != null) matches.put(found.app.id(), found);
            }
        }
        if (upstreamEnabled && reverse && local.keySet().stream()
                .anyMatch(id -> id.contains(".plugin.") && !matches.containsKey(id))) {
            EmbeddedProjects embedded = new EmbeddedProjects(context);
            var feedsByHost = new java.util.LinkedHashSet<String>();
            for (String id : local.keySet()) {
                Match host = matches.get(id);
                if (host == null || host.projects.isEmpty() || id.contains(".plugin.")) continue;
                feedsByHost.addAll(embedded.pluginFeeds(host.app, local.get(id)));
            }
            List<Callable<Match>> plugins = new ArrayList<>();
            for (String id : local.keySet()) {
                if (id.contains(".plugin.") && !matches.containsKey(id)) {
                    plugins.add(() -> discover(http, installed.get(id), feedsByHost.stream().limit(4).toList()));
                }
            }
            for (Future<Match> pending : network.invokeAll(plugins)) {
                Match found = pending.get();
                if (found != null) matches.put(found.app.id(), found);
            }
        }
        if (upstreamEnabled && (reverse || !lookupId.isEmpty())) {
            status.accept("正在按包名反查 GitHub 项目…");
            ReverseLookup lookup = new ReverseLookup(context, http);
            List<Callable<Match>> searches = new ArrayList<>();
            boolean bulk = lookupId.equals("all");
            List<InstalledApp> missing = local.keySet().stream().filter(id -> !matches.containsKey(id))
                    .filter(ReverseLookup::validId).map(installed::get)
                    .sorted(Comparator.comparing(InstalledApp::id)).toList();
            if (bulk) {
                int searched = lookup.bulk(missing, status);
                if (searched < missing.size()) problems.add("批量反查完成 " + searched + "/" + missing.size());
            }
            // Project links in a sibling app are only search hints. Require both the same
            // package namespace and installed signing identities before trying the owner.
            var owners = new java.util.HashMap<String, Set<String>>();
            for (Match known : matches.values()) {
                if (known.app.signers().isEmpty() || !known.upstreamChecked) continue;
                for (GitHub.Project project : known.projects.values()) {
                    if (project.host().equals("github.com")) {
                        owners.computeIfAbsent(family(known.app), key -> new java.util.TreeSet<>())
                                .add(project.repository().split("/")[0]);
                    }
                }
            }
            for (InstalledApp app : missing) {
                boolean selected = app.id().equals(lookupId);
                if (!reverse && !selected) continue;
                List<String> repositories = bulk || (!lookupId.isEmpty() && !selected)
                        ? lookup.cached(app.id()) : lookup.find(app, selected);
                var candidates = new java.util.LinkedHashSet<>(repositories);
                String suffix = ReverseLookup.distinctiveSuffix(app.id());
                if (reverse && !suffix.isEmpty() && !app.signers().isEmpty()) {
                    for (String owner : owners.getOrDefault(family(app), Set.of())) {
                        if (candidates.size() >= 4) break;
                        candidates.add(owner + "/" + suffix);
                    }
                }
                if (!candidates.isEmpty()) searches.add(() -> discover(http, app, List.copyOf(candidates)));
            }
            for (Future<Match> pending : network.invokeAll(searches)) {
                Match found = pending.get();
                if (found != null) matches.put(found.app.id(), found);
            }
            if (lookup.unavailable()) problems.add("GitHub 反查暂不可用，已保留缓存");
        }
        matches.keySet().removeAll(ignored);
        status.accept("正在核对小米应用商店和 Google Play…");
        List<Callable<StoreResult>> storeChecks = new ArrayList<>();
        for (Match match : matches.values()) {
            storeChecks.add(() -> new StoreResult(match, shops.check(match.app.id())));
        }
        List<Match> eligible = new ArrayList<>();
        List<AppResult> results = new ArrayList<>();
        int storeUnchecked = 0;
        for (Future<StoreResult> pending : network.invokeAll(storeChecks)) {
            StoreResult store = pending.get();
            switch (store.result()) {
                case LISTED -> storeExcluded++;
                case ABSENT -> eligible.add(store.match());
                case UNKNOWN -> {
                    storeUnchecked++;
                    results.add(store.match().unverifiedStore());
                }
            }
        }

        status.accept("正在检查开发者发布和 APK 版本…");
        List<Callable<Release>> releases = new ArrayList<>();
        for (Match match : eligible) {
            releases.add(() -> releases(http, match, upstreamEnabled || custom.containsKey(match.app.id())));
        }
        int failures = 0;
        for (Future<Release> pending : network.invokeAll(releases)) {
            Release release = pending.get();
            results.add(release.result());
            if (release.failed()) failures++;
        }
        if (failures > 0) problems.add(failures + " 个来源暂未检查成功");

        Collator collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        results.sort(Comparator.comparing((AppResult item) -> item.status().ordinal())
                .thenComparing(item -> item.app().label(), collator));
        return new ScanResult(total, List.copyOf(results), List.copyOf(problems), online,
                storeExcluded, storeUnchecked, local.keySet().stream().filter(id -> !matches.containsKey(id))
                        .map(installed::get).sorted(Comparator.comparing(InstalledApp::id)).toList());
    }

    private static String family(InstalledApp app) {
        return app.id().substring(0, app.id().lastIndexOf('.') + 1)
                + ":" + String.join(",", new java.util.TreeSet<>(app.signers()));
    }

    private Match discover(Http http, InstalledApp app, List<String> repositories) {
        for (String repo : repositories) {
            GitHub.Project project = new GitHub.Project(repo, "");
            try {
                ReleaseCheck check = new GitHub().checkEmbedded(http, project, app);
                if (check.latest() == null) continue;
                Match verified = new Match(app);
                verified.add(project);
                verified.addRelease(check);
                verified.upstreamChecked = true;
                verified.compatible = true;
                return verified;
            } catch (Exception unavailable) {
                // A candidate may be private, moved or unavailable. Try the next one.
            }
        }
        return null;
    }

    private Release releases(Http http, Match match, boolean upstreamEnabled) {
        boolean failed = false;
        if (upstreamEnabled && !match.upstreamChecked) {
            for (GitHub.Project project : match.projects.values()) {
                try {
                    match.addRelease(new GitHub().check(http, project, match.app));
                    match.upstreamChecked = true;
                } catch (Exception e) {
                    failed = true;
                    android.util.Log.w("OpenUpdate", project.url(), e);
                }
            }
        }
        for (DirectSources.Source source : match.sites) {
            if (source.address().isEmpty()) continue;
            try {
                match.addRelease(DirectSources.check(http, match.app, source));
                match.upstreamChecked = true;
            } catch (Exception e) {
                failed = true;
                android.util.Log.w("OpenUpdate", source.homepage(), e);
            }
        }
        return new Release(match.result(), failed && !match.upstreamChecked);
    }

    private static Match match(Map<String, Match> matches, InstalledApp app) {
        return matches.computeIfAbsent(app.id(), key -> new Match(app));
    }

    private Feed sync(Catalog catalog, Http http, Set<String> installed) {
        Catalog[] mirrors = {catalog};
        if (catalog.id().equals("fdroid")) {
            Catalog tuna = catalog.at("https://mirrors.tuna.tsinghua.edu.cn/fdroid/repo");
            boolean china = "CN".equals(Locale.getDefault().getCountry())
                    || java.util.TimeZone.getDefault().getID().equals("Asia/Shanghai");
            mirrors = china ? new Catalog[]{tuna, catalog} : new Catalog[]{catalog, tuna};
        }
        String problem = "";
        for (Catalog mirror : mirrors) {
            try {
                return new Feed(mirror, mirror.sync(http, context.getFilesDir(), installed), "");
            } catch (Exception e) {
                android.util.Log.w("OpenUpdate", mirror.base(), e);
                problem = catalog.name() + " · " + AppController.reason(e);
            }
        }
        return new Feed(mirrors[0], catalog.cached(context.getFilesDir()), problem);
    }

    private void merge(Map<String, Match> matches, InstalledApp app, Catalog catalog, JSONObject raw) {
        JSONObject metadata = raw.optJSONObject("metadata");
        JSONObject versions = raw.optJSONObject("versions");
        if (metadata == null || versions == null) return;
        String license = metadata.optString("license");
        String source = metadata.optString("sourceCode");
        Match match = match(matches, app);
        if (!license.isBlank() && !"unknown".equalsIgnoreCase(license)) match.license = license;
        if (match.project.isEmpty()) match.project = source;
        match.sources.add(catalog.name());
        GitHub.Project project = GitHub.from(source, license);
        if (project != null) match.add(project);

        Iterator<String> keys = versions.keys();
        while (keys.hasNext()) {
            JSONObject item = versions.optJSONObject(keys.next());
            if (item == null) continue;
            Candidate candidate = catalog.candidate(item);
            if (candidate == null) continue;
            boolean sameSigner = candidate.signers().equals(app.signers());
            if (!sameSigner) match.otherSignature = true;
            if (!Catalog.deviceCompatible(item)) continue;
            if (sameSigner) match.compatible = true;
            boolean previewAllowed = GitHub.isPreview(app.version());
            var channels = item.optJSONArray("releaseChannels");
            if (!previewAllowed && (GitHub.isPreview(candidate.version())
                    || (channels != null && channels.length() > 0))) continue;
            if (sameSigner) {
                match.latest = newest(match.latest, candidate.release());
                if (candidate.code() > app.code()) match.indexed.add(candidate);
            } else {
                match.otherRelease = newest(match.otherRelease, candidate.release());
            }
        }
    }

    private static ReleaseInfo newest(ReleaseInfo first, ReleaseInfo second) {
        if (first == null) return second;
        if (second == null) return first;
        if (sameVersion(first, second)) return betterTime(first, second);
        int compared = first.code() >= 0 && second.code() >= 0
                ? Long.compare(first.code(), second.code()) : GitHub.compare(first.version(), second.version());
        return compared < 0 ? second : first;
    }

    private static boolean sameVersion(ReleaseInfo first, ReleaseInfo second) {
        return GitHub.versionLabel(first.version()).equalsIgnoreCase(GitHub.versionLabel(second.version()));
    }

    private static ReleaseInfo betterTime(ReleaseInfo preferred, ReleaseInfo other) {
        int precision = preferred.time() == null ? 0 : preferred.time().precision();
        if (other.time() == null || other.time().precision() <= precision) return preferred;
        return new ReleaseInfo(preferred.version(), other.source(), preferred.code(), other.time());
    }

    private record Feed(Catalog catalog, Catalog.Snapshot snapshot, String problem) {}
    private record Release(AppResult result, boolean failed) {}
    private record StoreResult(Match match, StoreLookup.Result result) {}

    private static final class Match {
        final InstalledApp app;
        final Set<String> sources = new java.util.LinkedHashSet<>();
        final Map<String, GitHub.Project> projects = new LinkedHashMap<>();
        final List<DirectSources.Source> sites = new ArrayList<>();
        final List<Candidate> indexed = new ArrayList<>();
        final List<Candidate> upstream = new ArrayList<>();
        String license = "";
        String project = "";
        boolean compatible;
        boolean otherSignature;
        boolean upstreamChecked;
        ReleaseInfo latest;
        ReleaseInfo otherRelease;
        ReleaseInfo latestUpstream;

        Match(InstalledApp app) { this.app = app; }

        void add(GitHub.Project source) {
            projects.putIfAbsent(source.url().toLowerCase(Locale.ROOT), source);
            sources.add(source.name());
            if (project.isEmpty()) project = source.url();
            if (license.isEmpty()) license = source.license();
        }

        void add(DirectSources.Source source) {
            sites.add(source);
            sources.add(source.name());
            if (project.isEmpty() || source.name().equals("自定义来源")) project = source.homepage();
        }

        void addRelease(ReleaseCheck check) {
            upstream.addAll(check.updates());
            latestUpstream = newest(latestUpstream, check.latest());
        }

        AppResult unverifiedStore() {
            return new AppResult(app, license, project, String.join(" · ", sources),
                    AppResult.Status.STORE_UNVERIFIED, List.of(), latest);
        }

        AppResult result() {
            List<Candidate> known = new ArrayList<>(indexed);
            List<Candidate> hints = new ArrayList<>();
            for (Candidate item : upstream) {
                if (item.code() >= 0) known.add(item);
                else hints.add(item);
            }
            known.sort(Comparator.comparingLong(Candidate::code).reversed()
                    .thenComparing(item -> !item.isIndexed())
                    .thenComparingLong(Candidate::size));
            hints.sort((a, b) -> GitHub.compare(b.version(), a.version()));
            List<Candidate> candidates = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            if (!hints.isEmpty() && !known.isEmpty()
                    && GitHub.compare(hints.get(0).version(), known.get(0).version()) > 0) {
                addDistinct(candidates, hints, seen);
            }
            addDistinct(candidates, known, seen);
            if (candidates.isEmpty()) addDistinct(candidates, hints, seen);

            AppResult.Status state;
            if (!candidates.isEmpty()) state = AppResult.Status.UPDATE;
            else if (compatible) state = AppResult.Status.CURRENT;
            else if (otherSignature) state = AppResult.Status.OTHER_SIGNATURE;
            else if (upstreamChecked) state = AppResult.Status.NO_APK;
            else state = AppResult.Status.UNCHECKED;
            ReleaseInfo release = newest(latest, latestUpstream);
            if (!candidates.isEmpty()) {
                ReleaseInfo selected = candidates.get(0).release();
                release = release != null && sameVersion(selected, release) ? betterTime(selected, release) : selected;
            }
            if (release == null) release = otherRelease;
            return new AppResult(app, license, project, String.join(" · ", sources),
                    state, List.copyOf(candidates.subList(0, Math.min(4, candidates.size()))), release);
        }

        private static void addDistinct(List<Candidate> result, List<Candidate> options, Set<String> seen) {
            for (Candidate item : options) {
                String key = item.sha256().isEmpty() ? item.url() : item.sha256();
                if (seen.add(key)) result.add(item);
            }
        }
    }
}

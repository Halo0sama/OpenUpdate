package io.github.opensourceupdater;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

final class AppController {
    static final String ACTION_INSTALL_RESULT = "io.github.opensourceupdater.INSTALL_RESULT";
    private static final String SESSION = "openupdate.session";
    @android.annotation.SuppressLint("StaticFieldLeak") // Retains only the application context.
    private static AppController instance;

    enum InstallMode { AUTO, SYSTEM, USB }

    static AppController get(Context context) {
        if (instance == null) instance = new AppController(context.getApplicationContext());
        return instance;
    }

    final SharedPreferences settings;
    private final Context context;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newFixedThreadPool(8);
    private final ExecutorService downloads = Executors.newFixedThreadPool(ApkTransfer.MAX_CONNECTIONS);
    private final ExecutorService ranges = Executors.newFixedThreadPool(ApkTransfer.MAX_CONNECTIONS);
    private final ExecutorService disconnects = Executors.newFixedThreadPool(ApkTransfer.MAX_CONNECTIONS);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<AppResult> queue = new ArrayDeque<>();
    private final ArrayDeque<Prepared> prepared = new ArrayDeque<>();
    private final Map<String, Job> activeDownloads = new HashMap<>();
    private final Map<String, String> failedIds = new java.util.LinkedHashMap<>();
    private final List<String> succeededIds = new ArrayList<>();
    private final Set<String> vpnProviders = new HashSet<>();
    private boolean cancelling;
    private long scanStarted;
    private long batchStarted;
    private final List<String> failures = new ArrayList<>();
    private final AtomicLong wireBytes = new AtomicLong();

    private record Job(AppResult item, int slots, ApkTransfer.Meter meter) {}
    private static final class Prepared {
        final AppResult item;
        final Download.VerifiedApk apk;
        final String version;
        volatile boolean submitted;

        Prepared(AppResult item, Download.VerifiedApk apk, String version) {
            this.item = item;
            this.apk = apk;
            this.version = version;
        }
    }

    ScanResult result;
    String status = "";
    boolean scanning;
    int progress = -1;
    int total;
    private Runnable listener;
    private Prepared running;
    private Http batchHttp;
    private TransferGate gate;
    private boolean paused;
    private long lastSampleTime;
    private long lastWireBytes;
    private double bytesPerSecond;
    private int completed;
    private int successes;
    private int activeSession = -1;
    private Intent confirmation;
    private boolean confirmationLaunched;
    private InstallMode batchInstallMode;
    // Accessed only on the serial worker. Keep the shell service alive across installs.
    private ShizukuInstall.Connection shell;
    private String lastSummary;
    private boolean waitingForSystem;
    private boolean refreshQueued;

    private AppController(Context context) {
        this.context = context;
        settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        worker.execute(() -> {
            File[] old = context.getCacheDir().listFiles((dir, name) ->
                    name.startsWith("openupdate-") && name.endsWith(".apk"));
            if (old != null) {
                for (File file : old) file.delete();
            }
        });
    }

    void listen(Runnable listener) {
        this.listener = listener;
        changed();
    }

    void disconnect(Runnable listener) {
        if (this.listener == listener) this.listener = null;
    }

    private void changed() {
        if (listener != null) listener.run();
    }

    boolean updating() { return total > 0; }
    boolean cancelling() { return cancelling; }
    boolean paused() { return paused; }
    int completed() { return completed; }

    Http http() {
        return new Http(settings.getString("proxyHost", ""), settings.getInt("proxyPort", 7897));
    }

    InstallMode installMode() {
        return switch (settings.getString("installMode", "AUTO")) {
            case "SYSTEM" -> InstallMode.SYSTEM;
            case "USB" -> InstallMode.USB;
            default -> InstallMode.AUTO;
        };
    }

    boolean usbReady() {
        return !settings.getString("adbToken", "").isEmpty();
    }

    private ApkTransfer apkTransfer(Http internet, TransferGate batchGate) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network active = manager == null ? null : manager.getActiveNetwork();
        NetworkCapabilities capabilities = active == null ? null : manager.getNetworkCapabilities(active);
        boolean vpn = capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        boolean systemProxy = manager != null && manager.getDefaultProxy() != null;
        Network direct = vpn ? physicalNetwork(manager, capabilities) : null;
        Http fallback = internet.hasExplicitProxy() || systemProxy || vpn ? internet : null;
        return new ApkTransfer(Http.direct(direct), fallback, batchGate, ranges);
    }

    @SuppressWarnings("deprecation") // A VPN's underlying Network is unavailable to ordinary apps.
    private static Network physicalNetwork(ConnectivityManager manager, NetworkCapabilities vpn) {
        boolean onWifi = vpn.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        Network cellular = null;
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) continue;
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return network;
            if (!onWifi && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cellular = network;
        }
        return cellular;
    }

    private StoreLookup shops(Http http) {
        String token = installMode() == InstallMode.USB ? settings.getString("adbToken", "") : "";
        return new StoreLookup(http, context.getSharedPreferences("storefront", Context.MODE_PRIVATE),
                token);
    }

    java.util.Map<String, String> customSources() {
        var result = new java.util.LinkedHashMap<String, String>();
        try {
            var entries = new org.json.JSONObject(settings.getString("customSources", "{}"));
            var keys = entries.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                result.put(id, entries.getString(id));
            }
        } catch (org.json.JSONException ignored) { }
        return result;
    }

    void saveSource(String id, String url) {
        var sources = customSources();
        if (url.isBlank()) sources.remove(id);
        else sources.put(id, url);
        settings.edit().putString("customSources", new org.json.JSONObject(sources).toString()).apply();
        refresh();
    }

    Set<String> ignoredPackages() {
        return Set.copyOf(settings.getStringSet("ignoredPackages", Set.of()));
    }

    void setIgnored(String id, boolean ignored) {
        if (updating()) return;
        Set<String> next = new HashSet<>(ignoredPackages());
        if (!(ignored ? next.add(id) : next.remove(id))) return;
        settings.edit().putStringSet("ignoredPackages", next).apply();
        if (!ignored && (scanning || result == null
                || result.apps().stream().noneMatch(item -> item.app().id().equals(id)))) refresh();
        else changed();
    }

    void adbPaired() {
        if (listener != null && !updating() && (result == null || result.storeUnchecked() > 0)) refresh();
    }

    void refresh() { refresh(""); }

    void refresh(String lookupId) {
        if (updating()) return;
        if (scanning) {
            refreshQueued = true;
            return;
        }
        scanning = true;
        scanStarted = System.currentTimeMillis();
        status = "正在扫描本机应用…";
        changed();
        Http internet = http();
        boolean upstream = settings.getBoolean("github", true);
        boolean reverse = settings.getBoolean("packageSearch", false);
        StoreLookup shops = shops(internet);
        var custom = customSources();
        Set<String> ignored = ignoredPackages();
        worker.execute(() -> {
            try {
                ScanResult newResult = new Scanner(context, network).scan(internet, shops, upstream, reverse, lookupId, custom, ignored,
                        message -> main.post(() -> { status = message; changed(); }));
                main.post(() -> {
                    result = newResult;
                    scanning = false;
                    status = "";
                    finishRefresh();
                });
            } catch (Exception e) {
                android.util.Log.e("OpenUpdate", "Scan", e);
                main.post(() -> {
                    scanning = false;
                    status = "扫描失败 · " + reason(e);
                    finishRefresh();
                });
            }
        });
    }

    private void finishRefresh() {
        if (refreshQueued) {
            refreshQueued = false;
            refresh();
        } else {
            changed();
        }
    }

    void start(Collection<AppResult> selected) {
        if (scanning || updating() || selected.isEmpty()) return;
        Set<String> ignored = ignoredPackages();
        vpnProviders.clear();
        for (var service : context.getPackageManager().queryIntentServices(
                new Intent(android.net.VpnService.SERVICE_INTERFACE), 0)) {
            if (service.serviceInfo != null) vpnProviders.add(service.serviceInfo.packageName);
        }
        selected.stream().filter(item -> !item.updates().isEmpty() && !ignored.contains(item.app().id()))
                .distinct()
                .sorted(Comparator.comparingInt(this::installPriority)
                        .thenComparingLong(AppController::estimatedSize))
                .forEach(queue::add);
        if (queue.isEmpty()) return;
        batchInstallMode = installMode();
        if (batchInstallMode == InstallMode.USB && !usbReady()) batchInstallMode = InstallMode.AUTO;
        batchHttp = http();
        gate = new TransferGate(disconnects);
        total = queue.size();
        completed = 0;
        successes = 0;
        batchStarted = System.currentTimeMillis();
        failures.clear();
        failedIds.clear();
        succeededIds.clear();
        cancelling = false;
        paused = false;
        wireBytes.set(0);
        resetRate();
        pump();
        main.postDelayed(tick, 450);
    }

    void togglePause() {
        if (!updating() || cancelling) return;
        paused = !paused;
        resetRate();
        if (paused) gate.pause();
        else gate.resume();
        pump();
    }

    private static boolean isShizuku(AppResult item) {
        return item.app().id().equals("moe.shizuku.privileged.api");
    }

    private int installPriority(AppResult item) {
        if (isShizuku(item)) return 2;
        return vpnProviders.contains(item.app().id()) ? 1 : 0;
    }

    private static long estimatedSize(AppResult item) {
        long size = item.updates().get(0).size();
        return size > 0 ? size : Long.MAX_VALUE;
    }

    private int connectionLimit() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return 1;
        NetworkCapabilities current = manager.getNetworkCapabilities(manager.getActiveNetwork());
        if (current == null) return 1;
        if (current.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            return ApkTransfer.MAX_CONNECTIONS;
        }
        int bandwidth = current.getLinkDownstreamBandwidthKbps();
        if (bandwidth > 0 && bandwidth < 6000) return 1;
        return bandwidth >= 40000 ? 3 : 2;
    }

    private void pump() {
        if (!updating()) return;
        if (completed == total) {
            finishBatch();
            return;
        }
        if (!paused && !cancelling) {
            if (running == null) startPrepared();
            int limit = connectionLimit();
            int remaining = limit - activeDownloads.values().stream().mapToInt(Job::slots).sum();
            int staging = limit + 1 - prepared.size() - activeDownloads.size();
            while (!queue.isEmpty() && remaining > 0 && staging > 0) {
                AppResult item = queue.removeFirst();
                int slots = Math.max(1, remaining - queue.size());
                ApkTransfer.Meter meter = new ApkTransfer.Meter(wireBytes);
                Job job = new Job(item, slots, meter);
                activeDownloads.put(item.app().id(), job);
                remaining -= slots;
                staging--;
                Http internet = batchHttp;
                TransferGate batchGate = gate;
                downloads.execute(() -> download(job, internet, batchGate));
            }
        }
        publishProgress();
    }

    private void startPrepared() {
        var iterator = prepared.iterator();
        while (iterator.hasNext()) {
            Prepared item = iterator.next();
            // Updating a VPN service disconnects it. Drain ordinary installs and downloads first.
            if (vpnProviders.contains(item.item.app().id()) && (!activeDownloads.isEmpty()
                    || (!queue.isEmpty() && prepared.size() < connectionLimit() + 1)
                    || prepared.stream().anyMatch(other -> installPriority(other.item) == 0))) continue;
            if (batchInstallMode == InstallMode.AUTO && ShizukuInstall.authorized() && isShizuku(item.item)
                    && (prepared.size() > 1 || !queue.isEmpty() || !activeDownloads.isEmpty())) continue;
            iterator.remove();
            running = item;
            Http internet = batchHttp;
            TransferGate batchGate = gate;
            worker.execute(() -> install(item, internet, batchGate));
            return;
        }
    }

    private void download(Job job, Http internet, TransferGate batchGate) {
        AppResult item = job.item();
        String failure = "";
        try {
            batchGate.await();
            checkStore(internet, item.app().id());
            for (Candidate candidate : item.updates()) {
                try {
                    Download.VerifiedApk apk = Download.fetch(context, apkTransfer(internet, batchGate), item.app(),
                            candidate, job.slots(), job.meter());
                    main.post(() -> {
                        activeDownloads.remove(item.app().id());
                        if (cancelling) {
                            apk.file().delete();
                            recordFailure(item, "批次已取消");
                        } else prepared.add(new Prepared(item, apk, candidate.version()));
                        pump();
                    });
                    return;
                } catch (Exception e) {
                    failure = reason(e);
                    android.util.Log.w("OpenUpdate", "Candidate " + item.app().id(), e);
                }
            }
        } catch (Exception e) {
            failure = reason(e);
        }
        String error = failure.isEmpty() ? "没有可安装的同签名版本" : failure;
        main.post(() -> {
            activeDownloads.remove(item.app().id());
            recordFailure(item, cancelling ? "批次已取消" : error);
            pump();
        });
    }

    private void checkStore(Http internet, String id) throws IOException {
        if (StoreLookup.managedByStore(context.getPackageManager(), id)
                || shops(internet).check(id) != StoreLookup.Result.ABSENT) {
            throw new IOException("商店渠道可用或暂未核实");
        }
    }

    private void install(Prepared item, Http internet, TransferGate batchGate) {
        String id = item.item.app().id();
        Download.VerifiedApk apk = item.apk;
        try {
            batchGate.await();
            checkStore(internet, id);
            Download.checkInstalled(context.getPackageManager(), id, apk);
            batchGate.whenResumed(() -> item.submitted = true);
            boolean installed = batchInstallMode == InstallMode.USB && throughAdb(apk, id);
            if (!installed && batchInstallMode != InstallMode.SYSTEM && ShizukuInstall.authorized()) {
                installed = throughShizuku(apk, id);
            }
            if (!installed) {
                throughAndroid(apk.file(), id);
                return;
            }
            main.post(() -> done(""));
        } catch (Exception e) {
            android.util.Log.w("OpenUpdate", "Installer " + id, e);
            main.post(() -> done(reason(e)));
        } finally {
            apk.file().delete();
        }
    }

    private void finishBatch() {
        worker.execute(this::closeShell);
        lastSummary = "更新成功 " + successes + " 项";
        if (!failures.isEmpty()) lastSummary += "\n\n" + String.join("\n\n", failures);
        main.removeCallbacks(tick);
        total = 0;
        cancelling = false;
        paused = false;
        progress = -1;
        status = "";
        batchHttp = null;
        gate = null;
        refresh();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!updating()) return;
            long now = SystemClock.elapsedRealtime();
            long sent = wireBytes.get();
            double instantaneous = paused ? 0
                    : (sent - lastWireBytes) * 1000d / Math.max(1, now - lastSampleTime);
            bytesPerSecond = instantaneous == 0 ? 0
                    : bytesPerSecond == 0 ? instantaneous : bytesPerSecond * .6 + instantaneous * .4;
            lastSampleTime = now;
            lastWireBytes = sent;
            pump();
            if (updating()) main.postDelayed(this, 450);
        }
    };

    private void resetRate() {
        lastSampleTime = SystemClock.elapsedRealtime();
        lastWireBytes = wireBytes.get();
        bytesPerSecond = 0;
    }

    private void publishProgress() {
        int connections = 0;
        int proxied = 0;
        double processed = completed + .9 * (prepared.size() + (running == null ? 0 : 1));
        long received = 0;
        for (Job active : activeDownloads.values()) {
            ApkTransfer.Meter meter = active.meter();
            connections += meter.connections;
            if (meter.connections > 0 && meter.proxied) proxied++;
            long bytes = meter.received.get();
            received += bytes;
            if (meter.total > 0) processed += .9 * Math.min(1, (double) bytes / meter.total);
        }
        progress = Math.min(100, (int) (processed * 100 / total));
        String details = cancelling ? "正在取消，已提交的安装将继续" : paused ? "更新已暂停"
                : connections == 0 ? (activeDownloads.isEmpty() ? "" : "正在检查来源或验证 APK")
                : connections + " 路下载  ·  " + rate(bytesPerSecond);
        if (!paused && proxied > 0) details += "  ·  " + proxied + " 项使用代理";
        if (paused && received > 0) details += "  ·  已保留 " + amount(received);
        if (!prepared.isEmpty()) details += (details.isEmpty() ? "" : "  ·  ") + prepared.size() + " 项待安装";
        if (running != null) {
            String label = running.item.app().label();
            String installing = waitingForSystem ? "等待系统确认 " + label
                    : running.submitted ? "正在安装 " + label + "  " + running.version
                    : "准备安装 " + label;
            details += (details.isEmpty() ? "" : "\n") + installing;
        }
        status = details;
        changed();
    }

    private static String rate(double bytes) {
        return bytes >= 1024 * 1024 ? String.format(Locale.ROOT, "%.1f MB/s", bytes / 1048576)
                : String.format(Locale.ROOT, "%.0f KB/s", bytes / 1024);
    }

    private static String amount(long bytes) {
        return bytes >= 1024 * 1024 ? String.format(Locale.ROOT, "%.1f MB", bytes / 1048576d)
                : String.format(Locale.ROOT, "%.0f KB", bytes / 1024d);
    }

    private boolean throughAdb(Download.VerifiedApk apk, String packageId) {
        String token = settings.getString("adbToken", "");
        if (token.isEmpty()) return false;
        try {
            AdbInstall.update(apk, packageId, token);
            return true;
        } catch (IOException error) {
            android.util.Log.w("OpenUpdate", "USB 安装失败，改用手机安装", error);
            return installedVersion(packageId, apk.code());
        }
    }

    private boolean throughShizuku(Download.VerifiedApk apk, String packageId) {
        try (var fd = ParcelFileDescriptor.open(apk.file(), ParcelFileDescriptor.MODE_READ_ONLY)) {
            if (shell == null) shell = ShizukuInstall.bind(context);
            // Android allocates a separate 100,000-UID range to each user.
            int user = android.os.Process.myUid() / 100_000;
            String error = shell.await().update(fd, apk.file().length(), user);
            if (!error.isEmpty()) android.util.Log.w("OpenUpdate", error);
            boolean installed = installedVersion(packageId, apk.code());
            if (installed) android.util.Log.i("OpenUpdate", "Updated with Shizuku: " + packageId);
            return installed;
        } catch (Exception e) {
            closeShell();
            android.util.Log.w("OpenUpdate", "Shizuku", e);
            return installedVersion(packageId, apk.code());
        }
    }

    private void closeShell() {
        if (shell != null) shell.close();
        shell = null;
    }

    private boolean installedVersion(String packageId, long code) {
        try {
            return context.getPackageManager().getPackageInfo(packageId, 0).getLongVersionCode() >= code;
        } catch (PackageManager.NameNotFoundException error) {
            return false;
        }
    }

    private void throughAndroid(File apk, String id) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        var params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(id);
        params.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int sessionId = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (var input = new FileInputStream(apk);
                 var output = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buffer = new byte[128 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                session.fsync(output);
            }
            Intent callback = new Intent(context, InstallResultReceiver.class);
            callback.setAction(ACTION_INSTALL_RESULT).putExtra(SESSION, sessionId);
            int flag = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pending = PendingIntent.getBroadcast(context, sessionId, callback,
                    PendingIntent.FLAG_UPDATE_CURRENT | flag);
            main.post(() -> {
                activeSession = sessionId;
                main.postDelayed(() -> {
                    if (activeSession == sessionId) cancelConfirmation("安装确认超时");
                }, 10 * 60 * 1000);
            });
            session.commit(pending.getIntentSender());
            committed = true;
        } finally {
            if (!committed) installer.abandonSession(sessionId);
        }
    }

    void onInstallResult(Intent result) {
        if (running == null || result.getIntExtra(SESSION, -2) != activeSession) return;
        int code = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            confirmation = Build.VERSION.SDK_INT >= 33
                    ? result.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : result.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation == null) {
                done("系统未返回安装确认界面");
                return;
            }
            confirmationLaunched = false;
            waitingForSystem = true;
            publishProgress();
        } else if (code == PackageInstaller.STATUS_SUCCESS) {
            done("");
        } else {
            String detail = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            done(code == PackageInstaller.STATUS_FAILURE_ABORTED ? "已取消安装"
                    : detail == null ? "系统安装失败" : detail);
        }
    }

    Intent takeConfirmation(boolean retry) {
        if (paused || !waitingForSystem || confirmation == null
                || (confirmationLaunched && !retry)) return null;
        // A vendor installer can finish its trampoline without showing the next activity.
        // Keep the original system intent for an explicit retry of this same session.
        confirmationLaunched = true;
        return new Intent(confirmation);
    }

    boolean waitingForSystem() {
        return waitingForSystem;
    }

    void cancelConfirmation(String reason) {
        if (activeSession >= 0) {
            try {
                context.getPackageManager().getPackageInstaller().abandonSession(activeSession);
            } catch (RuntimeException ignored) {
                // An install callback may be queued already.
            }
        }
        if (running != null) done(installedVersion(running.item.app().id(), running.apk.code()) ? "" : reason);
    }

    private void recordFailure(AppResult item, String error) {
        completed++;
        failedIds.put(item.app().id(), error);
        failures.add(item.app().label() + " · " + error);
    }

    private void done(String error) {
        if (running == null) return;
        if (error.isEmpty()) {
            completed++;
            successes++;
            succeededIds.add(running.item.app().id());
        } else {
            recordFailure(running.item, error);
        }
        running = null;
        activeSession = -1;
        confirmation = null;
        confirmationLaunched = false;
        waitingForSystem = false;
        pump();
    }

    void cancelBatch() {
        cancelling = true;
        paused = false;
        gate.cancel();
        while (!queue.isEmpty()) recordFailure(queue.removeFirst(), "批次已取消");
        while (!prepared.isEmpty()) {
            Prepared item = prepared.removeFirst();
            item.apk.file().delete();
            recordFailure(item.item, "批次已取消");
        }
        // Never interrupt an installation already submitted to Android.
        pump();
    }

    void reopenConfirmation() {
        if (!waitingForSystem || paused || listener == null) {
            throw new IllegalStateException("请先在前台打开更新器并恢复等待确认的任务");
        }
        confirmationLaunched = false;
        changed();
    }

    Set<String> failedPackages() { return Set.copyOf(failedIds.keySet()); }

    JSONObject snapshot() throws JSONException {
        JSONArray downloads = new JSONArray();
        for (Job job : activeDownloads.values()) {
            var meter = job.meter();
            downloads.put(new JSONObject().put("id", job.item().app().id())
                    .put("bytes", meter.received.get()).put("size", meter.total)
                    .put("connections", meter.connections).put("proxy", meter.proxied));
        }
        return new JSONObject().put("state", scanning ? "scanning" : !updating() ? "idle"
                        : waitingForSystem ? "confirmation" : cancelling ? "cancelling" : paused ? "paused" : "updating")
                .put("status", status).put("paused", paused).put("scanning", scanning)
                .put("updating", updating()).put("cancelling", cancelling)
                .put("scanStarted", scanStarted).put("batchStarted", batchStarted)
                .put("progress", progress).put("completed", completed).put("total", updating() ? total : completed)
                .put("succeeded", new JSONArray(succeededIds)).put("failed", new JSONObject(failedIds))
                .put("queued", new JSONArray(queue.stream().map(i -> i.app().id()).toList()))
                .put("downloads", downloads).put("bytesPerSecond", updating() ? (long) bytesPerSecond : 0)
                .put("prepared", new JSONArray(prepared.stream().map(i -> i.item.app().id()).toList()))
                .put("installing", running == null ? "" : running.item.app().id())
                .put("session", activeSession).put("needsConfirmation", waitingForSystem)
                .put("hasScan", result != null).put("problems", result == null ? new JSONArray() : new JSONArray(result.problems()));
    }

    String takeSummary() {
        String delivered = lastSummary;
        lastSummary = null;
        return delivered;
    }

    static String reason(Throwable error) {
        if (error instanceof UnknownHostException) return "无法解析服务器地址";
        if (error instanceof SocketTimeoutException) return "连接超时";
        if (error instanceof PackageManager.NameNotFoundException) return "应用已卸载";
        String message = error.getMessage();
        if (message == null || message.isBlank()) return error.getClass().getSimpleName();
        if (message.length() > 170) return message.substring(0, 170) + "…";
        return message;
    }
}

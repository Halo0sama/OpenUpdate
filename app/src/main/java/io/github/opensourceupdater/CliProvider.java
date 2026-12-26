package io.github.opensourceupdater;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** ADB-only commands. All controller state is owned by the main thread. */
public final class CliProvider extends ContentProvider {
    private static final String HELP = "help | status | scan | list [all|updates|unmatched] | lookup ID|all | info ID | "
            + "update ID[,ID...]|all | retry | pause | resume | cancel | confirm | skip | "
            + "ignored | ignore ID | restore ID | sources | bind ID=HTTPS_URL | unbind ID | "
            + "settings | set github|packageSearch=true|false | set installMode=AUTO|SYSTEM|USB | "
            + "set proxy=HOST:PORT|off";

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        // ContentProvider.call() does not automatically enforce read/write permissions.
        int uid = Binder.getCallingUid();
        if (uid != 2000 && uid != 0) throw new SecurityException("ADB shell only");
        Bundle reply = new Bundle();
        FutureTask<JSONObject> task = new FutureTask<>(() -> {
            try {
                Context context = getContext().getApplicationContext();
                return execute(context, AppController.get(context), method, arg == null ? "" : arg)
                        .put("ok", true).put("api", 1);
            } catch (Exception e) {
                return new JSONObject().put("ok", false).put("api", 1).put("error", AppController.reason(e));
            }
        });
        new Handler(Looper.getMainLooper()).post(task);
        try {
            reply.putString("json", task.get(8, TimeUnit.SECONDS).toString());
        } catch (Exception error) {
            task.cancel(false);
            reply.putString("json", "{\"ok\":false,\"error\":\"Check status before retrying\"}");
        }
        return reply;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private static JSONObject execute(Context context, AppController app, String cmd, String arg) throws Exception {
        require(arg.length() <= 4096, "参数过长");
        var settings = app.settings;
        Set<String> ignored = app.ignoredPackages();
        if (!Set.of("lookup","info","list","update","ignore","restore","bind","unbind","set").contains(cmd))
            require(arg.isEmpty(), "此命令不接受参数");
        switch (cmd) {
            case "help": return new JSONObject().put("commands", HELP);
            case "status": return app.snapshot();
            case "settings": return new JSONObject()
                    .put("version", context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName)
                    .put("installMode", app.installMode().name()).put("usbPaired", app.usbReady())
                    .put("shizuku", ShizukuInstall.authorized()).put("canInstall", context.getPackageManager().canRequestPackageInstalls())
                    .put("github", settings.getBoolean("github", true))
                    .put("packageSearch", settings.getBoolean("packageSearch", false))
                    .put("proxyHost", settings.getString("proxyHost", "")).put("proxyPort", settings.getInt("proxyPort", 7897));
            case "sources": return new JSONObject().put("sources", new JSONObject(app.customSources()));
            case "ignored": return new JSONObject().put("ignored", new JSONArray(ignored));
            case "list", "info": {
                require(app.result != null, "请先执行 scan 并等待完成");
                boolean info = cmd.equals("info");
                require(info ? ReverseLookup.validId(arg) : Set.of("", "updates", "all", "unmatched").contains(arg), "参数无效");
                JSONArray rows = new JSONArray();
                if (!info && arg.equals("unmatched")) {
                    for (InstalledApp local : app.result.unmatched()) {
                        if (!ignored.contains(local.id())) rows.put(new JSONObject().put("id", local.id())
                                .put("label", local.label()).put("version", local.version()).put("code", local.code()));
                    }
                    return new JSONObject().put("apps", rows).put("count", rows.length()).put("scanning", app.scanning);
                }
                for (AppResult item : app.result.apps()) {
                    if (ignored.contains(item.app().id())) continue;
                    if (info && item.app().id().equals(arg)) return describe(item, true);
                    if (!info && (!arg.equals("updates") || !item.updates().isEmpty())) rows.put(describe(item, false));
                }
                require(!info, "未识别或已忽略该应用");
                return new JSONObject().put("apps", rows).put("count", rows.length())
                        .put("installed", app.result.installed()).put("storeExcluded", app.result.storeExcluded())
                        .put("storeUnchecked", app.result.storeUnchecked()).put("onlineSources", app.result.onlineSources())
                        .put("scanning", app.scanning).put("problems", new JSONArray(app.result.problems()));
            }
            case "pause", "resume": {
                require(app.updating() && !app.cancelling(), "没有可操作的批次");
                if (app.paused() != cmd.equals("pause")) app.togglePause();
                return app.snapshot();
            }
            case "cancel": {
                require(app.updating(), "没有更新任务");
                if (!app.cancelling()) app.cancelBatch();
                return app.snapshot();
            }
            case "confirm", "skip": {
                require(app.waitingForSystem(), "没有等待确认的安装");
                if (cmd.equals("confirm")) app.reopenConfirmation();
                else app.cancelConfirmation("已跳过安装");
                return app.snapshot();
            }
        }
        require(!app.scanning && !app.updating(), "扫描或更新正在进行，请查看 status");
        switch (cmd) {
            case "scan" -> app.refresh();
            case "lookup" -> {
                require(settings.getBoolean("github", true), "请启用项目发布目录");
                if (arg.equals("all")) {
                    require(app.result != null && settings.getBoolean("packageSearch", false),
                            "请先开启包名反查并完成扫描");
                    app.refresh(arg);
                    return app.snapshot();
                }
                require(app.result != null && ReverseLookup.validId(arg) && !ignored.contains(arg)
                        && app.result.unmatched().stream().anyMatch(local -> local.id().equals(arg)),
                        "请先扫描，再指定未匹配列表中的完整包名");
                app.refresh(arg);
            }
            case "update", "retry" -> {
                require(app.result != null, "请先执行 scan 并等待完成");
                boolean all = cmd.equals("update") && arg.equals("all");
                Set<String> ids = new LinkedHashSet<>(cmd.equals("retry") ? app.failedPackages()
                        : Arrays.asList(arg.split(",", -1)));
                List<AppResult> selected = new ArrayList<>();
                for (AppResult item : app.result.apps()) {
                    if (ignored.contains(item.app().id()) || item.updates().isEmpty()) continue;
                    if (all || ids.remove(item.app().id())) selected.add(item);
                }
                require(all || ids.isEmpty(), "无可用更新或已忽略 " + ids);
                require(!selected.isEmpty(), "没有符合条件的更新");
                app.start(selected);
            }
            case "ignore", "restore", "unbind", "bind" -> {
                String[] parts = arg.split("=", 2);
                String id = parts[0];
                require(ReverseLookup.validId(id) && parts.length == (cmd.equals("bind") ? 2 : 1), "包名或参数无效");
                if (cmd.equals("ignore") || cmd.equals("bind")) {
                    context.getPackageManager().getPackageInfo(id, 0);
                    require(!id.equals(context.getPackageName()), "不能指定更新器本身");
                }
                if (cmd.equals("bind")) {
                    URL url = new URL(parts[1]);
                    require(url.getProtocol().equals("https") && !url.getHost().isEmpty() && url.getUserInfo() == null
                            && parts[1].length() <= 2048 && !StoreLookup.managedByStore(context.getPackageManager(), id),
                            "需要非商店应用和有效的 HTTPS 地址");
                    app.saveSource(id, parts[1]);
                } else if (cmd.equals("unbind")) app.saveSource(id, "");
                else app.setIgnored(id, cmd.equals("ignore"));
            }
            case "set" -> {
                String[] pair = arg.split("=", 2);
                require(pair.length == 2, "使用 key=value");
                String value = pair[1];
                var editor = settings.edit();
                switch (pair[0]) {
                    case "github", "packageSearch" -> {
                        require(value.equals("true") || value.equals("false"), "需要 true 或 false");
                        editor.putBoolean(pair[0], Boolean.parseBoolean(value));
                    }
                    case "installMode" -> editor.putString(pair[0], AppController.InstallMode.valueOf(value).name());
                    case "proxy" -> {
                        if (value.equals("off")) editor.remove("proxyHost").remove("proxyPort");
                        else {
                            require(value.matches("[a-zA-Z0-9._-]{1,253}:[0-9]{1,5}"), "需要 host:port 或 off");
                            String[] address = value.split(":");
                            int port = Integer.parseInt(address[1]);
                            require(port > 0 && port <= 65535, "端口无效");
                            editor.putString("proxyHost", address[0]).putInt("proxyPort", port);
                        }
                    }
                    default -> throw new IllegalArgumentException("设置项无效");
                }
                editor.apply();
                if (!pair[0].equals("installMode")) app.refresh();
            }
            default -> throw new IllegalArgumentException(HELP);
        }
        return app.snapshot();
    }

    private static JSONObject describe(AppResult item, boolean details) throws Exception {
        InstalledApp app = item.app();
        JSONObject row = new JSONObject().put("id", app.id()).put("label", app.label())
                .put("version", app.version()).put("code", app.code()).put("state", item.status().name())
                .put("source", item.source()).put("update", !item.updates().isEmpty());
        ReleaseInfo latest = item.latest();
        if (latest != null) {
            row.put("latest", latest.version()).put("latestCode", latest.code());
            if (latest.time() != null) row.put("time", latest.time().millis()).put("timeKind", latest.time().kind().name());
        }
        if (details) {
            JSONArray candidates = new JSONArray();
            for (Candidate c : item.updates()) candidates.put(new JSONObject().put("source", c.source())
                    .put("version", c.version()).put("code", c.code()).put("size", c.size())
                    .put("sha256", c.sha256()).put("indexed", c.isIndexed()).put("url", c.url()));
            row.put("project", item.project()).put("license", item.license()).put("candidates", candidates)
                    .put("installedSigners", new JSONArray(app.signers()));
        }
        return row;
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}

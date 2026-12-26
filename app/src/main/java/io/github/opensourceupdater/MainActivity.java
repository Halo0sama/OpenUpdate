package io.github.opensourceupdater;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity {
    private static final int BG = Color.rgb(16, 24, 20);
    private static final int PANEL = Color.rgb(27, 41, 33);
    private static final int CHIP = Color.rgb(35, 52, 43);
    private static final int MINT = Color.rgb(167, 238, 192);
    private static final int TEXT = Color.rgb(240, 246, 241);
    private static final int MUTED = Color.rgb(160, 181, 168);
    private static final int AMBER = Color.rgb(248, 207, 151);

    private AppController app;
    private LinearLayout list;
    private ScrollView scroll;
    private TextView stats;
    private TextView subtitle;
    private TextView primary;
    private TextView sync;
    private TextView settings;
    private TextView updateTab;
    private TextView allTab;
    private TextView status;
    private ProgressBar progress;
    private LinearLayout systemActions;
    private TextView retrySystemInstall;
    private long resumedAt;
    private TextView footer;
    private ScanResult rendered;
    private Set<String> renderedIgnored = Set.of();
    private BottomSheet currentSheet;
    private boolean showAll;
    private boolean renderedAll;
    private boolean listInitialized;
    private boolean resumed;
    private List<AppResult> afterPermission;
    private List<AppResult> afterShizuku;
    private final Runnable changes = this::render;
    private final Shizuku.OnRequestPermissionResultListener permission = (request, result) -> {
        if (request == ShizukuInstall.PERMISSION_REQUEST) {
            boolean granted = result == PackageManager.PERMISSION_GRANTED;
            List<AppResult> selected = afterShizuku;
            afterShizuku = null;
            if (selected != null) {
                if (granted) app.start(selected);
                else beginSystem(selected);
            } else {
                Toast.makeText(this, granted ? "Shizuku 已授权" : "Shizuku 授权未通过",
                        Toast.LENGTH_SHORT).show();
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        app = AppController.get(this);
        if (state != null) showAll = state.getBoolean("all");
        build();
        Shizuku.addRequestPermissionResultListener(permission);
        app.listen(changes);
        if (app.result == null && !app.scanning && !app.updating()) app.refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        resumedAt = android.os.SystemClock.elapsedRealtime();
        if (app != null) {
            List<AppResult> selected = afterPermission;
            afterPermission = null;
            if (selected != null && getPackageManager().canRequestPackageInstalls()) {
                app.start(selected);
            }
            render();
        }
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("all", showAll);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        if (currentSheet != null) currentSheet.dismiss();
        app.disconnect(changes);
        Shizuku.removeRequestPermissionResultListener(permission);
        super.onDestroy();
    }

    private void build() {
        FrameLayout base = new FrameLayout(this);
        base.setBackgroundColor(BG);
        base.setOnApplyWindowInsetsListener((view, insets) -> {
            int left;
            int right;
            int top;
            int bottom;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left; right = bars.right; top = bars.top; bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            base.setPadding(left, top, right, bottom);
            return insets;
        });

        LinearLayout page = column();
        base.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(base);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(8), dp(20), dp(7));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_open_update);
        header.addView(logo, sized(37, 37));
        TextView title = text("开源更新", 23, TEXT, true);
        title.setPadding(dp(10), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        sync = button("刷新", CHIP, TEXT, 48, v -> app.refresh());
        header.addView(sync, sized(60, 48));
        settings = button("设置", CHIP, TEXT, 48, v -> settings());
        LinearLayout.LayoutParams settingsParams = sized(60, 48);
        settingsParams.leftMargin = dp(8);
        header.addView(settings, settingsParams);
        page.addView(header);

        LinearLayout hero = column();
        hero.setPadding(dp(20), dp(14), dp(20), dp(18));
        GradientDrawable background = shape(PANEL, 24);
        background.setColors(new int[]{Color.rgb(34, 56, 44), Color.rgb(25, 40, 32)});
        background.setOrientation(GradientDrawable.Orientation.TL_BR);
        hero.setBackground(background);
        LinearLayout.LayoutParams heroParams = new LinearLayout.LayoutParams(-1, -2);
        heroParams.setMargins(dp(20), dp(9), dp(20), dp(12));
        page.addView(hero, heroParams);

        stats = text("正在检查", 34, TEXT, true);
        hero.addView(stats);
        subtitle = text("查找商店之外的更新来源", 14, MUTED, false);
        subtitle.setPadding(0, dp(4), 0, 0);
        hero.addView(subtitle);
        primary = button("一键更新", MINT, BG, 50, v -> begin(available()));
        LinearLayout.LayoutParams primaryParams = new LinearLayout.LayoutParams(-1, -2);
        primaryParams.topMargin = dp(14);
        hero.addView(primary, primaryParams);

        LinearLayout feedback = column();
        feedback.setPadding(dp(23), 0, dp(23), 0);
        status = text("", 13, MUTED, false);
        status.setPadding(0, dp(2), 0, dp(7));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(MINT));
        progress.setIndeterminateTintList(ColorStateList.valueOf(MINT));
        progress.setMax(100);
        feedback.addView(progress, new LinearLayout.LayoutParams(-1, dp(5)));
        systemActions = new LinearLayout(this);
        retrySystemInstall = button("重新打开确认", CHIP, TEXT, 45, v -> launchConfirmation(true));
        systemActions.addView(retrySystemInstall, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams skip = new LinearLayout.LayoutParams(0, -2, 1);
        skip.leftMargin = dp(8);
        systemActions.addView(button("跳过此项", CHIP, TEXT, 45, v -> cancelInstall()), skip);
        systemActions.setPadding(0, dp(8), 0, 0);
        feedback.addView(systemActions);
        page.addView(feedback);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setPadding(dp(20), dp(7), dp(20), dp(7));
        updateTab = button("待更新", CHIP, TEXT, 43, v -> filter(false));
        allTab = button("已识别", CHIP, TEXT, 43, v -> filter(true));
        tabs.addView(updateTab, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams tabParams = new LinearLayout.LayoutParams(0, -2, 1);
        tabParams.leftMargin = dp(8);
        tabs.addView(allTab, tabParams);
        page.addView(tabs);

        scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(false);
        scroll.setPadding(dp(20), dp(4), dp(20), dp(14));
        scroll.setVerticalScrollBarEnabled(false);
        list = column();
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        footer = text("", 12, MUTED, false);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(dp(16), dp(5), dp(16), dp(11));
        page.addView(footer, new LinearLayout.LayoutParams(-1, -2));
    }

    private List<AppResult> available() {
        return visibleApps(app.ignoredPackages()).stream()
                .filter(item -> item.status() == AppResult.Status.UPDATE).toList();
    }

    private List<AppResult> visibleApps(Set<String> ignored) {
        return app.result == null ? List.of() : app.result.apps().stream()
                .filter(item -> !ignored.contains(item.app().id())).toList();
    }

    private void render() {
        ScanResult result = app.result;
        Set<String> ignored = app.ignoredPackages();
        List<AppResult> apps = visibleApps(ignored);
        List<AppResult> ready = apps.stream().filter(item -> item.status() == AppResult.Status.UPDATE).toList();
        int storeUnchecked = (int) apps.stream()
                .filter(item -> item.status() == AppResult.Status.STORE_UNVERIFIED).count();
        if (result != null) {
            String emptyTitle = storeUnchecked > 0 ? "商店渠道待核实"
                    : result.onlineSources() == 0 ? "暂无更新结果" : "暂无待更新";
            stats.setText(ready.isEmpty() ? emptyTitle : getString(R.string.available_count, ready.size()));
            subtitle.setText(getString(R.string.scan_count, apps.size(), result.storeExcluded()));
        }
        boolean updating = app.updating();
        boolean busy = app.scanning || updating;
        if (updating) {
            stats.setText(getString(R.string.batch_count, app.completed(), app.total));
            subtitle.setText(app.paused() ? "批量更新已暂停" : "下载与安装并行");
        }
        primary.setText(updating ? (app.paused() ? "继续更新" : "暂停更新")
                : app.scanning ? "正在检查…" : ready.isEmpty() ? "检查更新" : "一键更新全部");
        primary.setOnClickListener(v -> {
            if (updating) app.togglePause();
            else if (ready.isEmpty()) app.refresh();
            else begin(ready);
        });
        primary.setEnabled(!app.scanning && !app.cancelling());
        primary.setAlpha(app.scanning ? .57f : 1f);
        retrySystemInstall.setEnabled(!app.paused());
        systemActions.setVisibility(app.waitingForSystem() ? View.VISIBLE : View.GONE);
        sync.setEnabled(!busy);
        sync.setAlpha(busy ? .55f : 1f);
        settings.setEnabled(!app.updating());
        settings.setAlpha(app.updating() ? .55f : 1f);
        String statusText = app.status;
        if (statusText.isEmpty() && result != null && !result.problems().isEmpty()) {
            statusText = String.join("\n", result.problems());
        }
        if (!busy && storeUnchecked > 0) {
            String stores = getString(R.string.store_pending, storeUnchecked);
            statusText = statusText.isEmpty() ? stores : statusText + "\n" + stores;
        }
        status.setText(statusText);
        status.setTextColor(!busy && result != null && !result.problems().isEmpty() ? AMBER : MUTED);
        status.setVisibility(statusText.isEmpty() ? View.GONE : View.VISIBLE);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        progress.setIndeterminate(app.progress < 0);
        if (app.progress >= 0) progress.setProgress(app.progress);
        updateTab.setText(getString(R.string.update_count, ready.size()));
        allTab.setText(getString(R.string.identified_count, apps.size()));
        styleButton(updateTab, showAll ? CHIP : MINT, showAll ? TEXT : BG);
        styleButton(allTab, showAll ? MINT : CHIP, showAll ? BG : TEXT);
        updateTab.setSelected(!showAll);
        allTab.setSelected(showAll);

        if (!listInitialized || rendered != result || renderedAll != showAll || !renderedIgnored.equals(ignored)) {
            listInitialized = true;
            rendered = result;
            renderedAll = showAll;
            renderedIgnored = ignored;
            content(showAll ? apps : ready);
            footer.setText(result == null ? "" : getString(R.string.scanned, result.installed()));
            footer.setVisibility(result == null ? View.GONE : View.VISIBLE);
        }

        if (resumed) {
            // Wait for a stable foreground window between successive system prompts.
            if (hasWindowFocus() && currentSheet == null
                    && android.os.SystemClock.elapsedRealtime() - resumedAt >= 1200) {
                launchConfirmation(false);
            }
            String summary = app.takeSummary();
            if (summary != null) show(new BottomSheet(this, "更新完成").message(summary).action("完成", true, null));
        }
    }

    private void show(BottomSheet sheet) {
        if (currentSheet != null) currentSheet.dismiss();
        currentSheet = sheet;
        sheet.setOnDismissListener(dialog -> {
            if (currentSheet == sheet) currentSheet = null;
        });
        sheet.show();
    }

    private void launchConfirmation(boolean retry) {
        Intent confirmation = app.takeConfirmation(retry);
        if (confirmation == null) return;
        try {
            startActivity(confirmation);
        } catch (RuntimeException e) {
            Toast.makeText(this, "无法打开系统安装器，请重试或跳过此项", Toast.LENGTH_LONG).show();
        }
    }

    private void cancelInstall() {
        show(new BottomSheet(this, "取消本次安装？")
                .message("仅跳过当前应用，保留其他下载和安装任务。")
                .action("返回", false, null)
                .action("取消安装", true, () -> app.cancelConfirmation("已取消安装")));
    }

    private void content(List<AppResult> rows) {
        list.removeAllViews();
        if (rows.isEmpty()) {
            String message = app.result == null ? "扫描完成后，匹配结果会显示在这里。"
                    : showAll ? "当前没有匹配到商店之外的更新来源。"
                    : "当前没有可更新的应用。可切换到「已识别」查看来源和签名状态。";
            TextView empty = text(message, 15, MUTED, false);
            empty.setPadding(dp(16), dp(22), dp(16), dp(22));
            empty.setBackground(shape(PANEL, 17));
            list.addView(empty, new LinearLayout.LayoutParams(-1, -2));
            return;
        }
        for (AppResult item : rows) list.addView(card(item));
    }

    private View card(AppResult item) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(13), dp(14), dp(13), dp(14));
        row.setBackground(ripple(PANEL, 17));
        row.setOnClickListener(v -> details(item));
        row.setOnLongClickListener(v -> {
            details(item);
            return true;
        });
        row.setFocusable(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(8);
        row.setLayoutParams(params);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(appIcon(item.app().id()));
        row.addView(icon, sized(40, 40));

        LinearLayout body = column();
        body.setPadding(dp(12), 0, dp(8), 0);
        TextView label = text(item.app().label(), 16, TEXT, true);
        label.setMaxLines(1);
        label.setEllipsize(TextUtils.TruncateAt.END);
        body.addView(label);
        String current = item.app().version();
        Candidate candidate = item.updates().isEmpty() ? null : item.updates().get(0);
        TextView description = text(candidate == null ? current + "  ·  " + item.source()
                : current + "  →  " + candidate.version(), 13, MUTED, false);
        description.setMaxLines(2);
        description.setEllipsize(TextUtils.TruncateAt.END);
        body.addView(description);
        ReleaseTime time = item.latest() == null ? null : item.latest().time();
        if (time != null) {
            String dateLabel = switch (time.kind()) {
                case PUBLISHED -> "发布";
                case INDEXED -> "收录";
                case MODIFIED -> "文件更新";
            };
            TextView date = text(getString(R.string.app_date, dateLabel, time.formatted(true)), 11, MUTED, false);
            date.setPadding(0, dp(3), 0, 0);
            body.addView(date);
        }
        row.addView(body, new LinearLayout.LayoutParams(0, -2, 1));

        TextView badge = text(state(item), 12, candidate == null ? MUTED : MINT, true);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(9), dp(5), dp(9), dp(5));
        badge.setBackground(shape(CHIP, 9));
        row.addView(badge);
        return row;
    }

    private String state(AppResult item) {
        return switch (item.status()) {
            case UPDATE -> item.updates().get(0).isIndexed() ? "可更新" : "待验签";
            case CURRENT -> "暂无新版";
            case OTHER_SIGNATURE -> "签名不同";
            case NO_APK -> "暂无新版";
            case UNCHECKED -> "查看来源";
            case STORE_UNVERIFIED -> "商店待核实";
        };
    }

    private void filter(boolean all) {
        if (showAll == all) return;
        showAll = all;
        scroll.scrollTo(0, 0);
        render();
    }

    private Drawable appIcon(String id) {
        try {
            return getPackageManager().getApplicationIcon(id);
        } catch (PackageManager.NameNotFoundException e) {
            return getDrawable(R.drawable.ic_open_update);
        }
    }

    private String appLabel(String id) {
        try {
            var info = getPackageManager().getApplicationInfo(id, 0);
            return getPackageManager().getApplicationLabel(info).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return id;
        }
    }

    private void details(AppResult item) {
        String id = item.app().id();
        BottomSheet sheet = new BottomSheet(this, item.app().label(), id, appIcon(id));
        ReleaseInfo latest = item.latest();
        sheet.add(versionPanel(item.app().version(), latest));
        String explanation = switch (item.status()) {
            case UPDATE -> item.updates().get(0).isIndexed() ? "" : "下载后核对包名、版本号和签名。";
            case STORE_UNVERIFIED -> "待核实小米应用商店和 Google Play 的页面。";
            case OTHER_SIGNATURE -> "当前应用与仓库 APK 签名不同。";
            default -> "";
        };
        if (explanation.isEmpty()) explanation = item.license();
        else if (!item.license().isEmpty()) explanation += "\n" + item.license();
        sheet.row(item.source(), explanation, state(item), null);

        if (item.project().startsWith("https://")) {
            sheet.row("项目主页", null, "›", () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(item.project()))));
        }
        if (!app.updating()) {
            sheet.action("忽略应用", false, () -> {
                app.setIgnored(id, true);
                Toast.makeText(this, "已忽略，可在设置中取消", Toast.LENGTH_SHORT).show();
            });
        }
        if (!item.updates().isEmpty() && !app.scanning && !app.updating()) {
            sheet.action("更新应用", true, () -> begin(List.of(item)));
        }
        show(sheet);
    }

    private View versionPanel(String installed, ReleaseInfo latest) {
        LinearLayout card = column();
        card.setPadding(dp(15), dp(13), dp(15), dp(14));
        card.setBackground(shape(0xFF284536, 19));
        LinearLayout versions = new LinearLayout(this);
        versions.setGravity(Gravity.CENTER_VERTICAL);
        versions.addView(versionColumn("已安装", installed, TEXT), new LinearLayout.LayoutParams(0, -2, 1));
        TextView arrow = text("→", 17, MUTED, false);
        arrow.setGravity(Gravity.CENTER);
        versions.addView(arrow, sized(32, 36));
        String version = latest == null ? "待确认" : latest.version();
        versions.addView(versionColumn("最新版本", version, MINT),
                new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(versions);

        View divider = new View(this);
        divider.setBackgroundColor(0x397FBA97);
        LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, dp(1));
        line.topMargin = dp(11);
        line.bottomMargin = dp(9);
        card.addView(divider, line);

        ReleaseTime time = latest == null ? null : latest.time();
        TextView caption = text(time == null ? "发布时间" : time.kind().label, 12, MUTED, false);
        card.addView(caption);
        String value = time == null ? "来源未提供" : time.formatted(false);
        TextView date = text(value, 15, TEXT, true);
        card.addView(date);
        if (time != null && latest != null) {
            TextView provider = text(latest.source(), 12, MUTED, false);
            provider.setPadding(0, dp(3), 0, 0);
            card.addView(provider);
        }
        return card;
    }

    private LinearLayout versionColumn(String title, String value, int color) {
        LinearLayout column = column();
        column.addView(text(title, 12, MUTED, false));
        TextView version = text(value, 17, color, true);
        version.setMaxLines(3);
        version.setEllipsize(TextUtils.TruncateAt.END);
        column.addView(version);
        return column;
    }

    private void begin(List<AppResult> selected) {
        if (selected.isEmpty() || app.scanning || app.updating()) return;
        AppController.InstallMode mode = app.installMode();
        if ((mode == AppController.InstallMode.USB && app.usbReady())
                || (mode != AppController.InstallMode.SYSTEM && ShizukuInstall.authorized())) {
            app.start(selected);
            return;
        }
        if (mode != AppController.InstallMode.SYSTEM && ShizukuInstall.canPrompt()) {
            show(new BottomSheet(this, "授权后自动安装")
                    .message("授权 Shizuku 后，已验签的更新会在手机上自动安装。")
                    .action("用系统安装器", false, () -> beginSystem(selected))
                    .action("授权并更新", true, () -> requestShizuku(selected)));
            return;
        }
        beginSystem(selected);
    }

    private void beginSystem(List<AppResult> selected) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            show(new BottomSheet(this, "允许安装更新")
                    .message("请在系统设置中允许「开源更新」安装应用。返回后会继续当前更新。")
                    .action("取消", false, null)
                    .action("打开设置", true, () -> {
                        afterPermission = selected;
                        open(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName())));
                    }));
            return;
        }
        app.start(selected);
    }

    private void settings() {
        boolean upstream = app.settings.getBoolean("github", true);
        String host = app.settings.getString("proxyHost", "");
        show(new BottomSheet(this, "设置")
                .row("安装方式", null, switch (app.installMode()) {
                    case AUTO -> ShizukuInstall.authorized() ? "自动 · Shizuku" : "自动";
                    case SYSTEM -> "系统安装器";
                    case USB -> app.usbReady() ? "USB ADB" : "自动 · USB 未连接";
                }, this::installOptions)
                .row("下载线路", null, host.isEmpty() ? "直连优先" : "直连 · 备用代理", this::proxy)
                .row("项目发布目录", null, upstream ? "已启用" : "已关闭", () -> {
                    app.settings.edit().putBoolean("github", !upstream).apply();
                    settings();
                    app.refresh();
                })
                .row("GitHub 包名反查", null, app.settings.getBoolean("packageSearch", false)
                        ? (upstream ? "已启用" : "目录已关闭") : "已关闭", this::packageSearch)
                .row("自定义来源", null, "›", this::customSources)
                .row("已忽略应用", null, String.format(Locale.ROOT, "%d  ›", app.ignoredPackages().size()),
                        this::ignoredApps)
                .row("关于开源更新", null, "›", () -> show(new BottomSheet(this, "开源更新 1.8.0")
                        .message("查找开发者官网、项目发布和公开软件仓库。启用项目发布目录时，也会在本机提取未匹配应用的 GitHub 链接，向 GitHub 查询候选仓库。只向商店查询已匹配其它来源的包名。"
                                + "\n\n安装前核对包名、版本号和签名。"
                                + "\n\nAndroid SDK 37 · Gradle 9.9.3 · AGP 9.5.3")
                        .action("完成", true, null))));
    }

    private void packageSearch() {
        boolean enabled = app.settings.getBoolean("packageSearch", false);
        show(new BottomSheet(this, "GitHub 包名反查")
                .message("开启后，对目录未匹配且有项目线索的第三方应用，向 GitHub 搜索接口发送包名或包名中的关键词。"
                        + "还会用同签名应用的项目作者和包名前缀推测仓库。常规扫描最多调用搜索接口 4 次，搜索结果缓存 7 天。只采纳发布 APK 包名一致的来源。"
                        + "关闭项目发布目录也会暂停反查。")
                .action("返回", false, this::settings)
                .action(enabled ? "关闭反查" : "开启反查", true, () -> {
                    app.settings.edit().putBoolean("packageSearch", !enabled).apply();
                    settings();
                    app.refresh();
                }));
    }

    private void ignoredApps() {
        BottomSheet sheet = new BottomSheet(this, "已忽略应用");
        var collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        List<String> ids = app.ignoredPackages().stream()
                .sorted((left, right) -> collator.compare(appLabel(left), appLabel(right))).toList();
        if (ids.isEmpty()) sheet.message("暂时没有忽略的应用。");
        for (String id : ids) {
            String label = appLabel(id);
            sheet.row(label, label.equals(id) ? null : id, "取消忽略", () -> {
                app.setIgnored(id, false);
                ignoredApps();
            });
        }
        show(sheet.action("返回设置", false, this::settings));
    }

    private void customSources() {
        BottomSheet sheet = new BottomSheet(this, "自定义来源")
                .row("添加应用的发布网址", null, "＋", () -> editSource("", ""));
        app.customSources().forEach((id, url) -> sheet.row(id, url, "›", () -> editSource(id, url)));
        show(sheet.action("返回设置", false, this::settings));
    }

    private void editSource(String id, String address) {
        LinearLayout fields = column();
        EditText packageName = field(fields, "应用包名", "已安装应用的包名", id, InputType.TYPE_CLASS_TEXT);
        packageName.setEnabled(id.isEmpty());
        EditText source = field(fields, "应用来源", "项目仓库或 HTTPS APK 链接", address,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        BottomSheet sheet = new BottomSheet(this, "绑定发布来源").add(fields);
        if (!id.isEmpty()) sheet.action("移除", false, () -> app.saveSource(id, ""));
        else sheet.action("返回", false, this::customSources);
        show(sheet.submit("保存", () -> {
            String name = packageName.getText().toString().trim();
            String url = source.getText().toString().trim();
            try {
                getPackageManager().getPackageInfo(name, 0);
            } catch (PackageManager.NameNotFoundException e) {
                packageName.setError("未找到这个已安装的包名");
                return false;
            }
            if (StoreLookup.managedByStore(getPackageManager(), name)) {
                packageName.setError("该应用由小米应用商店或 Google Play 管理");
                return false;
            }
            Uri parsed = Uri.parse(url);
            if (!"https".equals(parsed.getScheme()) || parsed.getHost() == null
                    || parsed.getUserInfo() != null || url.length() > 2048) {
                source.setError("请填写有效的 HTTPS 发布网址");
                return false;
            }
            app.saveSource(name, url);
            return true;
        }));
    }

    private void installOptions() {
        var mode = app.installMode();
        String status = ShizukuInstall.authorized() ? "已授权"
                : ShizukuInstall.available() ? "待授权" : "待启动";
        show(new BottomSheet(this, "安装方式")
                .row("自动安装", "优先用 Shizuku，必要时由系统处理",
                        mode == AppController.InstallMode.AUTO ? "已选" : "", () -> selectInstall("AUTO"))
                .row("系统安装器", "按系统提示确认安装",
                        mode == AppController.InstallMode.SYSTEM ? "已选" : "", () -> selectInstall("SYSTEM"))
                .row("USB ADB", "电脑助手已连接时使用",
                        mode == AppController.InstallMode.USB ? "已选" : "", () -> selectInstall("USB"))
                .row("Shizuku 设置", null, status, this::shizuku)
                .action("返回", false, this::settings));
    }

    private void selectInstall(String mode) {
        app.settings.edit().putString("installMode", mode).apply();
        installOptions();
    }

    private void shizuku() {
        if (!ShizukuInstall.authorized() && ShizukuInstall.canPrompt()) {
            requestShizuku(null);
            return;
        }
        String help = ShizukuInstall.available() && !ShizukuInstall.authorized()
                ? "请在 Shizuku 的应用管理中授权「开源更新」。"
                : "Android 11 及以上可在 Shizuku 中选择「通过无线调试启动」，配对后即可在手机上启动。"
                        + "手机重启后需要重新启动服务。";
        show(new BottomSheet(this, "Shizuku")
                .message(help)
                .action("返回", false, this::installOptions)
                .action("打开 Shizuku", true, () -> {
                    Intent launch = getPackageManager().getLaunchIntentForPackage(ShizukuInstall.PACKAGE);
                    if (launch == null) open(new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")));
                    else open(launch);
                }));
    }

    private void requestShizuku(List<AppResult> selected) {
        afterShizuku = selected;
        try {
            Shizuku.requestPermission(ShizukuInstall.PERMISSION_REQUEST);
        } catch (RuntimeException e) {
            afterShizuku = null;
            if (selected != null) beginSystem(selected);
            else Toast.makeText(this, "Shizuku 授权失败", Toast.LENGTH_SHORT).show();
        }
    }

    private void proxy() {
        LinearLayout fields = column();
        EditText host = field(fields, "备用 HTTP 代理主机", "留空则使用系统代理或 VPN",
                app.settings.getString("proxyHost", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText port = field(fields, "端口", "7897",
                String.format(Locale.ROOT, "%d", app.settings.getInt("proxyPort", 7897)), InputType.TYPE_CLASS_NUMBER);
        show(new BottomSheet(this, "下载线路")
                .message("每个 APK 单独优先直连。持续慢速或连接失败时，使用备用代理。")
                .add(fields)
                .action("返回", false, this::settings)
                .submit("保存", () -> {
                    String hostname = host.getText().toString().trim();
                    int number;
                    try {
                        number = hostname.isEmpty() ? 7897 : Integer.parseInt(port.getText().toString());
                    } catch (NumberFormatException e) {
                        number = 0;
                    }
                    if (!hostname.isEmpty() && !hostname.matches("[A-Za-z0-9.:-]+")) {
                        host.setError("输入主机名或 IP 地址");
                        return false;
                    }
                    if (number < 1 || number > 65535) {
                        port.setError("端口须在 1–65535 之间");
                        return false;
                    }
                    app.settings.edit().putString("proxyHost", hostname).putInt("proxyPort", number).apply();
                    app.refresh();
                    return true;
                }));
    }

    private EditText field(LinearLayout fields, String label, String hint, String initial, int type) {
        EditText edit = new EditText(this);
        edit.setId(View.generateViewId());
        TextView caption = text(label, 13, MUTED, true);
        caption.setLabelFor(edit.getId());
        LinearLayout.LayoutParams captionParams = new LinearLayout.LayoutParams(-1, -2);
        if (fields.getChildCount() > 0) captionParams.topMargin = dp(12);
        captionParams.bottomMargin = dp(5);
        fields.addView(caption, captionParams);
        edit.setSingleLine(true);
        edit.setInputType(type);
        edit.setTextSize(15);
        edit.setTextColor(TEXT);
        edit.setHintTextColor(MUTED);
        edit.setHint(hint);
        edit.setText(initial);
        edit.setBackground(shape(CHIP, 14));
        edit.setMinHeight(dp(49));
        edit.setPadding(dp(13), dp(8), dp(13), dp(8));
        fields.addView(edit, new LinearLayout.LayoutParams(-1, -2));
        return edit;
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            Toast.makeText(this, "没有可打开的系统应用", Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private TextView button(String value, int fill, int foreground, int height, View.OnClickListener click) {
        TextView view = text(value, 14, foreground, true);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(height));
        view.setPadding(dp(6), dp(4), dp(6), dp(4));
        view.setOnClickListener(click);
        view.setFocusable(true);
        styleButton(view, fill, foreground);
        return view;
    }

    private void styleButton(TextView view, int fill, int foreground) {
        view.setTextColor(foreground);
        view.setBackground(ripple(fill, 13));
    }

    private RippleDrawable ripple(int fill, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), shape(fill, radius), null);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private LinearLayout.LayoutParams sized(int width, int height) {
        return new LinearLayout.LayoutParams(dp(width), dp(height));
    }

    private int dp(int amount) {
        return Math.round(amount * getResources().getDisplayMetrics().density);
    }
}

package io.github.opensourceupdater;

import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.Set;
import java.util.concurrent.TimeUnit;

final class StoreLookup {
    private static final Set<String> STORE_PACKAGES = Set.of(
            "com.android.vending", "com.xiaomi.market", "com.xiaomi.mipicks",
            "com.xiaomi.discover", "com.xiaomi.getapps");
    private static final long DAY = TimeUnit.DAYS.toMillis(1);
    private static final String XIAOMI = "app.mi.com";
    private static final String PLAY = "play.google.com";

    enum Result { LISTED, ABSENT, UNKNOWN }

    private final Http http;
    private final SharedPreferences storeCache;
    private final String adbToken;

    StoreLookup(Http http, SharedPreferences storeCache, String adbToken) {
        this.http = http;
        this.storeCache = storeCache;
        this.adbToken = adbToken;
    }

    static boolean managedByStore(PackageManager pm, String id) {
        if (STORE_PACKAGES.contains(id)) return true;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                var source = pm.getInstallSourceInfo(id);
                return isStore(source.getInstallingPackageName())
                        || isStore(source.getInitiatingPackageName())
                        || isStore(source.getOriginatingPackageName())
                        || (Build.VERSION.SDK_INT >= 34 && isStore(source.getUpdateOwnerPackageName()));
            }
            return isStore(pm.getInstallerPackageName(id));
        } catch (PackageManager.NameNotFoundException | IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isStore(String name) {
        return name != null && STORE_PACKAGES.contains(name);
    }

    Result check(String id) {
        if (!id.matches("[A-Za-z0-9_.]{2,230}")) return Result.UNKNOWN;
        Result xiaomi = cached("mi", id, XIAOMI, "");
        if (xiaomi == Result.LISTED) return Result.LISTED;
        Result google = cached("play", id, PLAY, "US");
        if (google == Result.LISTED) return Result.LISTED;
        Result taiwan = cached("play", id, PLAY, "TW");
        if (taiwan == Result.LISTED) return Result.LISTED;
        return xiaomi == Result.ABSENT && google == Result.ABSENT && taiwan == Result.ABSENT
                ? Result.ABSENT : Result.UNKNOWN;
    }

    private Result cached(String market, String id, String host, String country) {
        String key = market + country + ":" + id;
        long now = System.currentTimeMillis();
        long cache = storeCache.getLong(key, 0);
        long age = now - Math.abs(cache);
        if (cache != 0 && age >= 0 && age < (cache > 0 ? 7 * DAY : DAY)) {
            return cache > 0 ? Result.LISTED : Result.ABSENT;
        }
        Result outcome = request(market, id, host, country);
        if (outcome != Result.UNKNOWN) {
            storeCache.edit().putLong(key, outcome == Result.LISTED ? now : -now).apply();
        }
        return outcome;
    }

    private Result request(String market, String id, String host, String country) {
        if ("play".equals(market) && !adbToken.isEmpty()) {
            try {
                Result result = throughMac(market, id, country);
                if (result != Result.UNKNOWN) return result;
            } catch (IOException ignored) {
                // A phone proxy or VPN can also reach the public Play storefront.
            }
        }
        String address = "https://" + host + ("mi".equals(market) ? "/details?id=" + id
                : "/store/apps/details?id=" + id + "&hl=en&gl=" + country);
        try (Http.Response response = http.storefront(address)) {
            return classify(market, id, 200, response.finalUrl(),
                    Http.text(response.stream(), 5_000_000));
        } catch (Http.Status e) {
            return classify(market, id, e.code, e.url, "");
        } catch (IOException e) {
            return Result.UNKNOWN;
        }
    }

    private Result throughMac(String market, String id, String country) throws IOException {
        URL url = new URL("http://127.0.0.1:27183/store?market=" + market
                + "&package=" + id + "&country=" + country);
        HttpURLConnection link = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            link.setConnectTimeout(1800);
            link.setReadTimeout(8000);
            link.setInstanceFollowRedirects(false);
            link.setRequestProperty("Authorization", "Bearer " + adbToken);
            if (link.getResponseCode() != 200) return Result.UNKNOWN;
            int status = link.getHeaderFieldInt("X-Store-Status", 0);
            String location = link.getHeaderField("X-Store-URL");
            if (location == null) return Result.UNKNOWN;
            return classify(market, id, status, new URL(location), Http.text(link.getInputStream(), 5_000_000));
        } finally {
            link.disconnect();
        }
    }

    static Result classify(String market, String id, int status, URL finalUrl, String page) {
        boolean xiaomi = "mi".equals(market);
        if (!finalUrl.getHost().equalsIgnoreCase(xiaomi ? XIAOMI : PLAY)
                || !finalUrl.getProtocol().equals("https")) return Result.UNKNOWN;
        if (status == 404 || status == 410) return Result.ABSENT;
        if (status != 200) return Result.UNKNOWN;
        if (xiaomi && "/".equals(finalUrl.getPath())
                && page.contains("手机游戏应用商店") && page.contains("小米应用商店")) {
            return Result.ABSENT;
        }
        var query = finalUrl.getQuery();
        boolean matchesId = query != null && java.util.Arrays.asList(query.split("&")).contains("id=" + id);
        if (!matchesId) return Result.UNKNOWN;
        if (xiaomi && "/details".equals(finalUrl.getPath())
                && page.contains("小米应用商店") && page.contains("function downloadBtnClick")) {
            return Result.LISTED;
        }
        if (!xiaomi && finalUrl.getPath().startsWith("/store/apps/details")
                && page.contains("SoftwareApplication") && page.contains("og:title")) {
            return Result.LISTED;
        }
        return Result.UNKNOWN;
    }
}

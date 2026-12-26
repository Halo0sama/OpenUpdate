package io.github.opensourceupdater;

import java.io.FileInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;

final class AdbInstall {
    static void update(Download.VerifiedApk apk, String id, String token) throws IOException {
        if (token.isEmpty()) throw new IOException("Mac 端的 USB ADB 安装助手尚未连接");
        HttpURLConnection connection = (HttpURLConnection)
                new URL("http://127.0.0.1:27183/update").openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(330_000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(apk.file().length());
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.setRequestProperty("X-Package", id);
            connection.setRequestProperty("X-Version-Code", Long.toString(apk.code()));
            connection.setRequestProperty("X-APK-SHA256", apk.sha256());
            try (var input = new FileInputStream(apk.file());
                 var output = connection.getOutputStream()) {
                byte[] buffer = new byte[128 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                var error = connection.getErrorStream();
                throw new IOException(error == null ? "ADB 安装失败" : Http.text(error, 4096));
            }
            if (!"Success".equals(Http.text(connection.getInputStream(), 4096))) {
                throw new IOException("ADB 未确认安装完成");
            }
        } catch (java.net.ConnectException e) {
            throw new IOException("USB ADB 未连接，请检查数据线和 Mac 安装助手", e);
        } finally {
            connection.disconnect();
        }
    }
}

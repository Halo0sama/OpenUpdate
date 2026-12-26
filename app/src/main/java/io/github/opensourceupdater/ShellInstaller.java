package io.github.opensourceupdater;

import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** Shizuku loads this class in its shell user service. */
public final class ShellInstaller extends IShellInstaller.Stub {
    @Override public String update(ParcelFileDescriptor apk, long size, int userId) {
        Process process = null;
        try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(apk)) {
            if (size <= 0 || size > Download.MAX_APK_BYTES || userId < 0) return "APK 大小或用户无效";
            process = new ProcessBuilder("/system/bin/pm", "install", "-r", "--user",
                    Integer.toString(userId), "-S", Long.toString(size), "--", "-")
                    .redirectErrorStream(true).start();
            try (var output = process.getOutputStream()) {
                byte[] buffer = new byte[128 * 1024];
                long remaining = size;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (count < 0) throw new IOException("APK 数据不完整");
                    output.write(buffer, 0, count);
                    remaining -= count;
                }
            }
            if (!process.waitFor(90, TimeUnit.SECONDS)) return "Shizuku 安装超时";
            String result = Http.text(process.getInputStream(), 8192).strip();
            if (process.exitValue() == 0 && "Success".equals(result)) return "";
            return result.isEmpty() ? "Shizuku 安装失败" : result;
        } catch (Exception e) {
            return e.getMessage() == null ? "Shizuku 安装失败" : e.getMessage();
        } finally {
            if (process != null) process.destroy();
        }
    }

    @Override public void destroy() {
        System.exit(0);
    }
}

package io.github.opensourceupdater;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Set;

final class Download {
    static final long MAX_APK_BYTES = ApkTransfer.MAX_BYTES;
    record VerifiedApk(File file, long code, String sha256, Set<String> signers) {}

    static VerifiedApk fetch(Context context, ApkTransfer transfer, InstalledApp installed,
                             Candidate candidate, int slots, ApkTransfer.Meter meter) throws Exception {
        File apk = File.createTempFile("openupdate-", ".apk", context.getCacheDir());
        boolean ready = false;
        try {
            transfer.fetch(apk, candidate.url(), candidate.size(), !candidate.sha256().isEmpty(), slots, meter);
            MessageDigest digest = Crypto.sha256();
            try (var input = new DigestInputStream(new FileInputStream(apk), digest)) {
                byte[] buffer = new byte[128 * 1024];
                while (input.read(buffer) != -1) { /* Hash the assembled APK in file order. */ }
            }
            String sha256 = Crypto.hex(digest.digest());
            if (!candidate.sha256().isEmpty() && !candidate.sha256().equals(sha256)) {
                throw new IOException("APK 的 SHA-256 校验失败");
            }
            PackageManager pm = context.getPackageManager();
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getPath(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
            if (archive == null || archive.applicationInfo == null
                    || !installed.id().equals(archive.packageName)) {
                throw new IOException("APK 包名与已安装应用不符");
            }
            long code = archive.getLongVersionCode();
            if (candidate.code() >= 0 && code != candidate.code()) {
                throw new IOException("APK 版本与仓库记录不符");
            }
            if ((archive.applicationInfo.flags & ApplicationInfo.FLAG_TEST_ONLY) != 0
                    || archive.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT) {
                throw new IOException("APK 与当前设备不兼容");
            }
            var signers = Crypto.signers(archive);
            if (signers.isEmpty() || (candidate.isIndexed() && !signers.equals(candidate.signers()))) {
                throw new IOException("APK 签名与发布记录不一致");
            }
            VerifiedApk result = new VerifiedApk(apk, code, sha256, signers);
            checkInstalled(pm, installed.id(), result);
            ready = true;
            return result;
        } finally {
            if (!ready) apk.delete();
        }
    }

    static void checkInstalled(PackageManager pm, String packageId, VerifiedApk apk) throws Exception {
        PackageInfo current = pm.getPackageInfo(packageId, PackageManager.GET_SIGNING_CERTIFICATES);
        if (apk.code() <= current.getLongVersionCode()) throw new IOException("已安装同版或更新版本");
        if (!apk.signers().equals(Crypto.signers(current))) {
            throw new IOException("APK 签名与当前安装渠道不一致");
        }
    }
}

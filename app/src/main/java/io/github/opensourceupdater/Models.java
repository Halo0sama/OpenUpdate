package io.github.opensourceupdater;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

record InstalledApp(String id, String label, String version, long code, Set<String> signers,
                    String[] splits, boolean storeManaged) {
    static InstalledApp from(PackageManager pm, PackageInfo info) {
        String version = info.versionName == null ? Long.toString(info.getLongVersionCode())
                : info.versionName;
        return new InstalledApp(info.packageName, info.applicationInfo.loadLabel(pm).toString(),
                version, info.getLongVersionCode(), Crypto.signers(info), info.splitNames,
                StoreLookup.managedByStore(pm, info.packageName));
    }
}

record Candidate(String source, String url, String version, long code, long size, String sha256,
                 Set<String> signers, ReleaseTime releaseTime) {
    ReleaseInfo release() { return new ReleaseInfo(version, source, code, releaseTime); }

    boolean isIndexed() {
        return !signers.isEmpty();
    }
}

record ReleaseInfo(String version, String source, long code, ReleaseTime time) {}

record ReleaseCheck(ReleaseInfo latest, List<Candidate> updates) {
    static final ReleaseCheck EMPTY = new ReleaseCheck(null, List.of());
}

record AppResult(InstalledApp app, String license, String project, String source, Status status,
                 List<Candidate> updates, ReleaseInfo latest) {
    enum Status { UPDATE, CURRENT, OTHER_SIGNATURE, NO_APK, UNCHECKED, STORE_UNVERIFIED }
}

record ScanResult(int installed, List<AppResult> apps, List<String> problems, int onlineSources,
                  int storeExcluded, int storeUnchecked, List<InstalledApp> unmatched) {}

final class Crypto {
    private Crypto() {}

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String hex(byte[] bytes) {
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = Character.forDigit((bytes[i] >>> 4) & 15, 16);
            result[i * 2 + 1] = Character.forDigit(bytes[i] & 15, 16);
        }
        return new String(result);
    }

    static Set<String> signers(PackageInfo info) {
        if (info.signingInfo == null) return Set.of();
        Set<String> result = new HashSet<>();
        for (Signature signature : info.signingInfo.getApkContentsSigners()) {
            result.add(hex(sha256().digest(signature.toByteArray())));
        }
        return Set.copyOf(result);
    }

    static String hash(String raw) {
        return raw.toLowerCase(Locale.ROOT).matches("[a-f0-9]{64}")
                ? raw.toLowerCase(Locale.ROOT) : "";
    }
}

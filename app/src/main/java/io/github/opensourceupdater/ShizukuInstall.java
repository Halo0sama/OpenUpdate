package io.github.opensourceupdater;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

final class ShizukuInstall {
    static final String PACKAGE = "moe.shizuku.privileged.api";
    static final int PERMISSION_REQUEST = 42;

    static boolean available() {
        try {
            return Shizuku.pingBinder() && Shizuku.getVersion() >= 12;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean authorized() {
        try {
            return available() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean canPrompt() {
        try {
            return available() && !Shizuku.shouldShowRequestPermissionRationale();
        } catch (RuntimeException error) {
            return false;
        }
    }

    static Connection bind(Context context) {
        var args = new Shizuku.UserServiceArgs(new ComponentName(context, ShellInstaller.class))
                .processNameSuffix("installer").daemon(false).version(2);
        var connection = new Connection(args);
        Shizuku.bindUserService(args, connection);
        return connection;
    }

    static final class Connection implements ServiceConnection, AutoCloseable {
        private final Shizuku.UserServiceArgs args;
        private final CompletableFuture<IShellInstaller> bound = new CompletableFuture<>();

        Connection(Shizuku.UserServiceArgs args) { this.args = args; }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            bound.complete(IShellInstaller.Stub.asInterface(binder));
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            bound.completeExceptionally(new IllegalStateException("Shizuku 服务已断开"));
        }

        IShellInstaller await() throws Exception {
            return bound.get(12, TimeUnit.SECONDS);
        }

        @Override public void close() {
            try {
                Shizuku.unbindUserService(args, this, true);
            } catch (RuntimeException ignored) {
                // A package update or the user can stop Shizuku while this binding exists.
            }
        }
    }
}

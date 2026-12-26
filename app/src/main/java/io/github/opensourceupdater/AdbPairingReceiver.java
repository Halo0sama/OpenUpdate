package io.github.opensourceupdater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class AdbPairingReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String token = intent.getStringExtra("token");
        if (token == null || !token.matches("[a-f0-9]{64}")) return;
        var app = AppController.get(context);
        var settings = app.settings;
        if ("io.github.opensourceupdater.ADB_PAIR".equals(intent.getAction())) {
            settings.edit().putString("adbToken", token).apply();
            app.adbPaired();
            setResultCode(1);
        } else if ("io.github.opensourceupdater.ADB_UNPAIR".equals(intent.getAction())
                && token.equals(settings.getString("adbToken", ""))) {
            settings.edit().remove("adbToken").apply();
            setResultCode(1);
        }
    }
}

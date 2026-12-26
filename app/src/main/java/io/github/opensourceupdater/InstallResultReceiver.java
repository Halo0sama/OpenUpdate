package io.github.opensourceupdater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class InstallResultReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (AppController.ACTION_INSTALL_RESULT.equals(intent.getAction())) {
            AppController.get(context).onInstallResult(intent);
        }
    }
}
